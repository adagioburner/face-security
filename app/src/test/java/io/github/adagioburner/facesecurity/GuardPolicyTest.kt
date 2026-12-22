package io.github.adagioburner.facesecurity

import io.github.adagioburner.facesecurity.GuardPolicy.Counter
import io.github.adagioburner.facesecurity.GuardPolicy.State
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GuardPolicyTest {

    private val interval = 30_000L
    private val retry = 5_000L
    private val settings = GuardPolicy.Settings(
        intervalMs = interval,
        retryMs = retry,
        missesToLock = 2,
        noFaceToLock = 3,
        lockOnSuddenDark = true,
    )
    private val fresh = GuardPolicy.start(nowMs = 0, waitMs = interval)

    /** A state as a check at time 0 would leave it: the next check is due when the wait is over. */
    private fun state(misses: Int = 0, noFaces: Int = 0, prevLight: Float? = null, delayMs: Long = interval, owedLock: String? = null) =
        State(misses, noFaces, prevLight, owedLock, delayMs, dueAtMs = delayMs)

    private fun State.waiting(delayMs: Long, from: Long = 0) = copy(delayMs = delayMs, dueAtMs = from + delayMs)

    private fun after(
        state: State,
        outcome: CheckOutcome,
        light: Float? = 120f,
        s: GuardPolicy.Settings = settings,
        now: Long = 0,
        graceLeft: Long = 0,
    ) = GuardPolicy.afterCheck(state, outcome, light, s, now, graceLeft)

    private fun skipInDark(lux: Float?, prevLight: Float?, enabled: Boolean = true, owedLock: String? = null) =
        GuardPolicy.skipCameraInDark(enabled, lux, state(prevLight = prevLight, owedLock = owedLock))

    private val match = CheckOutcome.Match(0.71f)
    private val stranger = CheckOutcome.Mismatch(0.12f)
    private val nobody = CheckOutcome.NoFace("no face")

    // Recognised

    @Test
    fun `a match clears both counts and is counted with its score`() {
        val step = after(state(misses = 1, noFaces = 2, prevLight = 100f), match)
        assertEquals(0, step.state.misses)
        assertEquals(0, step.state.noFaces)
        assertEquals(Counter.Matches, step.counter)
        assertEquals(0.71f, step.score)
        assertNull(step.lock)
        assertEquals("You (score %.2f, light %.0f)".format(0.71f, 120f), step.log)
    }

    @Test
    fun `matches in a row stretch the wait to at most twice the interval`() {
        var state = fresh
        val waits = List(4) {
            state = after(state, match).state
            state.delayMs
        }
        assertEquals(listOf(45_000L, 60_000L, 60_000L, 60_000L), waits)
    }

    @Test
    fun `a match after a short wait goes back to the full interval first`() {
        assertEquals(interval, after(fresh.waiting(retry), match).state.delayMs)
    }

    @Test
    fun `a match in dim light says so in the log`() {
        assertEquals("You (score %.2f, light %.0f, dim)".format(0.71f, 20f), after(fresh.copy(prevLight = 22f), match, light = 20f).log)
    }

    // Someone else

    @Test
    fun `an unrecognised face is counted and checked again soon`() {
        val step = after(fresh, stranger)
        assertEquals(1, step.state.misses)
        assertEquals(retry, step.state.delayMs)
        assertEquals(Counter.Misses, step.counter)
        assertEquals(0.12f, step.score)
        assertNull(step.lock)
        assertEquals("Not you (score %.2f, light %.0f), 1/2".format(0.12f, 120f), step.log)
    }

    @Test
    fun `the phone locks when the set number of checks in a row saw someone else`() {
        val first = after(fresh, stranger)
        val second = after(first.state, stranger)
        assertEquals("unrecognized face", second.lock)
        assertEquals(0, second.state.misses)
        assertEquals("Not you (score %.2f, light %.0f), 2/2".format(0.12f, 120f), second.log)
    }

    @Test
    fun `with the setting at one, the first unrecognised face locks`() {
        assertEquals("unrecognized face", after(fresh, stranger, s = settings.copy(missesToLock = 1)).lock)
    }

    @Test
    fun `an unrecognised face clears the no-face count`() {
        assertEquals(0, after(fresh.copy(noFaces = 2), stranger).state.noFaces)
    }

    @Test
    fun `seeing nobody between two strangers does not clear the miss count`() {
        var state = after(fresh, stranger).state
        state = after(state, nobody).state
        assertEquals("unrecognized face", after(state, stranger).lock)
    }

    // Nobody in view

    @Test
    fun `no face in good light is counted towards the no-face lock`() {
        val step = after(fresh, nobody)
        assertEquals(1, step.state.noFaces)
        assertEquals(interval, step.state.delayMs)
        assertEquals(Counter.NoFace, step.counter)
        assertNull(step.score)
        assertNull(step.lock)
        assertEquals("No face (no face, light %.0f), 1/3".format(120f), step.log)
    }

    @Test
    fun `the phone locks when the set number of checks in a row saw no face`() {
        var state = fresh
        repeat(2) { state = after(state, nobody).state }
        val third = after(state, nobody)
        assertEquals("no face seen 3 times", third.lock)
        assertEquals(0, third.state.noFaces)
    }

    @Test
    fun `no face never locks when that setting is off`() {
        var state = fresh
        repeat(20) {
            val step = after(state, nobody, s = settings.copy(noFaceToLock = 0))
            assertNull(step.lock)
            assertEquals("No face (no face, light %.0f)".format(120f), step.log)
            state = step.state
        }
        assertEquals(0, state.noFaces)
    }

    @Test
    fun `no face in low light is not counted and does not clear the count`() {
        val step = after(state(noFaces = 2, prevLight = 35f), nobody, light = 30f)
        assertEquals(2, step.state.noFaces)
        assertNull(step.lock)
        assertEquals(Counter.NoFace, step.counter)
        assertEquals("No face (no face, light %.0f), low light, not counted".format(30f), step.log)
    }

    @Test
    fun `a face too dark to judge is not counted even when the scene is bright`() {
        val step = after(fresh.copy(noFaces = 2), CheckOutcome.NoFace(GuardPolicy.TOO_DARK), light = 120f)
        assertEquals(2, step.state.noFaces)
        assertNull(step.lock)
    }

    @Test
    fun `no face with no picture at all is treated as low light`() {
        val step = after(fresh.copy(noFaces = 2), nobody, light = null)
        assertEquals(2, step.state.noFaces)
        assertEquals("No face (no face, light %.0f), low light, not counted".format(-1f), step.log)
    }

    @Test
    fun `a percent sign in the reason is logged as it is`() {
        // The reason can carry the text of an error. Used as a format pattern, "100%" would throw
        // and stop the guard.
        val failed = CheckOutcome.NoFace("error: IllegalStateException: buffer 100% full")
        assertEquals(
            "No face (error: IllegalStateException: buffer 100%% full, light %.0f), 1/3".format(120f),
            after(fresh, failed).log,
        )
        assertEquals(
            "No face (error: IllegalStateException: buffer 100%% full, light %.0f), low light, not counted".format(30f),
            after(fresh, failed, light = 30f).log,
        )
        assertEquals("Skipped (camera 100% busy)", after(fresh, CheckOutcome.Skipped("camera 100% busy")).log)
    }

    // Checks that could not look

    @Test
    fun `a skipped check changes no count and keeps the light of the check before`() {
        val before = state(misses = 1, noFaces = 2, prevLight = 90f, delayMs = retry)
        val step = after(before, CheckOutcome.Skipped("camera busy or unavailable"), light = 10f)
        assertEquals(before.waiting(interval), step.state)
        assertEquals(Counter.Skipped, step.counter)
        assertNull(step.lock)
        assertEquals("Skipped (camera busy or unavailable)", step.log)
    }

    @Test
    fun `an interrupted check changes nothing, counts nothing and waits a full interval`() {
        val before = state(misses = 1, noFaces = 2, prevLight = 90f, delayMs = retry)
        val step = after(before, CheckOutcome.Interrupted, light = 10f)
        assertEquals(before.waiting(interval), step.state)
        assertNull(step.counter)
        assertNull(step.lock)
    }

    // Light

    @Test
    fun `every check that looked remembers its light for the next one`() {
        for (outcome in listOf(match, stranger, nobody)) {
            assertEquals(77f, after(fresh.copy(prevLight = 120f), outcome, light = 77f).state.prevLight)
        }
    }

    @Test
    fun `sudden darkness is a drop from normal light to dark by at least two and a half times`() {
        assertTrue(GuardPolicy.suddenDark(before = 50f, now = 20f))
        assertTrue(GuardPolicy.suddenDark(before = 200f, now = 25f))
        assertFalse("not dark enough now", GuardPolicy.suddenDark(before = 200f, now = 26f))
        assertFalse("was not in normal light", GuardPolicy.suddenDark(before = 49f, now = 5f))
        assertFalse("drop too small", GuardPolicy.suddenDark(before = 50f, now = 21f))
        assertFalse("no check before", GuardPolicy.suddenDark(before = null, now = 5f))
        assertFalse("no picture now", GuardPolicy.suddenDark(before = 200f, now = null))
    }

    @Test
    fun `sudden darkness without a confirmed face locks at once`() {
        for (outcome in listOf(stranger, nobody)) {
            val step = after(state(misses = 1, noFaces = 1, prevLight = 150f), outcome, light = 8f)
            assertEquals("sudden darkness", step.lock)
            assertEquals(0, step.state.misses)
            assertEquals(1, step.state.noFaces)
            assertEquals(8f, step.state.prevLight)
            assertEquals(interval, step.state.delayMs)
            assertEquals("Sudden darkness (light %.0f → %.0f), face not confirmed".format(150f, 8f), step.log)
        }
    }

    @Test
    fun `sudden darkness counts a no-face check but not a stranger's score`() {
        val dark = fresh.copy(prevLight = 150f)
        assertEquals(Counter.NoFace, after(dark, nobody, light = 8f).counter)
        val step = after(dark, stranger, light = 8f)
        assertNull(step.counter)
        assertNull(step.score)
    }

    @Test
    fun `sudden darkness does not lock when the owner's face is confirmed`() {
        val step = after(fresh.copy(prevLight = 150f), match, light = 8f)
        assertNull(step.lock)
        assertEquals(Counter.Matches, step.counter)
    }

    @Test
    fun `sudden darkness does not lock when that setting is off`() {
        val step = after(fresh.copy(prevLight = 150f), nobody, light = 8f, s = settings.copy(lockOnSuddenDark = false))
        assertNull(step.lock)
    }

    @Test
    fun `a skipped check in between does not hide a sudden drop`() {
        var state = after(fresh, match, light = 150f).state
        state = after(state, CheckOutcome.Skipped("timeout"), light = null).state
        assertEquals("sudden darkness", after(state, nobody, light = 8f).lock)
    }

    @Test
    fun `the camera is left off in the dark only when the sensor reads below 3 lux and the setting is on`() {
        assertTrue(skipInDark(lux = 2.9f, prevLight = 20f))
        assertFalse(skipInDark(lux = 3f, prevLight = 20f))
        assertFalse(skipInDark(lux = 0f, prevLight = 20f, enabled = false))
        assertFalse("no light sensor", skipInDark(lux = null, prevLight = 20f))
    }

    @Test
    fun `the camera is not left off when the check before was in normal light`() {
        assertFalse(skipInDark(lux = 0f, prevLight = 50f))
        assertTrue(skipInDark(lux = 0f, prevLight = 49f))
    }

    @Test
    fun `the camera is not left off while it has no reading of its own`() {
        assertFalse(skipInDark(lux = 0f, prevLight = null))
    }

    @Test
    fun `after an unlock, a pause or a long time off the camera looks once, whatever it saw before`() {
        // Before each of them the camera had seen a dim room, so the sensor was believed.
        val dim = began.copy(state = used.copy(prevLight = 20f))
        assertTrue(GuardPolicy.skipCameraInDark(enabled = true, lux = 0f, state = dim.state))
        val paused = GuardPolicy.pauseIs(dim, wifi, nowMs = 50_000, intervalMs = interval).session
        val afterThat = mapOf(
            "an unlock" to back(dim, UnlockTracker.Return.Unlocked, now = 50_000).session,
            "a long time off" to back(dim, UnlockTracker.Return.LongBreak, now = 50_000).session,
            "a pause" to GuardPolicy.pauseIs(paused, null, nowMs = 60_000, intervalMs = interval).session,
        )
        for ((what, session) in afterThat) {
            assertFalse(what, GuardPolicy.skipCameraInDark(enabled = true, lux = 0f, state = session.state))
            // Once the camera has seen the dark for itself, the sensor is enough again.
            val looked = after(session.state, CheckOutcome.NoFace(GuardPolicy.TOO_DARK), light = 6f, now = 70_000).state
            assertTrue(what, GuardPolicy.skipCameraInDark(enabled = true, lux = 0f, state = looked))
        }
        val shortBreak = back(dim, UnlockTracker.Return.ShortBreak, now = 50_000).session
        assertTrue("a short time off changes nothing", GuardPolicy.skipCameraInDark(enabled = true, lux = 0f, state = shortBreak.state))
    }

    @Test
    fun `after a check that ended without a picture the camera looks again`() {
        // It has seen nothing, dark or bright. Before it, the camera had seen the dark.
        val sawDark = state(prevLight = 6f)
        assertTrue(GuardPolicy.skipCameraInDark(enabled = true, lux = 0f, state = sawDark))
        val failed = after(sawDark, CheckOutcome.NoFace("error: IllegalStateException: Image is already closed"), light = null).state
        assertNull(failed.prevLight)
        assertFalse(GuardPolicy.skipCameraInDark(enabled = true, lux = 0f, state = failed))
    }

    @Test
    fun `a check that could not look leaves the camera's last reading as it was`() {
        val busy = CheckOutcome.Skipped("camera busy or unavailable")
        val noReading = after(fresh, busy, light = null).state
        assertFalse("still none, so the camera looks", GuardPolicy.skipCameraInDark(enabled = true, lux = 0f, state = noReading))
        val sawDark = after(state(prevLight = 6f), busy, light = null).state
        assertTrue("the dark it saw before still stands", GuardPolicy.skipCameraInDark(enabled = true, lux = 0f, state = sawDark))
    }

    // When the next check is due

    @Test
    fun `a check sets the next one due after its wait, counted from the end of the check`() {
        assertEquals(1_000_000 + 45_000L, after(fresh, match, now = 1_000_000).state.dueAtMs)
        assertEquals(1_000_000 + retry, after(fresh, stranger, now = 1_000_000).state.dueAtMs)
        assertEquals(1_000_000 + interval, after(fresh, nobody, now = 1_000_000).state.dueAtMs)
        assertEquals(1_000_000 + interval, after(fresh, CheckOutcome.Skipped("timeout"), now = 1_000_000).state.dueAtMs)
        assertEquals(1_000_000 + interval, after(fresh, CheckOutcome.Interrupted, now = 1_000_000).state.dueAtMs)
    }

    @Test
    fun `a fresh start has nothing counted and the first check a full wait away`() {
        assertEquals(State(delayMs = interval, dueAtMs = 5_000 + interval), GuardPolicy.start(nowMs = 5_000, waitMs = interval))
    }

    @Test
    fun `a reason to look early brings the check forward to three seconds from now`() {
        val state = used.waiting(45_000, from = 100_000)
        val soon = GuardPolicy.checkSoon(state, nowMs = 110_000)
        assertEquals(state.copy(delayMs = 3_000, dueAtMs = 113_000), soon)
    }

    @Test
    fun `a reason to look early never pushes back a check that was closer or overdue`() {
        val closer = used.copy(delayMs = 1_200, dueAtMs = 110_500)
        assertEquals(closer, GuardPolicy.checkSoon(closer, nowMs = 110_000))
        val overdue = used.copy(delayMs = 30_000, dueAtMs = 90_000)
        assertEquals(90_000L, GuardPolicy.checkSoon(overdue, nowMs = 110_000).dueAtMs)
    }

    @Test
    fun `leaving the camera off in the dark tries again a full interval later and keeps the rest`() {
        val state = used.copy(prevLight = 20f)
        assertEquals(state.waiting(interval, from = 200_000), GuardPolicy.afterDarkSkip(state, nowMs = 200_000, intervalMs = interval))
    }

    @Test
    fun `checks resume three seconds after a pause, with a fresh start`() {
        assertEquals(GuardPolicy.start(70_000, 3_000), GuardPolicy.afterPause(nowMs = 70_000, intervalMs = interval, hurry = true))
    }

    @Test
    fun `after one of the app's camera screens the first check waits a full interval`() {
        assertEquals(GuardPolicy.start(70_000, interval), GuardPolicy.afterPause(nowMs = 70_000, intervalMs = interval, hurry = false))
    }

    // Back in use after the screen was off or locked

    private val used = state(misses = 1, noFaces = 2, prevLight = 150f, delayMs = 45_000)

    @Test
    fun `a real unlock starts afresh with a full interval before the first check`() {
        val owing = used.copy(owedLock = "unrecognized face")
        assertEquals(GuardPolicy.start(9_000, interval), GuardPolicy.backInUse(owing, UnlockTracker.Return.Unlocked, nowMs = 9_000, intervalMs = interval))
    }

    @Test
    fun `a screen that only went off and on keeps the counts and the light, and the check comes within three seconds`() {
        val back = GuardPolicy.backInUse(used, UnlockTracker.Return.ShortBreak, nowMs = 9_000, intervalMs = interval)
        assertEquals(used.copy(delayMs = 3_000, dueAtMs = 12_000), back)
    }

    @Test
    fun `a check that came due while the screen was off is due at once when it is back on`() {
        val back = GuardPolicy.backInUse(used, UnlockTracker.Return.ShortBreak, nowMs = 50_000, intervalMs = interval)
        assertEquals(45_000L, back.dueAtMs)
        assertEquals(used.misses, back.misses)
    }

    @Test
    fun `a long time off with no unlock forgets the light, and nothing else`() {
        val soon = used.waiting(45_000, from = 9_000) // the check is due at 54 s
        val back = GuardPolicy.backInUse(soon, UnlockTracker.Return.LongBreak, nowMs = 10_000, intervalMs = interval)
        assertEquals(soon.copy(prevLight = null, delayMs = 3_000, dueAtMs = 13_000), back)
    }

    @Test
    fun `a check that came due during a long time off is due at once, with the counts kept`() {
        val back = GuardPolicy.backInUse(used, UnlockTracker.Return.LongBreak, nowMs = 500_000, intervalMs = interval)
        assertEquals(45_000L, back.dueAtMs)
        assertEquals(used.misses, back.misses)
        assertEquals(used.noFaces, back.noFaces)
        assertNull(back.prevLight)
    }

    @Test
    fun `a lock that is owed stays owed over a short break and over a long one`() {
        val owing = used.copy(owedLock = "unrecognized face")
        for (kind in listOf(UnlockTracker.Return.ShortBreak, UnlockTracker.Return.LongBreak)) {
            val back = GuardPolicy.backInUse(owing, kind, nowMs = 500_000, intervalMs = interval)
            assertEquals("$kind", "unrecognized face", back.owedLock)
            assertEquals("$kind", "unrecognized face", after(back, nobody, light = 30f, now = 500_500).lock)
        }
    }

    @Test
    fun `waiting a minute with the screen off does not clear an unrecognised face`() {
        // One unrecognised face, then the screen goes off before the next check and stays off for a minute. And again.
        var state = after(fresh, stranger, now = 0).state
        var now = 0L
        repeat(20) {
            now += 61_000
            state = GuardPolicy.backInUse(state, UnlockTracker.Return.LongBreak, now, interval)
            assertTrue("the check is overdue, not pushed back", state.dueAtMs <= now)
            assertEquals(1, state.misses)
        }
        assertEquals("unrecognized face", after(state, stranger, now = now).lock)
    }

    @Test
    fun `switching the screen off and on, however often, never pushes a check back`() {
        // A check at time 0 saw an unrecognised face, so the next is due after the retry time.
        var state = after(fresh, stranger, now = 0).state
        val due = state.dueAtMs
        assertEquals(retry, due)
        var now = 0L
        while (now < 120_000) {
            now += 700 // off and on again, faster than any check could be scheduled
            state = GuardPolicy.backInUse(state, UnlockTracker.Return.ShortBreak, now, interval)
            assertTrue("at $now ms the check is due at ${state.dueAtMs}", state.dueAtMs <= due)
            assertEquals(1, state.misses)
        }
        assertEquals("unrecognized face", after(state, stranger, now = now).lock)
    }

    @Test
    fun `switching the screen off and on does not hide a sudden drop into darkness`() {
        var state = after(fresh, match, light = 150f).state
        state = GuardPolicy.backInUse(state, UnlockTracker.Return.ShortBreak, nowMs = 20_000, intervalMs = interval)
        assertFalse(GuardPolicy.skipCameraInDark(enabled = true, lux = 0f, state = state))
        assertEquals("sudden darkness", after(state, nobody, light = 8f, now = 23_000).lock)
    }

    // The time after an unlock

    @Test
    fun `no lock for ten seconds after an unlock`() {
        assertEquals(10_000L, GuardPolicy.graceLeftMs(sinceUnlockMs = 0))
        assertEquals(6_000L, GuardPolicy.graceLeftMs(sinceUnlockMs = 4_000))
        assertEquals(1L, GuardPolicy.graceLeftMs(sinceUnlockMs = 9_999))
        assertEquals(0L, GuardPolicy.graceLeftMs(sinceUnlockMs = 10_000))
        assertEquals(0L, GuardPolicy.graceLeftMs(sinceUnlockMs = 3_600_000))
        assertEquals("never longer than ten seconds", 10_000L, GuardPolicy.graceLeftMs(sinceUnlockMs = -5))
    }

    @Test
    fun `a lock that falls into the time after an unlock is owed, and the next check comes when that time ends`() {
        val first = after(fresh, stranger, now = 3_000, graceLeft = 7_000)
        assertNull(first.state.owedLock)
        val second = after(first.state, stranger, now = 8_000, graceLeft = 2_000)
        assertNull(second.lock)
        assertEquals("unrecognized face", second.state.owedLock)
        assertEquals(10_000L, second.state.dueAtMs)
        assertEquals("Not you (score %.2f, light %.0f), 2/2".format(0.12f, 120f) + GuardPolicy.PUT_OFF, second.log)
        assertEquals(Counter.Misses, second.counter)
    }

    @Test
    fun `the check after a lock was put off comes no sooner than a second later`() {
        val step = after(state(misses = 1), stranger, now = 9_900, graceLeft = 100)
        assertEquals(10_900L, step.state.dueAtMs)
    }

    @Test
    fun `a lock that is put off does not hold back the check that was coming anyway`() {
        // The usual re-check falls inside the time after the unlock. It still comes, so that the
        // first check to end after that time is never later than it used to be.
        val step = after(state(misses = 1), stranger, now = 2_000, graceLeft = 8_000)
        assertEquals("unrecognized face", step.state.owedLock)
        assertEquals(2_000 + retry, step.state.dueAtMs)
        val next = after(step.state, stranger, now = 7_500, graceLeft = 2_500)
        assertNull(next.lock)
        assertEquals("unrecognized face", next.state.owedLock)
        assertEquals("then when the time ends", 10_000L, next.state.dueAtMs)
        assertEquals("unrecognized face", after(next.state, stranger, now = 10_600).lock)
    }

    @Test
    fun `an owed lock happens at the first check after that time that does not see the owner`() {
        val owing = state(owedLock = "unrecognized face")
        for (outcome in listOf(stranger, nobody, CheckOutcome.NoFace(GuardPolicy.TOO_DARK))) {
            for (light in listOf(8f, 30f, 120f)) {
                val step = after(owing, outcome, light)
                assertEquals("$outcome $light", "unrecognized face", step.lock)
                assertNull(step.state.owedLock)
                assertEquals(0, step.state.misses)
                assertEquals(0, step.state.noFaces)
                assertTrue(step.log, step.log.endsWith(GuardPolicy.OWED))
            }
        }
    }

    @Test
    fun `an owed lock is cancelled when the owner is seen`() {
        val step = after(state(owedLock = "sudden darkness"), match)
        assertNull(step.lock)
        assertNull(step.state.owedLock)
        assertNull(after(step.state, nobody).lock)
    }

    @Test
    fun `a check that could not look leaves the lock owed and is tried again soon`() {
        val owing = state(owedLock = "unrecognized face")
        for (outcome in listOf(CheckOutcome.Skipped("camera busy or unavailable"), CheckOutcome.Interrupted)) {
            val step = after(owing, outcome, now = 12_000)
            assertNull("$outcome", step.lock)
            assertEquals("unrecognized face", step.state.owedLock)
            assertEquals(12_000 + retry, step.state.dueAtMs)
        }
    }

    @Test
    fun `a check that could not look inside the time after an unlock does not push the owed check past its end`() {
        val slowRetry = settings.copy(retryMs = 15_000)
        val owing = state(owedLock = "unrecognized face")
        for (outcome in listOf(CheckOutcome.Skipped("camera busy or unavailable"), CheckOutcome.Interrupted)) {
            val step = after(owing, outcome, s = slowRetry, now = 6_500, graceLeft = 3_500)
            assertEquals("$outcome", "unrecognized face", step.state.owedLock)
            assertEquals("$outcome", 10_000L, step.state.dueAtMs)
        }
    }

    @Test
    fun `with a lock owed, a check that could not look is tried again after the shorter of the two waits`() {
        // The sliders allow a re-check time that is longer than the interval.
        val quick = settings.copy(intervalMs = 10_000, retryMs = 15_000)
        val step = after(state(owedLock = "unrecognized face"), CheckOutcome.Skipped("camera busy or unavailable"), s = quick, now = 40_000)
        assertEquals(50_000L, step.state.dueAtMs)
    }

    @Test
    fun `an owed lock stays owed through further checks inside that time`() {
        var state = state(owedLock = "sudden darkness")
        val step = after(state, nobody, now = 4_000, graceLeft = 6_000)
        assertNull(step.lock)
        assertEquals("sudden darkness", step.state.owedLock)
        assertEquals(10_000L, step.state.dueAtMs)
        assertTrue(step.log.endsWith(GuardPolicy.PUT_OFF))
        state = step.state
        assertEquals("sudden darkness", after(state, nobody, now = 10_000).lock)
    }

    @Test
    fun `a sudden-darkness lock that was put off still happens when the light is back but the owner is not seen`() {
        val step = after(state(prevLight = 150f), nobody, light = 8f, now = 3_000, graceLeft = 7_000)
        assertNull(step.lock)
        assertEquals("sudden darkness", step.state.owedLock)
        assertEquals("Sudden darkness (light %.0f → %.0f), face not confirmed".format(150f, 8f) + GuardPolicy.PUT_OFF, step.log)
        assertEquals("sudden darkness", after(step.state, nobody, light = 140f, now = 10_000).lock)
    }

    @Test
    fun `the camera is not left off in the dark while a lock is owed`() {
        assertTrue(skipInDark(lux = 0f, prevLight = 8f))
        assertFalse(skipInDark(lux = 0f, prevLight = 8f, owedLock = "sudden darkness"))
    }

    /** States, results and light levels that between them reach every rule. */
    private fun everyCase(): List<Triple<State, CheckOutcome, Float?>> {
        val states = listOf(0, 1, 2).flatMap { misses ->
            listOf(0, 2, 3).flatMap { noFaces ->
                listOf(null, 20f, 150f).flatMap { prevLight ->
                    listOf(null, "unrecognized face").map { owed -> state(misses, noFaces, prevLight, owedLock = owed) }
                }
            }
        }
        val outcomes = listOf(
            match, stranger, nobody, CheckOutcome.NoFace(GuardPolicy.TOO_DARK),
            CheckOutcome.Skipped("timeout"), CheckOutcome.Interrupted,
        )
        val lights = listOf(null, 8f, 30f, 120f)
        return states.flatMap { state -> outcomes.flatMap { outcome -> lights.map { light -> Triple(state, outcome, light) } } }
    }

    @Test
    fun `the time after an unlock changes nothing when no lock is due or owed`() {
        var seen = 0
        for ((state, outcome, light) in everyCase()) {
            val usual = after(state, outcome, light, now = 2_000, graceLeft = 0)
            if (usual.lock != null || state.owedLock != null) continue
            assertEquals("$state $outcome $light", usual, after(state, outcome, light, now = 2_000, graceLeft = 8_000))
            seen++
        }
        assertTrue(seen > 100)
    }

    @Test
    fun `no check locks inside the time after an unlock, and none loses its lock`() {
        var seen = 0
        for ((state, outcome, light) in everyCase()) {
            val usual = after(state, outcome, light, now = 2_000, graceLeft = 0)
            val inside = after(state, outcome, light, now = 2_000, graceLeft = 8_000)
            val where = "$state $outcome $light"
            assertNull(where, inside.lock)
            assertEquals(where, usual.counter, inside.counter)
            if (usual.lock == null) continue
            // The same lock is owed. The next check comes when the time ends, or when the usual
            // rules would run it if that is sooner. After that time it locks unless it sees the owner.
            assertEquals(where, usual.lock, inside.state.owedLock)
            assertEquals(where, minOf(10_000L, usual.state.dueAtMs), inside.state.dueAtMs)
            assertTrue(where, inside.log.endsWith(GuardPolicy.PUT_OFF))
            // (It may lock for a reason of its own instead, if one comes due at that very check.)
            assertNotNull(where, after(inside.state, nobody, now = 10_000).lock)
            assertNotNull(where, after(inside.state, stranger, now = 10_000).lock)
            assertEquals(where, usual.lock, after(inside.state, nobody, light = 30f, now = 10_000).lock)
            assertNull(where, after(inside.state, match, now = 10_000).lock)
            seen++
        }
        assertTrue(seen > 40)
    }

    @Test
    fun `with a lock owed or put off, the next check is never later than the usual rules would run it`() {
        for ((state, outcome, light) in everyCase()) {
            for (graceLeft in listOf(0L, 400L, 4_000L, 9_000L)) {
                val usual = after(state, outcome, light, now = 6_000, graceLeft = 0)
                val step = after(state, outcome, light, now = 6_000, graceLeft = graceLeft)
                val where = "$state $outcome $light $graceLeft"
                assertTrue(where, step.state.dueAtMs <= after(state.copy(owedLock = null), outcome, light, now = 6_000).state.dueAtMs)
                assertTrue(where, step.state.dueAtMs <= usual.state.dueAtMs)
                if (step.state.owedLock != null && graceLeft > 0) {
                    assertTrue("$where: by the end of that time, or a second from now", step.state.dueAtMs <= 6_000 + maxOf(graceLeft, 1_000))
                }
            }
        }
    }

    @Test
    fun `whatever happens, an owed lock is only ever cleared by a lock or by seeing the owner`() {
        for ((state, outcome, light) in everyCase()) {
            if (state.owedLock == null) continue
            for (graceLeft in listOf(0L, 4_000L)) {
                val step = after(state, outcome, light, now = 6_000, graceLeft = graceLeft)
                val cleared = step.state.owedLock == null
                assertEquals("$state $outcome $light $graceLeft", cleared, step.lock != null || outcome is CheckOutcome.Match)
            }
        }
    }

    // A check that ended without a picture

    @Test
    fun `a check that ended without a picture does not pay a lock that was put off`() {
        // An error while the frame was read comes out as "no face" with no light level.
        val failed = CheckOutcome.NoFace("error: IllegalStateException: Image is already closed")
        val owing = state(owedLock = "unrecognized face")
        val step = after(owing, failed, light = null, now = 10_000)
        assertNull(step.lock)
        assertEquals("unrecognized face", step.state.owedLock)
        assertEquals("tried again after the retry time", 10_000 + retry, step.state.dueAtMs)
        assertEquals("unrecognized face", after(step.state, nobody, light = 30f, now = 15_000).lock)
    }

    // The session: what the loop remembers besides the state of the checks

    private val began = GuardPolicy.begin(nowMs = 0, intervalMs = interval)
    private val appCamera = GuardPolicy.Pause("the app is using the camera", appCamera = true)
    private val wifi = GuardPolicy.Pause("on trusted Wi-Fi")

    private fun verdict(back: UnlockTracker.Return, evidence: String = UnlockTracker.SEEN_LOCKED, awayMs: Long = 4_000) =
        UnlockTracker.Verdict(back, evidence, awayMs)

    private fun back(session: GuardPolicy.Session, back: UnlockTracker.Return, now: Long) =
        GuardPolicy.backInUse(session, verdict(back), "android.intent.action.USER_PRESENT", now, interval)

    @Test
    fun `a new session has a fresh start, no unlock on record and no pause`() {
        assertEquals(GuardPolicy.Session(GuardPolicy.start(0, interval)), began)
        assertEquals(0L, GuardPolicy.graceLeftMs(began, nowMs = 1_000))
    }

    @Test
    fun `an unlock gives the session a fresh start and ten seconds without locks, and says what it rests on`() {
        val turn = back(began.copy(state = used), UnlockTracker.Return.Unlocked, now = 50_000)
        assertEquals(GuardPolicy.start(50_000, interval), turn.session.state)
        assertEquals(50_000L, turn.session.unlockedAtMs)
        assertEquals(listOf("Unlocked: seen locked, away 4 s (noticed by android.intent.action.USER_PRESENT)"), turn.log)
        assertEquals(GuardPolicy.UNLOCK_GRACE_MS, GuardPolicy.graceLeftMs(turn.session, nowMs = 50_000))
        assertEquals(1L, GuardPolicy.graceLeftMs(turn.session, nowMs = 59_999))
        assertEquals(0L, GuardPolicy.graceLeftMs(turn.session, nowMs = 60_000))
    }

    @Test
    fun `a return with no unlock leaves the time of the last unlock alone, and says so`() {
        for (kind in listOf(UnlockTracker.Return.ShortBreak, UnlockTracker.Return.LongBreak)) {
            val session = began.copy(state = used, unlockedAtMs = 1_000)
            val turn = GuardPolicy.backInUse(session, verdict(kind, UnlockTracker.NOT_SEEN_LOCKED, awayMs = 61_500), "poll", 70_000, interval)
            assertEquals("$kind", GuardPolicy.backInUse(used, kind, 70_000, interval), turn.session.state)
            assertEquals("$kind", 1_000L, turn.session.unlockedAtMs)
            assertEquals("$kind", listOf("Back in use, no unlock seen: it was not seen locked, away 61 s (noticed by poll)"), turn.log)
            assertEquals("$kind", 0L, GuardPolicy.graceLeftMs(turn.session, nowMs = 70_000))
        }
    }

    @Test
    fun `an unlock drops a lock that was put off, and the log says so`() {
        val owing = began.copy(state = used.copy(owedLock = "sudden darkness"))
        val turn = back(owing, UnlockTracker.Return.Unlocked, now = 50_000)
        assertNull(turn.session.state.owedLock)
        assertEquals("The lock that was put off (sudden darkness) is dropped: the phone was unlocked", turn.log.last())
        assertEquals(2, turn.log.size)
    }

    @Test
    fun `a check of the session is judged by the time since its own unlock`() {
        val oneMissLocks = settings.copy(missesToLock = 1)
        val unlocked = back(began, UnlockTracker.Return.Unlocked, now = 50_000).session
        val inside = GuardPolicy.afterCheck(unlocked, stranger, 120f, oneMissLocks, nowMs = 56_000)
        assertNull(inside.lock)
        assertEquals("unrecognized face", inside.state.owedLock)
        assertEquals("when the ten seconds end, which is before the re-check", 60_000L, inside.state.dueAtMs)

        val outside = GuardPolicy.afterCheck(unlocked, stranger, 120f, oneMissLocks, nowMs = 60_000)
        assertEquals("unrecognized face", outside.lock)
        assertEquals("with no unlock on record a lock is never put off", "unrecognized face", GuardPolicy.afterCheck(began, stranger, 120f, oneMissLocks, nowMs = 3_000).lock)
    }

    @Test
    fun `a pause that begins is logged once, and every pass of it is a fresh start`() {
        val first = GuardPolicy.pauseIs(began.copy(state = used), wifi, nowMs = 5_000, intervalMs = interval)
        assertEquals(listOf("Paused: on trusted Wi-Fi"), first.log)
        assertEquals(wifi, first.session.pause)
        assertEquals(GuardPolicy.start(5_000, interval), first.session.state)

        val second = GuardPolicy.pauseIs(first.session, wifi, nowMs = 35_000, intervalMs = interval)
        assertEquals(emptyList<String>(), second.log)
        assertEquals(GuardPolicy.start(35_000, interval), second.session.state)
    }

    @Test
    fun `a pause drops a lock that was put off, and the log says so`() {
        val owing = began.copy(state = used.copy(owedLock = "unrecognized face"))
        val turn = GuardPolicy.pauseIs(owing, wifi, nowMs = 5_000, intervalMs = interval)
        assertEquals(listOf("Paused: on trusted Wi-Fi", "The lock that was put off (unrecognized face) is dropped: checks are paused"), turn.log)
        assertNull(turn.session.state.owedLock)
    }

    @Test
    fun `with no pause and none before, nothing changes`() {
        val session = began.copy(state = used, unlockedAtMs = 1_000)
        assertEquals(GuardPolicy.Turn(session), GuardPolicy.pauseIs(session, null, nowMs = 5_000, intervalMs = interval))
    }

    @Test
    fun `checks resume three seconds after trusted Wi-Fi or trusted earphones`() {
        val paused = GuardPolicy.pauseIs(began, wifi, nowMs = 5_000, intervalMs = interval).session
        val turn = GuardPolicy.pauseIs(paused, null, nowMs = 90_000, intervalMs = interval)
        assertEquals(listOf("Resumed checks"), turn.log)
        assertNull(turn.session.pause)
        assertEquals(GuardPolicy.afterPause(90_000, interval, hurry = true), turn.session.state)
        assertEquals(93_000L, turn.session.state.dueAtMs)
    }

    @Test
    fun `after one of the app's camera screens the session waits a full interval`() {
        val paused = GuardPolicy.pauseIs(began, appCamera, nowMs = 5_000, intervalMs = interval).session
        val turn = GuardPolicy.pauseIs(paused, null, nowMs = 90_000, intervalMs = interval)
        assertEquals(120_000L, turn.session.state.dueAtMs)
    }

    @Test
    fun `after a camera screen that the screen going off closed, the check comes in three seconds`() {
        // Whoever turned the screen on again, with no unlock, did not get past the app's lock.
        val paused = GuardPolicy.pauseIs(began, appCamera, nowMs = 5_000, intervalMs = interval).session
        val returned = back(paused, UnlockTracker.Return.ShortBreak, now = 80_000).session
        assertTrue(returned.awayWhilePaused)
        val turn = GuardPolicy.pauseIs(returned, null, nowMs = 80_000, intervalMs = interval)
        assertEquals(83_000L, turn.session.state.dueAtMs)
        assertFalse("used up", turn.session.awayWhilePaused)
    }

    @Test
    fun `an unlock during a camera-screen pause takes the hurry away again`() {
        val paused = GuardPolicy.pauseIs(began, appCamera, nowMs = 5_000, intervalMs = interval).session
        val returned = back(paused, UnlockTracker.Return.LongBreak, now = 80_000).session
        val unlocked = back(returned, UnlockTracker.Return.Unlocked, now = 200_000).session
        assertFalse(unlocked.awayWhilePaused)
        assertEquals("the pause itself goes on", appCamera, unlocked.pause)
        assertEquals(230_000L, GuardPolicy.pauseIs(unlocked, null, nowMs = 200_000, intervalMs = interval).session.state.dueAtMs)
    }

    @Test
    fun `a return with no unlock while checks run is not remembered for a later pause`() {
        val returned = back(began, UnlockTracker.Return.ShortBreak, now = 80_000).session
        assertFalse(returned.awayWhilePaused)
    }

    @Test
    fun `a change from one pause to another is logged and is not a resume`() {
        val paused = GuardPolicy.pauseIs(began, appCamera, nowMs = 5_000, intervalMs = interval).session
        val turn = GuardPolicy.pauseIs(paused, wifi, nowMs = 9_000, intervalMs = interval)
        assertEquals(listOf("Paused: on trusted Wi-Fi"), turn.log)
        assertEquals(GuardPolicy.start(9_000, interval), turn.session.state)
    }

    @Test
    fun `a return with no unlock during one pause brings no hurry after the next`() {
        val onWifi = GuardPolicy.pauseIs(began, wifi, nowMs = 5_000, intervalMs = interval).session
        val returned = back(onWifi, UnlockTracker.Return.ShortBreak, now = 80_000).session
        assertTrue(returned.awayWhilePaused)
        // Then one of the app's camera screens, which nobody reaches without getting past the app's lock.
        val onCamera = GuardPolicy.pauseIs(returned, appCamera, nowMs = 90_000, intervalMs = interval).session
        assertFalse(onCamera.awayWhilePaused)
        assertEquals(130_000L, GuardPolicy.pauseIs(onCamera, null, nowMs = 100_000, intervalMs = interval).session.state.dueAtMs)
    }

    // Earphones that disconnected

    private val unlockedAt50 = began.copy(unlockedAtMs = 50_000)
    private val buds = mapOf("AA:01" to "Buds")
    private val pods = mapOf("BB:02" to "Pods")

    /** Earphones lost: reported at [at], two seconds after they went. */
    private fun lost(session: GuardPolicy.Session, pairs: Map<String, String>, at: Long) =
        GuardPolicy.earphonesLost(session, pairs, lostAtMs = at - 2_000, nowMs = at)

    private fun waitOver(
        session: GuardPolicy.Session,
        unlockedAtMs: Long = 50_000,
        now: Long = unlockedAtMs + 10_000,
        settingOn: Boolean = true,
        onTrustedWifi: Boolean = false,
        lockedAlready: Boolean = false,
        connected: Set<String> = emptySet(),
    ) = GuardPolicy.earphoneWaitOver(session, unlockedAtMs, now, settingOn, onTrustedWifi, lockedAlready, connected)

    @Test
    fun `earphones lost outside the time after an unlock lock at once`() {
        for (session in listOf(began, unlockedAt50)) {
            val step = lost(session, buds, at = 60_000)
            assertEquals(GuardPolicy.EarphoneStep(session, lock = "Buds disconnected"), step)
        }
    }

    @Test
    fun `earphones lost in the time after an unlock wait for it to end`() {
        val step = lost(unlockedAt50, buds, at = 53_500)
        assertNull(step.lock)
        assertEquals(GuardPolicy.EarphoneTimer(inMs = 6_500, unlockedAtMs = 50_000), step.timer)
        assertEquals("Will lock (Buds disconnected) in 7 s: the phone was unlocked just now", step.log)
        assertEquals(GuardPolicy.EarphoneWait(unlockedAtMs = 50_000, lost = buds), step.session.earphoneWait)
    }

    @Test
    fun `earphones that went before the phone was unlocked do not lock it`() {
        // They dropped while the phone was locked, and the report came just after the unlock.
        val step = GuardPolicy.earphonesLost(unlockedAt50, buds, lostAtMs = 49_500, nowMs = 51_500)
        assertEquals(
            GuardPolicy.EarphoneStep(unlockedAt50, log = "Did not lock (Buds disconnected): that was before the phone was unlocked"),
            step,
        )
        // The report can come much later, if the phone slept in between.
        assertNull(GuardPolicy.earphonesLost(unlockedAt50, buds, lostAtMs = 49_500, nowMs = 3_600_000).lock)
        // Nothing else changes: a lock that a check had put off stays owed, and a lock that waits goes on waiting.
        val owing = unlockedAt50.copy(state = state(misses = 2, owedLock = "unrecognized face"))
        assertEquals(owing, GuardPolicy.earphonesLost(owing, buds, lostAtMs = 49_500, nowMs = 51_500).session)
        val waiting = lost(owing, pods, at = 53_000).session
        assertEquals(waiting, GuardPolicy.earphonesLost(waiting, buds, lostAtMs = 49_500, nowMs = 54_000).session)
        // At the moment of the unlock or after it, they count.
        assertNotNull(GuardPolicy.earphonesLost(unlockedAt50, buds, lostAtMs = 50_000, nowMs = 52_000).timer)
        assertEquals("Buds disconnected", GuardPolicy.earphonesLost(unlockedAt50, buds, lostAtMs = 50_000, nowMs = 60_000).lock)
    }

    @Test
    fun `a timer that runs out early does not lock inside the time after the unlock`() {
        // A check has put a lock off as well. An early timer leaves that owed.
        val owing = unlockedAt50.copy(state = state(misses = 2, owedLock = "unrecognized face"))
        val waiting = lost(owing, buds, at = 53_000).session
        val early = waitOver(waiting, now = 59_990)
        assertEquals(GuardPolicy.EarphoneStep(waiting, timer = GuardPolicy.EarphoneTimer(inMs = 10, unlockedAtMs = 50_000)), early)
        // Also when only a millisecond is left.
        val lastMoment = waitOver(early.session, now = 59_999)
        assertEquals(GuardPolicy.EarphoneStep(waiting, timer = GuardPolicy.EarphoneTimer(inMs = 1, unlockedAtMs = 50_000)), lastMoment)
        assertEquals("Buds disconnected", waitOver(lastMoment.session, now = 60_000).lock)
    }

    @Test
    fun `a pause leaves a waiting earphone lock in place`() {
        val waiting = lost(unlockedAt50, buds, at = 53_000).session
        for (pause in listOf(appCamera, wifi)) {
            val paused = GuardPolicy.pauseIs(waiting, pause, nowMs = 55_000, intervalMs = interval).session
            assertEquals("$pause", waiting.earphoneWait, paused.earphoneWait)
            val again = GuardPolicy.pauseIs(paused, pause, nowMs = 56_000, intervalMs = interval).session
            assertEquals("$pause", waiting.earphoneWait, again.earphoneWait)
            val resumed = GuardPolicy.pauseIs(again, null, nowMs = 57_000, intervalMs = interval).session
            assertEquals("$pause", waiting.earphoneWait, resumed.earphoneWait)
            assertEquals("$pause", "Buds disconnected", waitOver(resumed).lock)
        }
    }

    @Test
    fun `two pairs lost at the same moment are one lock that names both`() {
        assertEquals("Buds and Pods disconnected", lost(began, buds + pods, at = 60_000).lock)
        val step = lost(unlockedAt50, buds + pods, at = 53_000)
        assertEquals("Will lock (Buds and Pods disconnected) in 7 s: the phone was unlocked just now", step.log)
        assertEquals("the first is back, the second is not", "Pods disconnected", waitOver(step.session, connected = setOf("AA:01")).lock)
    }

    @Test
    fun `the earphone lock that waited happens when nothing has changed`() {
        val waiting = lost(unlockedAt50, buds, at = 53_500).session
        val step = waitOver(waiting, connected = setOf("BB:02"))
        assertEquals(GuardPolicy.EarphoneStep(unlockedAt50, lock = "Buds disconnected"), step)
    }

    @Test
    fun `the earphone lock that waited is called off for each reason, and says which`() {
        val waiting = lost(unlockedAt50, buds, at = 53_500).session
        fun said(step: GuardPolicy.EarphoneStep): String? {
            assertNull(step.lock)
            assertNull(step.timer)
            assertNull("the wait is over either way", step.session.earphoneWait)
            return step.log
        }
        assertEquals("Did not lock (Buds disconnected): the setting was switched off", said(waitOver(waiting, settingOn = false)))
        assertEquals("Did not lock (Buds disconnected): on trusted Wi-Fi", said(waitOver(waiting, onTrustedWifi = true)))
        assertEquals("Did not lock (Buds disconnected): the phone is locked already", said(waitOver(waiting, lockedAlready = true)))
        assertEquals("Did not lock (Buds disconnected): they are connected again", said(waitOver(waiting, connected = setOf("AA:01"))))
    }

    @Test
    fun `an unlock ends an earphone wait, and the log says so`() {
        val waiting = lost(unlockedAt50, buds, at = 53_000).session
        val turn = back(waiting, UnlockTracker.Return.Unlocked, now = 56_000)
        assertNull(turn.session.earphoneWait)
        assertEquals("Did not lock (Buds disconnected): the phone was unlocked again since", turn.log.last())
        // Its timer runs out inside the new unlock's ten seconds, and finds nothing to do.
        assertEquals(GuardPolicy.EarphoneStep(turn.session), waitOver(turn.session))
    }

    @Test
    fun `a return with no unlock leaves an earphone wait alone`() {
        val waiting = lost(unlockedAt50, buds, at = 53_000).session
        val turn = back(waiting, UnlockTracker.Return.ShortBreak, now = 56_000)
        assertEquals(waiting.earphoneWait, turn.session.earphoneWait)
        assertEquals(1, turn.log.size)
        assertEquals("Buds disconnected", waitOver(turn.session).lock)
    }

    @Test
    fun `earphones lost after a new unlock get a wait and a timer of their own`() {
        val first = lost(unlockedAt50, buds, at = 53_000).session
        val unlockedAgain = back(first, UnlockTracker.Return.Unlocked, now = 56_000).session
        val second = lost(unlockedAgain, buds, at = 58_500)
        assertEquals(GuardPolicy.EarphoneTimer(inMs = 7_500, unlockedAtMs = 56_000), second.timer)
        // The first timer runs out at 60 s, inside the new ten seconds. It must not settle the new wait.
        assertEquals(GuardPolicy.EarphoneStep(second.session), waitOver(second.session, unlockedAtMs = 50_000))
        assertEquals("Buds disconnected", waitOver(second.session, unlockedAtMs = 56_000).lock)
    }

    @Test
    fun `earphones lost when locks may happen lock at once, also while an older lock still waits`() {
        // The timer of the first wait stood still while the phone slept.
        val waiting = lost(unlockedAt50, buds, at = 53_000).session
        val step = lost(waiting, pods, at = 1_000_000)
        assertEquals("Pods disconnected", step.lock)
        assertNull(step.timer)
        assertNull("this lock settles the one that waited", step.session.earphoneWait)
        assertEquals("so its timer finds nothing to do", GuardPolicy.EarphoneStep(step.session), waitOver(step.session))
    }

    @Test
    fun `only one lock waits, and it remembers every pair that was lost`() {
        val one = lost(unlockedAt50, buds, at = 53_000).session
        val second = lost(one, pods, at = 56_000)
        assertNull(second.lock)
        assertNull("no second timer", second.timer)
        assertEquals("Earphones lost (Pods disconnected): a lock for earphones is waiting already", second.log)

        // The first pair is back when the time is over. The second is still gone, so it locks.
        assertEquals("Pods disconnected", waitOver(second.session, connected = setOf("AA:01")).lock)
        assertEquals("Buds and Pods disconnected", waitOver(second.session).lock)
        assertEquals(
            "Did not lock (Buds and Pods disconnected): they are connected again",
            waitOver(second.session, connected = setOf("AA:01", "BB:02")).log,
        )
    }

    @Test
    fun `a lock for earphones settles a lock that a check had put off`() {
        val owing = unlockedAt50.copy(state = unlockedAt50.state.copy(owedLock = "unrecognized face"))
        assertNull("locked at once", lost(owing, buds, at = 60_000).session.state.owedLock)
        val waiting = lost(owing, buds, at = 53_000).session
        assertEquals("still owed while the earphone lock waits", "unrecognized face", waiting.state.owedLock)
        assertNull("locked when the wait is over", waitOver(waiting).session.state.owedLock)
        val calledOff = waitOver(waiting, connected = setOf("AA:01"))
        assertEquals("but still owed when the earphone lock is called off", "unrecognized face", calledOff.session.state.owedLock)
    }

    @Test
    fun `earphones that report no address never count as connected again`() {
        val waiting = lost(unlockedAt50, mapOf("" to "Buds"), at = 53_000).session
        assertEquals("Buds disconnected", waitOver(waiting, connected = setOf("")).lock)
    }

    @Test
    fun `asked with nothing waiting, the earphone wait does nothing`() {
        assertEquals(GuardPolicy.EarphoneStep(unlockedAt50), waitOver(unlockedAt50))
    }
}
