package io.github.adagioburner.facesecurity

import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.os.PowerManager
import android.os.SystemClock
import androidx.camera.core.ImageAnalysis
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Foreground service that, while the screen is on and unlocked, takes a quick look through the
 * front camera every so often and locks the phone if someone else's face is seen too many times
 * in a row. Must be started while the app is on screen (Android 14+ rule for camera services).
 */
class GuardService : LifecycleService() {

    private lateinit var prefs: Prefs
    private lateinit var store: FaceStore
    private lateinit var engine: FaceEngine
    private lateinit var worker: ExecutorService
    private var earphones: EarphoneWatch? = null

    /** Tells a real unlock from a screen that merely went off and on. Used on the main thread only. */
    private val unlockTracker = UnlockTracker(appLockShowsMs = CHECK_TIMEOUT_MS + 5000)

    /**
     * What the loop remembers. [GuardPolicy] decides every change to it. Read and written on the
     * main thread only: by the loop, and by the earphone callbacks while the loop waits.
     */
    private lateinit var session: GuardPolicy.Session

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == Intent.ACTION_USER_PRESENT) {
                unlockTracker.lockScreenDismissed(
                    nowMs = now(),
                    deviceSecure = getSystemService(KeyguardManager::class.java).isDeviceSecure,
                )
            }
            wake.trySend(intent.action ?: "")
        }
    }

    override fun onCreate() {
        super.onCreate()
        Notifications.createChannels(this)
        try {
            // Add the location type only when it's needed (trusted Wi-Fi) and allowed,
            // so Android lets the service read the Wi-Fi name.
            val useLocation = TrustedWifi.list(this).isNotEmpty() && TrustedWifi.hasPermission(this)
            val type = ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA or
                (if (useLocation) ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION else 0)
            ServiceCompat.startForeground(this, Notifications.ID_SERVICE, Notifications.service(this), type)
        } catch (e: Exception) {
            // Started from the background on Android 14+: not allowed to use the camera.
            Stats.log("Could not start: ${e.javaClass.simpleName}. Open the app to turn on.")
            Notifications.rearm(this)
            stopSelf()
            return
        }
        Notifications.cancel(this, Notifications.ID_REARM)
        prefs = Prefs(this)
        store = FaceStore(this)
        worker = Executors.newSingleThreadExecutor()
        engine = FaceEngine(this)
        session = GuardPolicy.begin(now(), prefs.intervalSec * 1000L)
        onAppLock = {
            unlockTracker.lockedByApp(now())
            // Have the loop look at once. It may be waiting for a check that is minutes away, and
            // on phones where the screen events do not arrive nothing else would wake it.
            wake.trySend(EVENT_LOCKED)
        }
        ContextCompat.registerReceiver(
            this, screenReceiver,
            IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_USER_PRESENT)
            },
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        earphones = EarphoneWatch(this, ::now) { lost, lostAtMs ->
            if (earphoneLockApplies()) earphoneStep(GuardPolicy.earphonesLost(session, lost, lostAtMs, now()))
            settingsChanged()
        }.also { it.start() }
        Stats.update { it.copy(running = true) }
        Stats.log("Protection on")
        lifecycleScope.launch { guardLoop() }
    }

    override fun onDestroy() {
        if (::worker.isInitialized) {
            onAppLock = null
            unregisterReceiver(screenReceiver)
            earphones?.stop()
            worker.execute { engine.close() }
            worker.shutdown()
        }
        Stats.update { it.copy(running = false, paused = false, phase = "") }
        Stats.log("Protection off")
        super.onDestroy()
    }

    /** What Android says about the screen and the lock at this moment. */
    private data class Device(val screenOn: Boolean, val lockScreenShowing: Boolean, val credentialsRequired: Boolean) {
        val inUse get() = screenOn && !lockScreenShowing
    }

    private fun device(): Device {
        val km = getSystemService(KeyguardManager::class.java)
        return Device(
            screenOn = getSystemService(PowerManager::class.java).isInteractive,
            lockScreenShowing = km.isKeyguardLocked,
            credentialsRequired = km.isDeviceLocked,
        )
    }

    private fun isUnlockedAndOn(): Boolean =
        getSystemService(PowerManager::class.java).isInteractive && !getSystemService(KeyguardManager::class.java).isKeyguardLocked

    private fun now() = SystemClock.elapsedRealtime()

    /** Earphones lock only while the phone is in use, and not on trusted Wi-Fi, where taking them off is normal. */
    private fun earphoneLockApplies() = prefs.lockOnEarphonesLost && isUnlockedAndOn() && !TrustedWifi.onTrusted(this)

    /**
     * Waits until the phone is in use again. Returns what happened while it was not, and the
     * signal that showed it was back.
     */
    private suspend fun waitUntilInUse(first: Device): Pair<UnlockTracker.Verdict, String> {
        var device = first
        var signal = ""
        var noticedBy = ""
        var wasInUse = false
        while (true) {
            if (device.inUse && !wasInUse) noticedBy = signal
            wasInUse = device.inUse
            val look = unlockTracker.look(
                nowMs = now(),
                screenOn = device.screenOn,
                lockScreenShowing = device.lockScreenShowing,
                credentialsRequired = device.credentialsRequired,
            )
            when (look) {
                is UnlockTracker.Look.Back -> return look.verdict to noticedBy
                // Wake on screen events, but don't rely on them: on some phones they don't arrive,
                // so also look again on a timer. The timer doesn't wake the phone from sleep (it
                // only runs while the CPU is already awake), so with the screen off it costs nothing.
                is UnlockTracker.Look.Again -> signal = withTimeoutOrNull(look.inMs) { wake.receive() } ?: "poll"
            }
            device = device()
        }
    }

    /** Takes over what [GuardPolicy] decided, and writes its lines to the log. */
    private fun apply(turn: GuardPolicy.Turn) {
        session = turn.session
        turn.log.forEach { Stats.log(it) }
    }

    private suspend fun guardLoop() {
        wake.tryReceive() // forget an event from before this service started
        while (true) {
            val device = device()
            if (!device.inUse) {
                // Locked or screen off: wait until the phone is in use again, and note on the way
                // whether somebody unlocked it.
                phase("screen off or locked")
                val (verdict, noticedBy) = waitUntilInUse(device)
                apply(GuardPolicy.backInUse(session, verdict, noticedBy, now(), prefs.intervalSec * 1000L))
                continue
            }
            val n = prefs.intervalSec * 1000L
            // Decide about a pause before waiting, so a change shows up right away.
            val pause = pauseNow()
            apply(GuardPolicy.pauseIs(session, pause, now(), n))
            Stats.update { it.copy(paused = pause != null) }
            if (pause != null) {
                phase("paused, ${pause.reason}")
                // Re-check the network every interval, or right away when settings change.
                withTimeoutOrNull(n) { wake.receive() }
                continue
            }

            // Sleep until the check is due, but wake early if the screen turns off or settings
            // change. The due time stays where it is across those, so they cannot push a check back.
            val wait = session.state.dueAtMs - now()
            if (wait > 0) {
                phase("next check at " + clock.format(Date(System.currentTimeMillis() + wait)))
                val event = withTimeoutOrNull(wait) { wake.receive() }
                if (event != null) {
                    if (event == EVENT_SETTINGS) session = session.copy(state = GuardPolicy.checkSoon(session.state, now()))
                    continue
                }
            }
            if (!isUnlockedAndOn()) continue
            if (pauseNow() != null) continue

            // Very dark, by the light sensor: leave the camera off to save battery.
            val lux = AmbientLight.readLux(this)
            if (GuardPolicy.skipCameraInDark(prefs.skipInDark, lux, session.state)) {
                Stats.update { it.copy(skipped = it.skipped + 1) }
                Stats.log("Skipped camera (dark, %.0f lux)".format(lux))
                session = session.copy(state = GuardPolicy.afterDarkSkip(session.state, now(), n))
                continue
            }

            phase("checking")
            val outcome = withTimeoutOrNull(CHECK_TIMEOUT_MS) { check() } ?: CheckOutcome.Skipped("check took too long")
            val settings = GuardPolicy.Settings(
                intervalMs = n,
                retryMs = prefs.retrySec * 1000L,
                missesToLock = prefs.missesToLock,
                noFaceToLock = prefs.noFaceToLock,
                lockOnSuddenDark = prefs.lockOnSuddenDark,
            )
            val step = GuardPolicy.afterCheck(session, outcome, lastLight, settings, now())
            session = session.copy(state = step.state)
            Stats.update {
                val counted = when (step.counter) {
                    GuardPolicy.Counter.Matches -> it.copy(matches = it.matches + 1)
                    GuardPolicy.Counter.Misses -> it.copy(misses = it.misses + 1)
                    GuardPolicy.Counter.NoFace -> it.copy(noFace = it.noFace + 1)
                    GuardPolicy.Counter.Skipped -> it.copy(skipped = it.skipped + 1)
                    null -> it
                }
                if (step.score != null) counted.copy(lastScore = step.score) else counted
            }
            Stats.log(step.log)
            step.lock?.let { lock(it) }
        }
    }

    private val clock = SimpleDateFormat("HH:mm:ss", Locale.US)

    /** Scene brightness (0-255) seen by the last check, or null if no frame was analyzed. */
    private var lastLight: Float? = null

    /** Why checks are paused right now (the app's own camera screen, trusted Wi-Fi or earphones), or null if they aren't. */
    private fun pauseNow(): GuardPolicy.Pause? {
        if (handover.appHasCamera) return GuardPolicy.Pause(PAUSE_APP_CAMERA, appCamera = true)
        if (TrustedWifi.onTrusted(this)) return GuardPolicy.Pause("on trusted Wi-Fi")
        TrustedEarphones.connectedTrusted(this)?.let { return GuardPolicy.Pause("trusted earphones connected (${it.name})") }
        return null
    }

    private fun phase(p: String) = Stats.update { it.copy(phase = p) }

    /**
     * Does what [GuardPolicy] decided about earphones that disconnected: locks now, or comes back
     * when the time after the unlock is over.
     */
    private fun earphoneStep(step: GuardPolicy.EarphoneStep) {
        session = step.session
        step.log?.let { Stats.log(it) }
        step.lock?.let { lock(it) }
        val timer = step.timer ?: return
        lifecycleScope.launch {
            // This timer stands still while the phone sleeps, and runs on when it wakes.
            delay(timer.inMs)
            earphoneStep(
                GuardPolicy.earphoneWaitOver(
                    session,
                    unlockedAtMs = timer.unlockedAtMs,
                    nowMs = now(),
                    settingOn = prefs.lockOnEarphonesLost,
                    onTrustedWifi = TrustedWifi.onTrusted(this@GuardService),
                    lockedAlready = device().credentialsRequired,
                    connected = earphones?.connectedAddresses() ?: emptySet(),
                ),
            )
        }
    }

    /**
     * Locks at once. Whether the time after an unlock allows it is settled before: by
     * [GuardPolicy.afterCheck] for the checks and by [GuardPolicy.earphonesLost] for the earphones.
     */
    private fun lock(why: String) {
        Stats.update { it.copy(locks = it.locks + 1) }
        if (LockAdmin.lockNow(this)) {
            Stats.log("Locked: $why")
        } else {
            Stats.log("Wanted to lock ($why) but screen-lock permission is off")
            Notifications.problem(this, "Open the app and allow it to lock the screen.")
        }
    }

    /** Opens the front camera, looks for up to ~2 s, closes it. */
    private suspend fun check(): CheckOutcome {
        val enrolled = store.load()
        if (enrolled.isEmpty()) return CheckOutcome.Skipped("no face enrolled")

        val result = CompletableDeferred<FaceResult?>()
        val lastNoFace = AtomicReference<FaceResult.NoFace?>(null)
        val frames = AtomicInteger(0)
        val light = AtomicReference<Float?>(null)
        val best = AtomicReference<Pair<FaceResult.Found, Float>?>(null)
        val found = AtomicInteger(0)
        val normalThreshold = prefs.threshold
        val dimThreshold = minOf(prefs.dimThreshold, normalThreshold)
        // Very dim pictures are grainy and score lower even for you, so they get their own strictness.
        fun thresholdFor(light: Float?) = if (light != null && light < GuardPolicy.DIM_CUTOFF) dimThreshold else normalThreshold
        val settleUntil = AtomicLong(0)
        val lookUntil = AtomicLong(WARMUP_MS + LOOK_MS)
        val analysis: ImageAnalysis = FrameSource.analysis()
        val start = SystemClock.elapsedRealtime()
        analysis.setAnalyzer(worker) { image ->
            val t = SystemClock.elapsedRealtime() - start
            if (result.isCompleted || t < WARMUP_MS || t < settleUntil.get()) {
                image.close()
                return@setAnalyzer
            }
            frames.incrementAndGet()
            val r = try {
                val frame = FrameSource.toUprightBitmap(image)
                val b = FrameSource.brightness(frame)
                light.set(b)
                if (FrameSource.adjustExposure(b)) {
                    // Dim: exposure raised. Give the camera time to settle, and look a bit longer.
                    settleUntil.set(t + SETTLE_MS)
                    lookUntil.set(maxOf(lookUntil.get(), t + SETTLE_MS + LOOK_AFTER_SETTLE_MS))
                    return@setAnalyzer
                }
                engine.analyze(frame)
            } catch (e: Throwable) {
                FaceResult.NoFace("error: ${e.javaClass.simpleName}: ${e.message}")
            }
            when {
                r is FaceResult.Found -> {
                    // Score right away. A match ends the check; otherwise keep looking at a few more
                    // frames and keep the best score, so one bad frame doesn't count as "not you".
                    val score = FaceMath.bestScore(r.embedding, enrolled)
                    val prev = best.get()
                    if (prev == null || score > prev.second) best.set(r to score)
                    if (score >= thresholdFor(light.get()) || found.incrementAndGet() >= MAX_FACE_FRAMES) result.complete(best.get()!!.first)
                    else if (t > lookUntil.get()) result.complete(best.get()!!.first)
                }
                t > lookUntil.get() -> result.complete(best.get()?.first ?: r)
                else -> lastNoFace.set(r as FaceResult.NoFace)
            }
        }

        var undisturbed = true
        val outcome = try {
            val provider = FrameSource.provider(this)
            // This runs on the main thread, like the app's screens, and nothing suspends between
            // getting the turn and the bind. So a camera screen can't open in between and lose its
            // camera. If one opens later, the check ends at once and lets go of the camera.
            val turn = handover.beginCheck { result.complete(null) } ?: return CheckOutcome.Interrupted
            try {
                FrameSource.bind(provider, this, analysis)
                val r = withTimeoutOrNull(WARMUP_MS + LOOK_MS + SETTLE_MS + LOOK_AFTER_SETTLE_MS + 1500) { result.await() }
                    ?: best.get()?.first ?: lastNoFace.get()
                when (r) {
                    is FaceResult.Found -> {
                        val score = best.get()?.second
                            ?: withContext(Dispatchers.Default) { FaceMath.bestScore(r.embedding, enrolled) }
                        if (score >= thresholdFor(light.get())) CheckOutcome.Match(score) else CheckOutcome.Mismatch(score)
                    }
                    is FaceResult.NoFace -> CheckOutcome.NoFace(r.reason)
                    null -> CheckOutcome.Skipped(if (frames.get() == 0) "camera busy or unavailable" else "timeout")
                }
            } finally {
                if (provider.isBound(analysis)) provider.unbind(analysis)
                undisturbed = handover.endCheck(turn)
            }
        } catch (e: Exception) {
            CheckOutcome.Skipped("camera error: ${e.javaClass.simpleName}")
        }
        result.complete(null)
        analysis.clearAnalyzer()
        if (!undisturbed) return CheckOutcome.Interrupted
        val ms = SystemClock.elapsedRealtime() - start
        Stats.update { it.copy(checks = it.checks + 1, cameraMs = it.cameraMs + ms) }
        lastLight = light.get()
        return outcome
    }

    companion object {
        /** Shared so the UI can nudge the running service when settings change. */
        private val wake = Channel<String>(Channel.CONFLATED)
        private const val EVENT_SETTINGS = "settings"
        // These two wake the loop, but are no reason to check sooner.
        private const val EVENT_APP_CAMERA = "app camera"
        private const val EVENT_LOCKED = "locked by the app"
        private const val CHECK_TIMEOUT_MS = 15000L

        /** Tell a running service that settings (like trusted Wi-Fi) changed. */
        fun settingsChanged() {
            wake.trySend(EVENT_SETTINGS)
        }

        /** Set by the running service. Main thread only. */
        private var onAppLock: (() -> Unit)? = null

        /**
         * Called by [LockAdmin], on the main thread, each time the app has locked the phone:
         * after a check, for lost earphones, when the app is opened, or when someone tries to
         * take its lock permission away.
         */
        fun appLockedPhone() {
            onAppLock?.invoke()
        }

        private const val PAUSE_APP_CAMERA = "the app is using the camera"

        /** Shares the camera between the app's own camera screens and the checks. */
        private val handover = CameraHandover { wake.trySend(EVENT_APP_CAMERA) }

        /** Called by the app, on the main thread, when one of its camera screens opens or the last one closes. */
        fun setAppHasCamera(on: Boolean) = handover.setAppHasCamera(on)

        private const val WARMUP_MS = 300L // let auto-exposure settle
        private const val LOOK_MS = 1500L
        private const val SETTLE_MS = 700L // after raising exposure in dim light
        private const val LOOK_AFTER_SETTLE_MS = 1000L
        private const val MAX_FACE_FRAMES = 3 // frames with a face to score before deciding "not you"

        /** Call only while the app is on screen. */
        fun start(context: Context) {
            ContextCompat.startForegroundService(context, Intent(context, GuardService::class.java))
        }

        /** Restart so the service picks up a changed type (e.g. location for trusted Wi-Fi). Call while on screen. */
        fun restart(context: Context) {
            if (Stats.state.value.running) {
                stop(context)
                start(context)
            }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, GuardService::class.java))
        }
    }
}
