package io.github.adagioburner.facesecurity

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import java.io.File
import java.time.LocalDateTime
import java.util.concurrent.Executor
import java.util.concurrent.Executors

/**
 * Counters and a short event log, shown on the main screen to measure battery cost and tune the
 * threshold. The counters are in memory only. The log is on the phone's storage as well, once
 * [keepLogOn] has said where, so that it is still there after the app's process has died.
 */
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
        /** Why the log is not being written to the phone's storage right now. Null while it is, and while it has no storage. */
        val logTrouble: String? = null,
    )

    private val _state = MutableStateFlow(Snapshot())
    val state: StateFlow<Snapshot> = _state

    /** How many lines of the log are held in memory and shown, the newest ones. */
    internal const val LOG_LINES = 50

    /** The time a line of the log is given. A test sets it. */
    internal var now: () -> LocalDateTime = LocalDateTime::now

    /** The log on storage. Null until [keepLogOn] has said where it is. */
    private var storage: ActivityLog? = null

    /**
     * Does the reading, writing and deleting on storage, one piece of work after another in the
     * order it was given. In the app it is a thread of its own, so that nobody who logs waits
     * for storage: a lock least of all. Until [keepLogOn] names one there is no storage, and
     * the little there is to do is done at once.
     */
    private var writer: Executor = Executor { it.run() }

    /**
     * Lines that could not be written to storage since the last one that could: the gap that
     * storage has at its end. Only the writer's work touches it.
     */
    private var unwritten = 0

    /** How often the log has been cleared. */
    private var clearings = 0

    fun update(f: (Snapshot) -> Snapshot) = _state.update(f)

    /**
     * Keeps the log in the folder [dir] from now on, written by a thread of its own, and logs
     * that the app started. What the app calls, once, when its process starts.
     */
    @Synchronized
    internal fun keepLogIn(dir: File) {
        keepLogOn(ActivityLog(dir), Executors.newSingleThreadExecutor { Thread(it, WRITER_THREAD).apply { isDaemon = true } })
        // The lines under this one are from before the app's process ended, whenever that was.
        log(STARTED)
    }

    /**
     * Keeps the log in [files] from now on, with [writer] to do the work on storage, and brings
     * back the lines that an earlier run of the app left there. Null stops keeping it.
     */
    @Synchronized
    internal fun keepLogOn(files: ActivityLog?, writer: Executor) {
        storage = files
        this.writer = writer
        val clearingsBefore = clearings
        onWriter {
            unwritten = 0
            _state.update { it.copy(logTrouble = null) }
            if (files != null) {
                // Read before the lock is taken. Nothing that touches storage goes inside it: whoever
                // logs needs the lock, and must not wait for storage.
                val earlier = files.newest(LOG_LINES)
                synchronized(this) {
                    // Lines logged while this waited its turn are newer, and stay above. If the log was
                    // cleared while it waited, the earlier lines are about to be deleted, and stay out.
                    if (clearings == clearingsBefore) _state.update { it.copy(log = (it.log + earlier.entries).take(LOG_LINES)) }
                }
                earlier.trouble?.let { log("$NOT_READ: $it") }
            }
        }
    }

    /** Runs [work] once the writer has done all it was given before. For a test, which cannot see the writer otherwise. */
    @Synchronized
    internal fun afterWriter(work: () -> Unit) = onWriter(work)

    /**
     * Adds a line to the log, with the time. It is in memory when this returns, and is written
     * to storage by the writer. One caller at a time, so that memory and storage get the lines
     * in the same order.
     */
    @Synchronized
    fun log(msg: String) {
        val line = ActivityLog.cut(LogLines.line(now(), msg))
        _state.update { it.copy(log = (listOf(line) + it.log).take(LOG_LINES)) }
        val files = storage ?: return
        onWriter { write(files, line) }
    }

    /**
     * The writer's work for one line. While lines cannot be written, [Snapshot.logTrouble] says
     * why, and they are counted. The first line that can be written again has a note before
     * it, on storage, that says how many are missing there.
     */
    private fun write(files: ActivityLog, line: String) {
        if (unwritten > 0 && files.append(LogLines.line(now(), "$MISSING $unwritten")) == null) unwritten = 0
        val trouble = files.append(line)
        if (trouble != null) unwritten++
        _state.update { it.copy(logTrouble = trouble) }
    }

    /**
     * Clears the counters and the log, on storage too. What the guard is doing right now is not
     * a counter, and stays. So does what is wrong with storage.
     */
    @Synchronized
    fun reset() {
        _state.update {
            Snapshot(running = it.running, paused = it.paused, phase = it.phase, failedSinceJudged = it.failedSinceJudged, logTrouble = it.logTrouble)
        }
        clearings++
        val files = storage ?: return
        onWriter {
            unwritten = 0
            if (!files.clear()) log(NOT_DELETED)
        }
    }

    /**
     * Gives [work] to the writer. Nothing that goes wrong with the work, or with handing it
     * over, reaches the caller or ends the writer's thread, which in an Android app would end
     * the app: it is shown instead.
     */
    private fun onWriter(work: () -> Unit) {
        try {
            writer.execute {
                try {
                    work()
                } catch (t: Throwable) {
                    _state.update { it.copy(logTrouble = failureText(t)) }
                }
            }
        } catch (refused: Throwable) {
            _state.update { it.copy(logTrouble = failureText(refused)) }
        }
    }

    /** What the screen says above the log while it is not being written to storage, or null. */
    fun logNote(s: Snapshot): String? = s.logTrouble?.let { "$NOT_WRITTEN: $it" }

    internal const val WRITER_THREAD = "activity-log"
    internal const val STARTED = "The app started"
    internal const val NOT_WRITTEN = "The log cannot be written to the phone's storage. Until it can be, new lines are gone when the app restarts"
    internal const val MISSING = "Lines missing here, because the log could not be written to the phone's storage:"
    internal const val NOT_READ = "Earlier lines of the log could not be read from the phone's storage"
    internal const val NOT_DELETED = "The log on the phone's storage could not be deleted. Its lines come back when the app restarts"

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
