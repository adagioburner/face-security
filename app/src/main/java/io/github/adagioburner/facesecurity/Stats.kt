package io.github.adagioburner.facesecurity

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** In-memory counters and a short event log, shown on the debug screen to measure battery cost and tune the threshold. */
object Stats {
    data class Snapshot(
        val running: Boolean = false,
        val paused: Boolean = false,
        /** What the service is doing right now, e.g. "screen off or locked". */
        val phase: String = "",
        val checks: Int = 0,
        val matches: Int = 0,
        val misses: Int = 0,
        val noFace: Int = 0,
        val skipped: Int = 0,
        /** Checks that failed, since the counters were last cleared. A counter like those above. */
        val failed: Int = 0,
        /** Checks that have failed since one last judged a face. Not a counter: it says how the guard is doing now. */
        val failedSinceJudged: Int = 0,
        val locks: Int = 0,
        val cameraMs: Long = 0,
        val lastScore: Float? = null,
        val log: List<String> = emptyList(),
    )

    private val _state = MutableStateFlow(Snapshot())
    val state: StateFlow<Snapshot> = _state

    private val time = SimpleDateFormat("HH:mm:ss", Locale.US)

    fun update(f: (Snapshot) -> Snapshot) = _state.update(f)

    fun log(msg: String) = _state.update {
        it.copy(log = (listOf("${time.format(Date())}  $msg") + it.log).take(50))
    }

    /** Clears the counters and the log. What the guard is doing right now is not a counter, and stays. */
    fun reset() = _state.update { Snapshot(running = it.running, paused = it.paused, phase = it.phase, failedSinceJudged = it.failedSinceJudged) }

    /** [s] with a check's result counted in. */
    internal fun counted(s: Snapshot, checked: GuardPolicy.Checked): Snapshot {
        val counted = when (checked.step.counter) {
            GuardPolicy.Counter.Matches -> s.copy(matches = s.matches + 1)
            GuardPolicy.Counter.Misses -> s.copy(misses = s.misses + 1)
            GuardPolicy.Counter.NoFace -> s.copy(noFace = s.noFace + 1)
            GuardPolicy.Counter.Skipped -> s.copy(skipped = s.skipped + 1)
            GuardPolicy.Counter.Failed -> s.copy(failed = s.failed + 1)
            null -> s
        }
        return counted.copy(lastScore = checked.step.score ?: s.lastScore, failedSinceJudged = checked.session.failedSinceJudged)
    }

    /** [s] once the guard has stopped. A guard that does not run has no checks that fail. */
    fun stopped(s: Snapshot): Snapshot = s.copy(running = false, paused = false, phase = "", failedSinceJudged = 0)

    /**
     * The lines under "Protection" on the main screen. While checks keep failing they say so,
     * under what the guard is doing, so that "On" never stands alone then.
     */
    fun protectionLine(s: Snapshot, armed: Boolean): String {
        val doing = when {
            s.running && s.phase.isNotEmpty() -> "On: ${s.phase}"
            s.running -> "On"
            armed -> "Starting…"
            else -> "Off"
        }
        return if (s.running && s.failedSinceJudged >= GuardPolicy.FAILED_TO_WARN) {
            "$doing\nBut ${s.failedSinceJudged} checks have failed ${GuardPolicy.SINCE_JUDGED}. See Activity below."
        } else {
            doing
        }
    }
}
