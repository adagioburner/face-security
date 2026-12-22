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

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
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
        ContextCompat.registerReceiver(
            this, screenReceiver,
            IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_USER_PRESENT)
            },
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        earphones = EarphoneWatch(this) { name ->
            // Also paused on trusted Wi-Fi, where taking earphones off is normal.
            if (prefs.lockOnEarphonesLost && isUnlockedAndOn() && !TrustedWifi.onTrusted(this)) {
                lock("$name disconnected")
            }
            settingsChanged()
        }.also { it.start() }
        Stats.update { it.copy(running = true) }
        Stats.log("Protection on")
        lifecycleScope.launch { guardLoop() }
    }

    override fun onDestroy() {
        if (::worker.isInitialized) {
            unregisterReceiver(screenReceiver)
            earphones?.stop()
            worker.execute { engine.close() }
            worker.shutdown()
        }
        Stats.update { it.copy(running = false, paused = false, phase = "") }
        Stats.log("Protection off")
        super.onDestroy()
    }

    private fun isUnlockedAndOn(): Boolean {
        val pm = getSystemService(PowerManager::class.java)
        val km = getSystemService(KeyguardManager::class.java)
        return pm.isInteractive && !km.isKeyguardLocked
    }

    private suspend fun guardLoop() {
        var pausedFor: String? = null
        var state = GuardPolicy.State(delayMs = prefs.intervalSec * 1000L)
        wake.tryReceive() // forget an event from before this service started
        while (true) {
            if (!isUnlockedAndOn()) {
                // Locked or screen off: reset and wait until someone unlocks.
                state = GuardPolicy.State(delayMs = prefs.intervalSec * 1000L)
                phase("waiting for unlock")
                // Wake on screen events, but don't rely on them: on some phones they don't
                // arrive, so also re-check every few seconds. This timer doesn't wake the phone
                // from sleep (it only runs while the CPU is already awake), so with the screen
                // off it costs nothing.
                var lastSignal = ""
                while (!isUnlockedAndOn()) {
                    lastSignal = withTimeoutOrNull(POLL_MS) { wake.receive() } ?: "poll"
                }
                Stats.log("Unlocked (noticed by $lastSignal)")
                unlockedAt = SystemClock.elapsedRealtime()
                continue
            }
            val n = prefs.intervalSec * 1000L
            // Decide about trusted Wi-Fi before waiting, so a change shows up right away.
            val reason = pauseReason()
            val trusted = reason != null
            if (reason != pausedFor) {
                val wasAppCamera = pausedFor == PAUSE_APP_CAMERA
                pausedFor = reason
                Stats.update { it.copy(paused = trusted) }
                Stats.log(if (reason != null) "Paused: $reason" else "Resumed checks")
                // Check soon after resuming instead of waiting a full interval. After one of the
                // app's own camera screens there is no hurry: whoever used it got past the app's lock.
                if (!trusted && !wasAppCamera) state = state.copy(delayMs = minOf(state.delayMs, RESUME_CHECK_MS))
            }
            if (trusted) {
                state = GuardPolicy.State(delayMs = n)
                phase("paused, $reason")
                // Re-check the network every interval, or right away when settings change.
                withTimeoutOrNull(n) { wake.receive() }
                continue
            }

            phase("next check at " + clock.format(Date(System.currentTimeMillis() + state.delayMs)))
            // Sleep, but wake early if the screen turns off or settings change.
            val event = withTimeoutOrNull(state.delayMs) { wake.receive() }
            if (event != null) {
                if (event == EVENT_SETTINGS) state = state.copy(delayMs = minOf(state.delayMs, RESUME_CHECK_MS))
                continue
            }
            if (!isUnlockedAndOn()) continue
            if (pauseReason() != null) continue

            // Very dark, by the light sensor: leave the camera off to save battery.
            val lux = AmbientLight.readLux(this)
            if (GuardPolicy.skipCameraInDark(prefs.skipInDark, lux, state.prevLight)) {
                Stats.update { it.copy(skipped = it.skipped + 1) }
                Stats.log("Skipped camera (dark, %.0f lux)".format(lux))
                state = state.copy(delayMs = n)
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
            val step = GuardPolicy.afterCheck(state, outcome, lastLight, settings)
            state = step.state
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
    private fun pauseReason(): String? {
        if (handover.appHasCamera) return PAUSE_APP_CAMERA
        if (TrustedWifi.onTrusted(this)) return "on trusted Wi-Fi"
        TrustedEarphones.connectedTrusted(this)?.let { return "trusted earphones connected (${it.name})" }
        return null
    }

    private fun phase(p: String) = Stats.update { it.copy(phase = p) }

    /** When the phone was last unlocked (someone entered the PIN, or face/fingerprint). */
    private var unlockedAt = 0L

    private fun lock(why: String) {
        // Safety net against lock loops: whoever just unlocked knew the PIN, so give them a moment.
        if (SystemClock.elapsedRealtime() - unlockedAt < UNLOCK_GRACE_MS) {
            Stats.log("Would lock ($why), but the phone was unlocked just now; skipping")
            return
        }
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
        private const val EVENT_APP_CAMERA = "app camera" // wakes the loop, but is no reason to check sooner
        private const val RESUME_CHECK_MS = 3000L
        private const val POLL_MS = 5000L
        private const val UNLOCK_GRACE_MS = 10_000L
        private const val CHECK_TIMEOUT_MS = 15000L

        /** Tell a running service that settings (like trusted Wi-Fi) changed. */
        fun settingsChanged() {
            wake.trySend(EVENT_SETTINGS)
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
