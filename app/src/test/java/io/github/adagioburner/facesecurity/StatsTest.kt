package io.github.adagioburner.facesecurity

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class StatsTest {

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
}
