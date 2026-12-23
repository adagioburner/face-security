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
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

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
                    deviceSecure = LockAdmin.phoneHasLock(this@GuardService),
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
        // A warning left over from an earlier run says nothing about this one.
        Notifications.cancel(this, Notifications.ID_CHECKS)
        // Not on a phone without a lock of its own: stop before the log or the app's state says protection is on.
        if (stopIfPhoneHasNoLock()) return
        prefs = Prefs(this)
        store = FaceStore(this)
        FaceStore.deleteOldFormats(this)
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
        Stats.update { Stats.stopped(it) }
        Notifications.cancel(this, Notifications.ID_CHECKS)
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
            if (stopIfPhoneHasNoLock()) return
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
            if (GuardPolicy.skipCameraInDark(prefs.skipInDark, lux, session)) {
                Stats.update { it.copy(skipped = it.skipped + 1) }
                Stats.log("Skipped camera (dark, %.0f lux)".format(lux))
                session = session.copy(state = GuardPolicy.afterDarkSkip(session.state, now(), n))
                continue
            }

            phase("checking")
            val (outcome, light) = withTimeoutOrNull(CHECK_TIMEOUT_MS) { check() } ?: Looked.TOOK_TOO_LONG
            val settings = GuardPolicy.Settings(
                intervalMs = n,
                retryMs = prefs.retrySec * 1000L,
                missesToLock = prefs.missesToLock,
                noFaceToLock = prefs.noFaceToLock,
                lockOnSuddenDark = prefs.lockOnSuddenDark,
            )
            val checked = GuardPolicy.afterCheck(session, outcome, light, settings, now())
            val step = checked.step
            session = checked.session
            Stats.update { Stats.counted(it, checked) }
            checked.log.forEach { Stats.log(it) }
            checked.warn?.let { Notifications.checksFail(this, it) }
            if (checked.allClear) Notifications.cancel(this, Notifications.ID_CHECKS)
            step.lock?.let { lock(it) }
        }
    }

    /** The guard has stopped itself, and has said so. */
    private var stopping = false

    /**
     * The app's lock rests on the phone's own, so on a phone without a PIN, pattern or password
     * the guard does not run: it says why, in the log and in the "Face Security is off"
     * notification, and stops. Returns whether it has stopped.
     *
     * Called before the guard starts, on every pass of the loop and before every lock, because
     * this app is not told when the phone's lock is removed.
     */
    private fun stopIfPhoneHasNoLock(): Boolean {
        if (stopping) return true
        val why = GuardPolicy.stopsBecause(LockAdmin.phoneHasLock(this)) ?: return false
        stopping = true
        Stats.log(why)
        Notifications.rearm(this)
        stopSelf()
        return true
    }

    private val clock = SimpleDateFormat("HH:mm:ss", Locale.US)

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
        // Nothing is called a lock on a phone that has none of its own.
        if (stopIfPhoneHasNoLock()) return
        Stats.update { it.copy(locks = it.locks + 1) }
        if (LockAdmin.lockNow(this)) {
            Stats.log("Locked: $why")
        } else {
            Stats.log("Wanted to lock ($why) but screen-lock permission is off")
            Notifications.problem(this, "Open the app and allow it to lock the screen.")
        }
    }

    /** Opens the front camera, looks for up to ~2 s, closes it. */
    private suspend fun check(): Looked {
        val enrolled = when (val stored = store.read()) {
            is StoredFace.Samples -> stored.samples
            // No face to compare with, or a file that cannot be read: a failed check, not one to skip quietly.
            is StoredFace.NoSamples -> return Looked.noSamples(stored)
        }

        // The rules for the frames are in CheckFrames. Here they are only fetched and handed over.
        val frames = CheckFrames(prefs.threshold, prefs.dimThreshold)
        val seenEnough = CompletableDeferred<Unit>()
        val analysis: ImageAnalysis = FrameSource.analysis()
        val start = SystemClock.elapsedRealtime()
        analysis.setAnalyzer(worker) { image ->
            val t = SystemClock.elapsedRealtime() - start
            // Both are needed: only seenEnough knows that the wait below is over or that a
            // camera screen took the camera.
            if (seenEnough.isCompleted || !frames.begin(t)) {
                image.close()
                return@setAnalyzer
            }
            val seen = try {
                val frame = FrameSource.toUprightBitmap(image)
                val b = FrameSource.brightness(frame)
                frames.measured(b)
                if (FrameSource.adjustExposure(b)) {
                    // The exposure was changed for this light. This frame says nothing more.
                    frames.exposureChanged(t)
                    return@setAnalyzer
                }
                when (val r = engine.analyze(frame)) {
                    is FaceResult.Found -> CheckFrames.Seen.Face(FaceMath.bestScore(r.embedding, enrolled))
                    is FaceResult.NoFace -> CheckFrames.Seen.NoFace(r.reason)
                }
            } catch (e: Throwable) {
                // Also an Error such as running out of memory: the guard goes on, and says that the check failed.
                CheckFrames.Seen.Failed(failureText(e))
            }
            if (frames.saw(t, seen)) seenEnough.complete(Unit)
        }

        var undisturbed = true
        val looked = try {
            val provider = FrameSource.provider(this)
            // This runs on the main thread, like the app's screens, and nothing suspends between
            // getting the turn and the bind. So a camera screen can't open in between and lose its
            // camera. If one opens later, the check ends at once and lets go of the camera.
            val turn = handover.beginCheck { seenEnough.complete(Unit) } ?: return Looked.INTERRUPTED
            try {
                FrameSource.bind(provider, this, analysis)
                withTimeoutOrNull(CheckFrames.GIVE_UP_MS) { seenEnough.await() }
                frames.result()
            } finally {
                if (provider.isBound(analysis)) provider.unbind(analysis)
                undisturbed = handover.endCheck(turn)
            }
        } catch (e: Exception) {
            Looked.cameraError(e)
        }
        seenEnough.complete(Unit)
        analysis.clearAnalyzer()
        if (!undisturbed) return Looked.INTERRUPTED
        val ms = SystemClock.elapsedRealtime() - start
        Stats.update { it.copy(checks = it.checks + 1, cameraMs = it.cameraMs + ms) }
        return looked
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
