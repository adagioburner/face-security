package io.github.adagioburner.facesecurity

import io.github.adagioburner.facesecurity.GuardPolicy.Counter
import io.github.adagioburner.facesecurity.GuardPolicy.State
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
    private fun state(misses: Int = 0, noFaces: Int = 0, prevLight: Float? = null, delayMs: Long = interval) =
        State(misses, noFaces, prevLight, delayMs, dueAtMs = delayMs)

    private fun State.waiting(delayMs: Long, from: Long = 0) = copy(delayMs = delayMs, dueAtMs = from + delayMs)

    private fun after(state: State, outcome: CheckOutcome, light: Float? = 120f, s: GuardPolicy.Settings = settings, now: Long = 0) =
        GuardPolicy.afterCheck(state, outcome, light, s, now)

    private fun skipInDark(lux: Float?, prevLight: Float?, enabled: Boolean = true) =
        GuardPolicy.skipCameraInDark(enabled, lux, prevLight)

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
    fun `the camera may be left off when there was no check before`() {
        assertTrue(skipInDark(lux = 0f, prevLight = null))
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
        assertEquals(GuardPolicy.start(9_000, interval), GuardPolicy.backInUse(used, UnlockTracker.Return.Unlocked, nowMs = 9_000, intervalMs = interval))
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
        assertFalse(GuardPolicy.skipCameraInDark(enabled = true, lux = 0f, prevLight = state.prevLight))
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
}
