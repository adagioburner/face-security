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
    private val fresh = State(delayMs = interval)

    private fun after(state: State, outcome: CheckOutcome, light: Float? = 120f, s: GuardPolicy.Settings = settings) =
        GuardPolicy.afterCheck(state, outcome, light, s)

    private val match = CheckOutcome.Match(0.71f)
    private val stranger = CheckOutcome.Mismatch(0.12f)
    private val nobody = CheckOutcome.NoFace("no face")

    // Recognised

    @Test
    fun `a match clears both counts and is counted with its score`() {
        val step = after(State(misses = 1, noFaces = 2, prevLight = 100f, delayMs = interval), match)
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
        assertEquals(interval, after(fresh.copy(delayMs = retry), match).state.delayMs)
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
        val step = after(State(noFaces = 2, prevLight = 35f, delayMs = interval), nobody, light = 30f)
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
        val before = State(misses = 1, noFaces = 2, prevLight = 90f, delayMs = retry)
        val step = after(before, CheckOutcome.Skipped("camera busy or unavailable"), light = 10f)
        assertEquals(before.copy(delayMs = interval), step.state)
        assertEquals(Counter.Skipped, step.counter)
        assertNull(step.lock)
        assertEquals("Skipped (camera busy or unavailable)", step.log)
    }

    @Test
    fun `an interrupted check changes nothing, counts nothing and waits a full interval`() {
        val before = State(misses = 1, noFaces = 2, prevLight = 90f, delayMs = retry)
        val step = after(before, CheckOutcome.Interrupted, light = 10f)
        assertEquals(before.copy(delayMs = interval), step.state)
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
            val step = after(State(misses = 1, noFaces = 1, prevLight = 150f, delayMs = interval), outcome, light = 8f)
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
        assertTrue(GuardPolicy.skipCameraInDark(enabled = true, lux = 2.9f, prevLight = 20f))
        assertFalse(GuardPolicy.skipCameraInDark(enabled = true, lux = 3f, prevLight = 20f))
        assertFalse(GuardPolicy.skipCameraInDark(enabled = false, lux = 0f, prevLight = 20f))
        assertFalse("no light sensor", GuardPolicy.skipCameraInDark(enabled = true, lux = null, prevLight = 20f))
    }

    @Test
    fun `the camera is not left off when the check before was in normal light`() {
        assertFalse(GuardPolicy.skipCameraInDark(enabled = true, lux = 0f, prevLight = 50f))
        assertTrue(GuardPolicy.skipCameraInDark(enabled = true, lux = 0f, prevLight = 49f))
    }

    @Test
    fun `the camera may be left off when there was no check before`() {
        assertTrue(GuardPolicy.skipCameraInDark(enabled = true, lux = 0f, prevLight = null))
    }
}
