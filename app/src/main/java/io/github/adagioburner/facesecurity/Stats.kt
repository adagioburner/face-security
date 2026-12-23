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

    fun reset() = _state.update { Snapshot(running = it.running) }
}
