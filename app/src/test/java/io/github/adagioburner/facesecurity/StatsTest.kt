package io.github.adagioburner.facesecurity

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.time.LocalDateTime
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

class StatsTest {

    @get:Rule
    val dir = TemporaryFolder()

    private val running = Stats.Snapshot(running = true, phase = "next check at 12:00:00")
    private val began = GuardPolicy.begin(nowMs = 0, intervalMs = 30_000)
    private val settings = GuardPolicy.Settings(intervalMs = 30_000, retryMs = 5_000, missesToLock = 2, noFaceToLock = 0, lockOnSuddenDark = true)
    private val owner = CheckOutcome.Match(0.71f)
    private val broken = CheckOutcome.Failed("IllegalStateException: boom")

    private fun checked(outcome: CheckOutcome, light: Float? = 120f, session: GuardPolicy.Session = began) =
        GuardPolicy.afterCheck(session, outcome, light, settings, nowMs = 100_000)

    // The lines under "Protection"

    @Test
    fun `the protection line says what the guard is doing`() {
        assertEquals("On: next check at 12:00:00", Stats.protectionLine(running, armed = true))
        assertEquals("On", Stats.protectionLine(running.copy(phase = ""), armed = true))
        assertEquals("Starting…", Stats.protectionLine(Stats.Snapshot(), armed = true))
        assertEquals("Off", Stats.protectionLine(Stats.Snapshot(), armed = false))
    }

    @Test
    fun `while checks keep failing the protection line says so, under what the guard is doing`() {
        assertEquals("two are not yet a warning", "On: next check at 12:00:00", Stats.protectionLine(running.copy(failedSinceJudged = 2), armed = true))
        assertEquals(
            "On: next check at 12:00:00\nBut 3 checks have failed since a face was last judged. See Activity below.",
            Stats.protectionLine(running.copy(failedSinceJudged = 3), armed = true),
        )
        assertEquals(
            "On\nBut 7 checks have failed since a face was last judged. See Activity below.",
            Stats.protectionLine(running.copy(failedSinceJudged = 7, phase = ""), armed = true),
        )
        // A pause still shows. It is shown nowhere else on the screen.
        assertEquals(
            "On: paused, on trusted Wi-Fi\nBut 3 checks have failed since a face was last judged. See Activity below.",
            Stats.protectionLine(running.copy(paused = true, phase = "paused, on trusted Wi-Fi", failedSinceJudged = 3), armed = true),
        )
    }

    @Test
    fun `a guard that is off or still starting has no checks that fail`() {
        assertEquals("Off", Stats.protectionLine(Stats.Snapshot(failedSinceJudged = 7), armed = false))
        assertEquals("Starting…", Stats.protectionLine(Stats.Snapshot(failedSinceJudged = 7), armed = true))
    }

    // The counters

    @Test
    fun `clearing the counters keeps what the guard is doing right now`() {
        val before = Stats.state.value
        try {
            Stats.update {
                Stats.Snapshot(
                    running = true, paused = true, phase = "paused, on trusted Wi-Fi", checks = 9, matches = 3, misses = 1, noFace = 1,
                    skipped = 2, failed = 4, failedSinceJudged = 4, locks = 1, cameraMs = 900, lastScore = 0.5f, log = listOf("a line"),
                )
            }
            Stats.reset()
            assertEquals(Stats.Snapshot(running = true, paused = true, phase = "paused, on trusted Wi-Fi", failedSinceJudged = 4), Stats.state.value)
        } finally {
            Stats.update { before }
        }
    }

    @Test
    fun `the log keeps the newest 50 lines, newest first`() {
        val before = Stats.state.value
        try {
            Stats.update { Stats.Snapshot() }
            for (n in 1..60) Stats.log("line $n")
            val log = Stats.state.value.log
            assertEquals(50, log.size)
            assertTrue(log.first(), log.first().endsWith("  line 60"))
            assertTrue(log.last(), log.last().endsWith("  line 11"))
        } finally {
            Stats.update { before }
        }
    }

    @Test
    fun `a check is counted under what it found`() {
        val none = Stats.Snapshot()
        assertEquals(none.copy(matches = 1, lastScore = 0.71f), Stats.counted(none, checked(owner)))
        assertEquals(none.copy(misses = 1, lastScore = 0.12f), Stats.counted(none, checked(CheckOutcome.Mismatch(0.12f))))
        assertEquals(none.copy(noFace = 1), Stats.counted(none, checked(CheckOutcome.NoFace("no face"))))
        assertEquals(none.copy(skipped = 1), Stats.counted(none, checked(CheckOutcome.Skipped("camera busy or unavailable"), light = null)))
        assertEquals(none, Stats.counted(none, checked(CheckOutcome.Interrupted, light = null)))
        assertEquals(none.copy(failed = 1, failedSinceJudged = 1), Stats.counted(none, checked(broken)))
        assertEquals(none.copy(failed = 1, failedSinceJudged = 1), Stats.counted(none, checked(broken, light = null)))
    }

    @Test
    fun `counting a check leaves the rest as it was, and takes the count of failed checks from the session`() {
        val earlier = Stats.Snapshot(
            running = true, phase = "checking", checks = 5, matches = 2, noFace = 1, failed = 2, failedSinceJudged = 2, lastScore = 0.6f, log = listOf("a line"),
        )
        val twoFailed = began.copy(failedSinceJudged = 2)
        assertEquals(earlier.copy(failed = 3, failedSinceJudged = 3), Stats.counted(earlier, checked(broken, session = twoFailed)))
        assertEquals("a check without a score leaves the last score", 0.6f, Stats.counted(earlier, checked(broken, session = twoFailed)).lastScore)
        assertEquals(earlier.copy(noFace = 2), Stats.counted(earlier, checked(CheckOutcome.NoFace("no face"), session = twoFailed)))
        assertEquals(earlier.copy(matches = 3, failedSinceJudged = 0, lastScore = 0.71f), Stats.counted(earlier, checked(owner, session = twoFailed)))
    }

    @Test
    fun `a guard that has stopped is not running, not paused and has no checks that fail`() {
        val was = Stats.Snapshot(running = true, paused = true, phase = "paused, on trusted Wi-Fi", checks = 9, failed = 4, failedSinceJudged = 4, log = listOf("a line"))
        assertEquals(was.copy(running = false, paused = false, phase = "", failedSinceJudged = 0), Stats.stopped(was))
    }

    // The log on the phone's storage

    private var clock = LocalDateTime.of(2026, 12, 23, 10, 0, 0)

    /** A line as the log writes it at the time [clock] shows. */
    private fun line(msg: String) = LogLines.line(clock, msg)

    /** Runs [test] with an empty log in memory, no storage and the time standing at [clock]. Leaves [Stats] as it was. */
    private fun withStats(test: () -> Unit) {
        val before = Stats.state.value
        val nowBefore = Stats.now
        try {
            Stats.keepLogOn(null, atOnce)
            Stats.update { Stats.Snapshot() }
            Stats.now = { clock }
            test()
        } finally {
            Stats.keepLogOn(null, atOnce)
            Stats.now = nowBefore
            Stats.update { before }
        }
    }

    /** The app's process dies and a new one starts: memory is empty again, and the log is looked for on storage. */
    private fun restartApp() {
        Stats.keepLogOn(null, atOnce)
        Stats.update { Stats.Snapshot() }
        Stats.keepLogOn(ActivityLog(dir.root), atOnce)
    }

    /** A writer that does the work at once, on the thread of whoever gives it. */
    private val atOnce = Executor { it.run() }

    /** A writer that does its work only when it is told to, like a thread that has not had its turn. */
    private class Held : Executor {
        private val waiting = ArrayDeque<Runnable>()
        override fun execute(work: Runnable) { waiting.addLast(work) }
        fun runAll() { while (true) (waiting.removeFirstOrNull() ?: return).run() }
    }

    private val shownLog get() = Stats.state.value.log
    private val trouble get() = Stats.state.value.logTrouble

    private fun onStorage(folder: File = dir.root) = ActivityLog(folder).newest(10_000)

    private val gone get() = File(dir.root, "gone")

    /** A folder with a file in it where the log's earlier file should be: it can be neither read nor deleted. */
    private fun blockEarlierFile() {
        val earlier = File(dir.root, ActivityLog.FILE_NAME + ".1")
        assertTrue(earlier.mkdir())
        File(earlier, "in the way").writeText("x")
    }

    @Test
    fun `a line of the log says when it was logged and what happened`() = withStats {
        Stats.log("Protection on")
        clock = clock.plusSeconds(61)
        Stats.log("You (score 0.71, light 120)")
        assertEquals(listOf("2026-12-23 10:01:01  You (score 0.71, light 120)", "2026-12-23 10:00:00  Protection on"), shownLog)
    }

    @Test
    fun `a line is put on storage as it is in memory`() = withStats {
        Stats.keepLogOn(ActivityLog(dir.root), atOnce)
        Stats.log("first")
        Stats.log("second\nwith a line break")
        Stats.log("third with a zero\u0000byte and a back\\slash")
        assertEquals(listOf(line("third with a zero\u0000byte and a back\\slash"), line("second\nwith a line break"), line("first")), shownLog)
        assertEquals(ActivityLog.Read(shownLog, null), onStorage())
    }

    @Test
    fun `a line too long for storage is cut in memory as well`() = withStats {
        Stats.keepLogOn(ActivityLog(dir.root), atOnce)
        Stats.log("x".repeat(1500))
        assertEquals(listOf(line("x".repeat(1500)).take(ActivityLog.MAX_ENTRY)), shownLog)
        assertEquals(ActivityLog.Read(shownLog, null), onStorage())
    }

    @Test
    fun `without storage a line is in memory only`() = withStats {
        Stats.log("first")
        assertEquals(listOf(line("first")), shownLog)
        assertEquals(emptyList<String>(), dir.root.list()!!.toList())
        assertNull(trouble)
    }

    @Test
    fun `once storage is taken away, a line is in memory only`() = withStats {
        Stats.keepLogOn(ActivityLog(dir.root), atOnce)
        Stats.log("first")
        Stats.keepLogOn(null, atOnce)
        Stats.log("second")
        assertEquals(listOf(line("second"), line("first")), shownLog)
        assertEquals(listOf(line("first")), onStorage().entries)
    }

    @Test
    fun `the log is still there after the app has been restarted, and goes on`() = withStats {
        Stats.keepLogOn(ActivityLog(dir.root), atOnce)
        Stats.log("Protection on")
        Stats.log("Stopped: the phone has no PIN")
        val before = shownLog
        assertEquals(2, before.size)

        restartApp()
        assertEquals(before, shownLog)

        clock = clock.plusDays(1)
        Stats.log("Protection on")
        assertEquals(listOf("2026-12-24 10:00:00  Protection on") + before, shownLog)
        assertEquals(ActivityLog.Read(shownLog, null), onStorage())
    }

    @Test
    fun `after a restart the newest 50 lines are shown, and storage has kept the others`() = withStats {
        Stats.keepLogOn(ActivityLog(dir.root), atOnce)
        for (n in 1..60) Stats.log("line $n")
        restartApp()
        assertEquals(50, Stats.LOG_LINES)
        assertEquals((60 downTo 11).map { line("line $it") }, shownLog)
        assertEquals(60, onStorage().entries.size)
    }

    // The writer: nobody who logs waits for storage

    @Test
    fun `a line is in memory at once, and on storage when the writer has had its turn`() = withStats {
        val writer = Held()
        Stats.keepLogOn(ActivityLog(dir.root), writer)
        Stats.log("first")
        assertEquals(listOf(line("first")), shownLog)
        assertEquals("nothing is written yet", emptyList<String>(), dir.root.list()!!.toList())

        writer.runAll()
        assertEquals(listOf(line("first")), shownLog)
        assertEquals(ActivityLog.Read(shownLog, null), onStorage())
    }

    @Test
    fun `clearing does not wait for storage either`() = withStats {
        val writer = Held()
        Stats.keepLogOn(ActivityLog(dir.root), writer)
        Stats.log("first")
        writer.runAll()

        Stats.reset()
        assertEquals(emptyList<String>(), shownLog)
        assertEquals("not deleted yet", listOf(line("first")), onStorage().entries)

        writer.runAll()
        assertEquals(emptyList<String>(), dir.root.list()!!.toList())
    }

    /** Storage that stops answering at its first call of [stallIn], until it is let go, or for a minute. */
    private class Stalled(dir: File, private val stallIn: String) : ActivityLog(dir) {
        val reached = CountDownLatch(1)
        val letGo = CountDownLatch(1)
        private fun stallAt(call: String) {
            if (call == stallIn && reached.count > 0) { reached.countDown(); letGo.await(60, TimeUnit.SECONDS) }
        }
        override fun newest(max: Int): Read { stallAt("newest"); return super.newest(max) }
        override fun append(entry: String): String? { stallAt("append"); return super.append(entry) }
        override fun clear(): Boolean { stallAt("clear"); return super.clear() }
    }

    /**
     * With a thread of its own stuck in storage's [stallIn], another thread logs, clears and logs
     * again. It must come back, with memory as it left it, and storage must follow once it answers.
     * [bringOn] is what makes the writer call [stallIn].
     */
    private fun notKeptWaitingBy(stallIn: String, bringOn: () -> Unit) = withStats {
        val storage = Stalled(dir.root, stallIn)
        val writer = Executors.newSingleThreadExecutor { Thread(it, "test-writer").apply { isDaemon = true } }
        val back = CountDownLatch(1)
        var caller: Thread? = null
        try {
            Stats.keepLogOn(storage, writer)
            bringOn()
            assertTrue("storage was not called", storage.reached.await(30, TimeUnit.SECONDS))

            // On a thread of its own, so that this test fails, and does not hang, if it is kept waiting.
            caller = thread(isDaemon = true) {
                Stats.log("second")
                Stats.reset()
                Stats.log("third")
                back.countDown()
            }
            assertTrue("kept waiting for storage", back.await(10, TimeUnit.SECONDS))
            assertEquals(listOf(line("third")), shownLog)
            assertNull(trouble)
        } finally {
            storage.letGo.countDown()
            caller?.join(30_000)
        }
        val done = CountDownLatch(1)
        Stats.afterWriter { done.countDown() }
        assertTrue("the writer did not finish", done.await(30, TimeUnit.SECONDS))
        writer.shutdown()
        assertEquals(listOf(line("third")), shownLog)
        assertEquals(ActivityLog.Read(listOf(line("third")), null), onStorage())
    }

    @Test
    fun `while storage does not answer the reading of the earlier lines, whoever logs or clears is not kept waiting`() {
        File(dir.root, ActivityLog.FILE_NAME).writeText("from the run before\n")
        notKeptWaitingBy("newest") {}
    }

    @Test
    fun `while storage does not answer the writing of a line, whoever logs or clears is not kept waiting`() =
        notKeptWaitingBy("append") { Stats.log("first") }

    @Test
    fun `while storage does not answer the deleting of the log, whoever logs or clears is not kept waiting`() =
        notKeptWaitingBy("clear") { Stats.log("first"); Stats.reset() }

    @Test
    fun `storage gets the lines and the clearing in the order in which they happened`() = withStats {
        val writer = Held()
        Stats.keepLogOn(ActivityLog(dir.root), writer)
        Stats.log("before the clearing")
        Stats.reset()
        Stats.log("after it")
        assertEquals(listOf(line("after it")), shownLog)

        writer.runAll()
        assertEquals(ActivityLog.Read(listOf(line("after it")), null), onStorage())
    }

    @Test
    fun `lines logged before the earlier run's were read stay above them`() = withStats {
        ActivityLog(dir.root).append("2026-12-22 10:00:00  from the earlier run")
        val writer = Held()
        Stats.keepLogOn(ActivityLog(dir.root), writer)
        Stats.log("from this run")
        assertEquals(listOf(line("from this run")), shownLog)

        writer.runAll()
        assertEquals(listOf(line("from this run"), "2026-12-22 10:00:00  from the earlier run"), shownLog)
        assertEquals(ActivityLog.Read(shownLog, null), onStorage())
    }

    @Test
    fun `with lines of this run in memory, no more than 50 are held either`() = withStats {
        val earlier = ActivityLog(dir.root)
        for (n in 1..60) earlier.append("2026-12-22 10:00:00  earlier $n")
        val writer = Held()
        Stats.keepLogOn(ActivityLog(dir.root), writer)
        Stats.log("from this run")
        writer.runAll()
        assertEquals(listOf(line("from this run")) + (60 downTo 12).map { "2026-12-22 10:00:00  earlier $it" }, shownLog)
    }

    @Test
    fun `a log cleared before the earlier run's lines were read does not get them back`() = withStats {
        val earlier = ActivityLog(dir.root)
        earlier.append("2026-12-22 10:00:00  earlier 1")
        earlier.append("2026-12-22 10:00:00  earlier 2")
        val writer = Held()
        Stats.keepLogOn(ActivityLog(dir.root), writer)
        Stats.log("before the clearing")
        Stats.reset()
        Stats.log("after it")

        writer.runAll()
        assertEquals(listOf(line("after it")), shownLog)
        assertEquals(ActivityLog.Read(shownLog, null), onStorage())
    }

    @Test
    fun `lines logged while another thread reads the earlier run's end up above them, in memory as on storage`() = withStats {
        repeat(30) { round ->
            Stats.keepLogOn(null, atOnce)
            Stats.update { Stats.Snapshot() }
            val earlier = ActivityLog(dir.root)
            assertTrue(earlier.clear())
            for (n in 1..20) earlier.append("2026-12-22 10:00:00  round $round earlier $n")

            val thread = Executors.newSingleThreadExecutor()
            Stats.keepLogOn(ActivityLog(dir.root), thread)
            for (n in 1..20) Stats.log("round $round line $n")
            thread.shutdown()
            assertTrue(thread.awaitTermination(30, TimeUnit.SECONDS))

            val expected = (20 downTo 1).map { line("round $round line $it") } + (20 downTo 1).map { "2026-12-22 10:00:00  round $round earlier $it" }
            assertEquals("round $round", expected, shownLog)
            assertEquals("round $round", ActivityLog.Read(expected, null), onStorage())
        }
    }

    // The app's own writer

    /** Waits until the app's writer has done all it was given. */
    private fun writerDone() {
        val done = CountDownLatch(1)
        Stats.afterWriter { done.countDown() }
        assertTrue("the writer did not finish", done.await(30, TimeUnit.SECONDS))
    }

    @Test
    fun `in the app the log is written by a thread of its own`() = withStats {
        val worker = AtomicReference<String>()
        Stats.keepLogIn(dir.root)
        Stats.afterWriter { worker.set(Thread.currentThread().name) }
        writerDone()
        assertEquals("activity-log", worker.get())
        assertTrue(Thread.currentThread().name != worker.get())
    }

    @Test
    fun `the app's writer is one thread, so that its work is done one piece after another`() = withStats {
        Stats.keepLogIn(dir.root)
        val hold = CountDownLatch(1)
        val workers = Collections.synchronizedList(mutableListOf<Thread>())
        val order = Collections.synchronizedList(mutableListOf<String>())
        // The first piece of work keeps its thread until the second has been handed over. A writer
        // with another thread to spare would give the second to that one.
        // It waits no longer than ten seconds, so that a writer that does the work at once, on this
        // thread, makes the tests fail and not hang.
        Stats.afterWriter { workers += Thread.currentThread(); hold.await(10, TimeUnit.SECONDS); order += "first" }
        Stats.afterWriter { workers += Thread.currentThread(); order += "second" }
        hold.countDown()
        writerDone()
        assertEquals(listOf("first", "second"), order.toList())
        assertEquals(2, workers.size)
        assertTrue("both on the same thread", workers[0] === workers[1])
    }

    @Test
    fun `when the app starts, the log says so above the lines of the earlier run`() = withStats {
        ActivityLog(dir.root).append("2026-12-22 10:00:00  from the earlier run")
        Stats.keepLogIn(dir.root)
        Stats.log("Protection on")
        writerDone()
        assertEquals(listOf(line("Protection on"), line("The app started"), "2026-12-22 10:00:00  from the earlier run"), shownLog)
        assertEquals(ActivityLog.Read(shownLog, null), onStorage())
        assertNull(trouble)
    }

    @Test
    fun `with a thread of its own for storage, lines from several threads are on storage in the order they have in memory`() = withStats {
        val thread = Executors.newSingleThreadExecutor()
        Stats.keepLogOn(ActivityLog(dir.root), thread)
        val loggers = (1..8).map { t -> Thread { for (n in 1..50) Stats.log("thread $t line $n") } }
        loggers.forEach { it.start() }
        loggers.forEach { it.join() }
        thread.shutdown()
        assertTrue(thread.awaitTermination(30, TimeUnit.SECONDS))

        val stored = onStorage().entries
        assertEquals(400, stored.size)
        assertEquals(shownLog, stored.take(Stats.LOG_LINES))
        assertNull(trouble)
    }

    @Test
    fun `lines logged from several threads at once are on storage in the order they have in memory`() = withStats {
        Stats.keepLogOn(ActivityLog(dir.root), atOnce)
        repeat(40) { round ->
            Stats.reset()
            val go = CountDownLatch(1)
            val threads = (1..8).map { t -> Thread { go.await(); for (n in 1..10) Stats.log("round $round thread $t line $n") } }
            threads.forEach { it.start() }
            go.countDown()
            threads.forEach { it.join() }
            val stored = onStorage().entries
            assertEquals(80, stored.size)
            assertEquals("round $round", shownLog, stored.take(Stats.LOG_LINES))
        }
    }

    @Test
    fun `a writer that takes no more work does not stop whoever logs, and that is shown`() = withStats {
        Stats.keepLogOn(ActivityLog(dir.root)) { throw RejectedExecutionException("shut down") }
        Stats.log("first")
        Stats.reset()
        Stats.log("second")
        assertEquals(listOf(line("second")), shownLog)
        assertEquals("RejectedExecutionException: shut down", trouble)
    }

    @Test
    fun `a writer that cannot even take the work, for want of memory, does not stop whoever logs either`() = withStats {
        Stats.keepLogOn(ActivityLog(dir.root)) { throw OutOfMemoryError("no thread") }
        Stats.log("first")
        Stats.reset()
        Stats.log("second")
        assertEquals(listOf(line("second")), shownLog)
        assertEquals("OutOfMemoryError: no thread", trouble)
    }

    @Test
    fun `whatever goes wrong in the writer's work is shown, and does not leave the writer`() = withStats {
        val writer = Held()
        Stats.keepLogOn(ActivityLog(gone), writer)
        Stats.log("first")
        Stats.log("second")
        // The note about missing lines needs the time. This is the time failing as nothing should: not with an exception.
        Stats.now = { throw StackOverflowError("too deep") }
        writer.runAll()
        assertEquals("StackOverflowError: too deep", trouble)
        assertEquals(listOf(line("second"), line("first")), shownLog)
    }

    // When storage fails

    @Test
    fun `while lines cannot be written, the screen says so above the list, and why`() = withStats {
        Stats.keepLogOn(ActivityLog(gone), atOnce)
        assertNull(trouble)
        assertNull(Stats.logNote(Stats.state.value))

        Stats.log("first")
        assertTrue(trouble, trouble!!.startsWith("FileNotFoundException"))
        assertEquals("${Stats.NOT_WRITTEN}: $trouble", Stats.logNote(Stats.state.value))
        assertEquals("the list holds the line and nothing else", listOf(line("first")), shownLog)
    }

    @Test
    fun `the note stays for as long as lines cannot be written, however many there are`() = withStats {
        Stats.keepLogOn(ActivityLog(gone), atOnce)
        for (n in 1..60) Stats.log("line $n")
        assertEquals(50, shownLog.size)
        assertTrue(trouble, trouble!!.startsWith("FileNotFoundException"))
    }

    @Test
    fun `the note goes when a line can be written again`() = withStats {
        Stats.keepLogOn(ActivityLog(gone), atOnce)
        Stats.log("first")
        assertTrue(gone.mkdir())
        Stats.log("second")
        assertNull(trouble)
        assertNull(Stats.logNote(Stats.state.value))
    }

    @Test
    fun `when storage can be written again, it says where lines are missing and how many`() = withStats {
        Stats.keepLogOn(ActivityLog(gone), atOnce)
        Stats.log("first")
        Stats.log("second")
        assertTrue(gone.mkdir())
        clock = clock.plusMinutes(5)
        Stats.log("third")

        val third = "2026-12-23 10:05:00  third"
        val missing = "2026-12-23 10:05:00  ${Stats.MISSING} 2"
        assertEquals(ActivityLog.Read(listOf(third, missing), null), onStorage(gone))
        assertEquals("memory lacks nothing, and has no note", listOf(third, "2026-12-23 10:00:00  second", "2026-12-23 10:00:00  first"), shownLog)

        Stats.log("fourth")
        assertEquals("it is said once", listOf(line("fourth"), third, missing), onStorage(gone).entries)
    }

    @Test
    fun `when storage fails a second time, the lines are counted anew`() = withStats {
        Stats.keepLogOn(ActivityLog(gone), atOnce)
        Stats.log("first")
        assertTrue(gone.mkdir())
        Stats.log("second")
        assertEquals(listOf(line("second"), line("${Stats.MISSING} 1")), onStorage(gone).entries)

        assertTrue(gone.deleteRecursively())
        Stats.log("third")
        Stats.log("fourth")
        Stats.log("fifth")
        assertTrue(trouble, trouble!!.startsWith("FileNotFoundException"))
        assertTrue(gone.mkdir())
        Stats.log("sixth")
        assertEquals(listOf(line("sixth"), line("${Stats.MISSING} 3")), onStorage(gone).entries)
        assertNull(trouble)
    }

    @Test
    fun `lines that were not written are no longer counted once the log has been cleared`() = withStats {
        Stats.keepLogOn(ActivityLog(gone), atOnce)
        Stats.log("first")
        assertTrue(gone.mkdir())
        Stats.reset()
        Stats.log("second")
        assertEquals(listOf(line("second")), shownLog)
        assertEquals(ActivityLog.Read(shownLog, null), onStorage(gone))
    }

    @Test
    fun `lines that were not written are not counted against another place of storage`() = withStats {
        Stats.keepLogOn(ActivityLog(gone), atOnce)
        Stats.log("first")
        assertTrue(trouble != null)

        Stats.keepLogOn(ActivityLog(dir.root), atOnce)
        assertNull("what was wrong with the other place is not shown for this one", trouble)
        Stats.log("second")
        assertEquals(listOf(line("second"), line("first")), shownLog)
        assertEquals(listOf(line("second")), onStorage().entries)
    }

    @Test
    fun `earlier lines that cannot be read are said, in the log itself`() = withStats {
        ActivityLog(dir.root).append("2026-12-22 10:00:00  from the earlier run")
        blockEarlierFile()
        Stats.keepLogOn(ActivityLog(dir.root), atOnce)
        assertEquals(2, shownLog.size)
        assertTrue(shownLog[0], shownLog[0].startsWith(line("${Stats.NOT_READ}: FileNotFoundException")))
        assertEquals("2026-12-22 10:00:00  from the earlier run", shownLog[1])
        assertEquals("it is on storage too", shownLog, onStorage().entries)
    }

    // Clearing

    @Test
    fun `clearing the counters clears the log on storage too`() = withStats {
        Stats.keepLogOn(ActivityLog(dir.root, maxBytes = 100), atOnce)
        for (n in 1..10) Stats.log("line $n")
        assertEquals(2, dir.root.list()!!.size)

        Stats.reset()
        assertEquals(emptyList<String>(), shownLog)
        assertEquals(emptyList<String>(), dir.root.list()!!.toList())

        restartApp()
        assertEquals("nothing comes back", emptyList<String>(), shownLog)
    }

    @Test
    fun `a log on storage that could not be deleted is said`() = withStats {
        blockEarlierFile()
        Stats.keepLogOn(ActivityLog(dir.root), atOnce)
        Stats.update { it.copy(log = emptyList()) }
        Stats.log("first")

        Stats.reset()
        assertEquals(listOf(line(Stats.NOT_DELETED)), shownLog)
    }

    @Test
    fun `clearing the counters without storage says nothing`() = withStats {
        Stats.log("first")
        Stats.reset()
        assertEquals(emptyList<String>(), shownLog)
    }

    @Test
    fun `clearing the counters leaves the note that the log cannot be written`() = withStats {
        Stats.keepLogOn(ActivityLog(gone), atOnce)
        Stats.log("first")
        val why = trouble
        assertTrue(why != null)
        Stats.reset()
        assertEquals(emptyList<String>(), shownLog)
        assertEquals(why, trouble)
    }

    @Test
    fun `clearing while others log leaves storage and memory with the same lines`() = withStats {
        Stats.keepLogOn(ActivityLog(dir.root), atOnce)
        repeat(150) { round ->
            val go = CountDownLatch(1)
            val loggers = (1..4).map { t -> Thread { go.await(); for (n in 1..20) Stats.log("round $round thread $t line $n") } }
            val clearer = Thread { go.await(); repeat(20) { Stats.reset() } }
            (loggers + clearer).forEach { it.start() }
            go.countDown()
            (loggers + clearer).forEach { it.join() }
            assertEquals("round $round", shownLog, onStorage().entries.take(Stats.LOG_LINES))
        }
    }
}
