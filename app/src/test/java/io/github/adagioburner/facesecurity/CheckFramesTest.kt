package io.github.adagioburner.facesecurity

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CheckFramesTest {

    private val frames = CheckFrames(threshold = 0.45f, dimThreshold = 0.30f)

    private fun CheckFrames.outcome() = result().outcome
    private val CheckFrames.lightOfCheck get() = result().light

    /** A frame at [t] with a face in it. Returns whether the check has seen enough. */
    private fun face(t: Long, score: Float, light: Float = 120f, of: CheckFrames = frames): Boolean {
        assertTrue("the frame at $t is looked at", of.begin(t))
        of.measured(light)
        return of.saw(t, CheckFrames.Seen.Face(score))
    }

    /** A frame at [t] with no face that can be judged. Returns whether the check has seen enough. */
    private fun noFace(t: Long, reason: String = "no face", light: Float = 120f): Boolean {
        assertTrue("the frame at $t is looked at", frames.begin(t))
        frames.measured(light)
        return frames.saw(t, CheckFrames.Seen.NoFace(reason))
    }

    /** A frame at [t] that went wrong after its light was measured. Returns whether the check has seen enough. */
    private fun failed(t: Long, reason: String = "IllegalStateException: boom", light: Float = 120f): Boolean {
        assertTrue("the frame at $t is looked at", frames.begin(t))
        frames.measured(light)
        return frames.saw(t, CheckFrames.Seen.Failed(reason))
    }

    /** A frame at [t] that made the camera change its exposure, as a dim one does. */
    private fun exposureRaised(t: Long, light: Float = 20f) {
        assertTrue("the frame at $t is looked at", frames.begin(t))
        frames.measured(light)
        frames.exposureChanged(t)
    }

    // Which frames are looked at

    @Test
    fun `with no frame at all, the camera was busy or unavailable`() {
        assertEquals(CheckOutcome.Skipped("camera busy or unavailable"), frames.outcome())
        assertNull(frames.lightOfCheck)
        assertEquals(Looked.NO_FRAME, frames.result())
    }

    @Test
    fun `frames during the warm-up are not looked at and not counted`() {
        assertFalse(frames.begin(0))
        assertFalse(frames.begin(299))
        assertEquals(CheckOutcome.Skipped("camera busy or unavailable"), frames.outcome())
        assertTrue(frames.begin(300))
    }

    @Test
    fun `once the check has seen enough, no more frames are looked at`() {
        assertTrue(face(400, score = 0.60f))
        assertFalse(frames.begin(500))
        assertEquals(CheckOutcome.Match(0.60f), frames.outcome())
    }

    @Test
    fun `that holds also when three faces or the time ended the check`() {
        assertFalse(face(400, score = 0.20f))
        assertFalse(face(500, score = 0.20f))
        assertTrue(face(600, score = 0.20f))
        assertFalse(frames.begin(700))

        val byTime = CheckFrames(threshold = 0.45f, dimThreshold = 0.30f)
        assertTrue(byTime.begin(1_801))
        assertTrue(byTime.saw(1_801, CheckFrames.Seen.NoFace("no face")))
        assertFalse(byTime.begin(1_900))
    }

    @Test
    fun `a check that has seen enough stays that way, whatever is reported after`() {
        assertTrue(face(400, score = 0.60f))
        assertTrue(frames.saw(500, CheckFrames.Seen.NoFace("no face")))
        assertTrue(frames.saw(600, CheckFrames.Seen.Face(0.10f)))
        assertFalse(frames.begin(700))
        assertEquals(CheckOutcome.Match(0.60f), frames.outcome())
    }

    // A face

    @Test
    fun `a face that matches ends the check at once`() {
        assertTrue(face(400, score = 0.60f))
        assertEquals(CheckOutcome.Match(0.60f), frames.outcome())
    }

    @Test
    fun `a score exactly at the strictness matches`() {
        assertTrue(face(400, score = 0.45f))
        assertEquals(CheckOutcome.Match(0.45f), frames.outcome())
    }

    @Test
    fun `a face that does not match is looked at in two more frames, and the best score counts`() {
        assertFalse(face(400, score = 0.20f))
        assertFalse(face(500, score = 0.35f))
        assertTrue(face(600, score = 0.10f))
        assertEquals(CheckOutcome.Mismatch(0.35f), frames.outcome())
    }

    @Test
    fun `a match in a later frame ends the check, whatever came before`() {
        assertFalse(face(400, score = 0.20f))
        assertTrue(face(500, score = 0.50f))
        assertEquals(CheckOutcome.Match(0.50f), frames.outcome())
    }

    @Test
    fun `a match is decided by the score of the frame, not by the best score so far`() {
        assertFalse(face(400, score = 0.35f, light = 120f))
        // 0.35 would pass in this dim light, but this frame scored 0.10.
        assertFalse(face(500, score = 0.10f, light = 20f))
    }

    @Test
    fun `frames with no face do not use up the three frames a face gets`() {
        assertFalse(face(400, score = 0.20f))
        assertFalse(noFace(500))
        assertFalse(noFace(600))
        assertFalse(face(700, score = 0.25f))
        assertTrue(face(800, score = 0.15f))
        assertEquals(CheckOutcome.Mismatch(0.25f), frames.outcome())
    }

    // The time for looking

    @Test
    fun `a frame that begins exactly at the end of the look is still in time`() {
        assertFalse(face(400, score = 0.20f))
        // The look lasts until 1.8 s.
        assertFalse(face(1_800, score = 0.30f))
        assertEquals(CheckOutcome.Mismatch(0.30f), frames.outcome())
    }

    @Test
    fun `a face in a frame after the time is up ends the check`() {
        assertFalse(face(400, score = 0.20f))
        assertTrue(face(1_801, score = 0.30f))
        assertEquals(CheckOutcome.Mismatch(0.30f), frames.outcome())
    }

    @Test
    fun `with no face the check looks until the time is up, and gives the last reason`() {
        assertFalse(noFace(400, "no face"))
        assertFalse(noFace(1_000, "face turned away"))
        assertFalse(noFace(1_800, "no face"))
        assertTrue(noFace(1_801, "face too small"))
        assertEquals(CheckOutcome.NoFace("face too small"), frames.outcome())
    }

    @Test
    fun `a face seen earlier counts when the last frame shows none`() {
        assertFalse(face(400, score = 0.20f))
        assertTrue(noFace(1_801))
        assertEquals(CheckOutcome.Mismatch(0.20f), frames.outcome())
    }

    // A check that is asked before it has seen enough, because it ran out of time

    @Test
    fun `asked early, the check gives the best face it has`() {
        assertFalse(face(400, score = 0.20f))
        assertFalse(noFace(500, "face turned away"))
        assertEquals(CheckOutcome.Mismatch(0.20f), frames.outcome())
    }

    @Test
    fun `asked early with no face seen, the check gives the last reason`() {
        assertFalse(noFace(400, "no face"))
        assertFalse(noFace(500, "face turned away"))
        assertEquals(CheckOutcome.NoFace("face turned away"), frames.outcome())
    }

    @Test
    fun `asked early, a face is still held to the light of its own frame`() {
        assertFalse(face(400, score = 0.35f, light = 120f))
        assertFalse(noFace(500, light = 20f))
        assertEquals(Looked(CheckOutcome.Mismatch(0.35f), light = 20f), frames.result())
    }

    @Test
    fun `the guard waits five seconds for a check to see enough`() {
        assertEquals(5_000L, CheckFrames.GIVE_UP_MS)
    }

    // Dim light

    @Test
    fun `a check that got frames and judged none of them has failed, and has no reading to go by`() {
        // Its only frame made the camera raise its exposure, and no other came. The 20 it measured
        // is the light of a frame the camera was still adjusting to.
        exposureRaised(400, light = 20f)
        assertEquals(Looked(CheckOutcome.Failed("no picture was judged in time"), light = null), frames.result())
        // However many such frames there were.
        exposureRaised(1_200, light = 130f)
        exposureRaised(2_000, light = 20f)
        assertEquals(Looked.NOT_JUDGED, frames.result())
    }

    @Test
    fun `a check that gave up while its only frame was still being read has failed, with no reading`() {
        assertTrue(frames.begin(400))
        assertEquals(Looked.NOT_JUDGED, frames.result())
        frames.measured(120f)
        assertEquals(Looked.NOT_JUDGED, frames.result())
    }

    @Test
    fun `after a change of exposure the camera gets 700 ms to settle`() {
        exposureRaised(400)
        assertFalse(frames.begin(1_099))
        assertTrue(frames.begin(1_100))
    }

    @Test
    fun `after a change of exposure the check looks for at least a second once the camera has settled`() {
        exposureRaised(1_500)
        // Settled at 2.2 s, so the look lasts until 3.2 s, not 1.8 s.
        assertFalse(noFace(2_200))
        assertFalse(noFace(3_200))
        assertTrue(noFace(3_201))
    }

    @Test
    fun `a second change of exposure also gets time to settle and a longer look`() {
        exposureRaised(400)
        exposureRaised(1_100, light = 200f)
        assertFalse(frames.begin(1_799))
        assertFalse(noFace(1_800))
        assertFalse(noFace(2_800))
        assertTrue(noFace(2_801))
    }

    @Test
    fun `a change of exposure after the time is up does not end the check, which looks longer`() {
        assertFalse(noFace(400))
        exposureRaised(1_900)
        assertFalse(frames.begin(2_599))
        assertFalse(noFace(2_600))
        assertFalse(noFace(3_600))
        assertTrue(noFace(3_601))
    }

    @Test
    fun `a face gets the longer look after a change of exposure as well`() {
        exposureRaised(400)
        // The look now lasts until 2.1 s.
        assertFalse(face(1_900, score = 0.20f))
        assertFalse(face(2_100, score = 0.20f))
    }

    @Test
    fun `faces seen before a change of exposure still count after it`() {
        assertFalse(face(400, score = 0.40f))
        assertFalse(face(500, score = 0.20f))
        exposureRaised(600)
        // The third frame with a face ends the check, and the best score is from before the change.
        assertTrue(face(1_300, score = 0.10f))
        assertEquals(CheckOutcome.Mismatch(0.40f), frames.outcome())
    }

    @Test
    fun `the reason for no face from before a change of exposure is kept`() {
        assertFalse(noFace(400, "face turned away"))
        exposureRaised(500)
        assertEquals(CheckOutcome.NoFace("face turned away"), frames.outcome())
    }

    @Test
    fun `the light of the last frame counts, also when an earlier one was darker`() {
        exposureRaised(400, light = 20f)
        // Brighter once the exposure is raised: the normal strictness applies.
        assertFalse(face(1_100, score = 0.35f, light = 60f))
        assertEquals(60f, frames.lightOfCheck)
        assertEquals(CheckOutcome.Mismatch(0.35f), frames.outcome())
    }

    @Test
    fun `a very dim picture is judged by the dim strictness`() {
        assertTrue(face(400, score = 0.35f, light = 24.9f))
        assertEquals(CheckOutcome.Match(0.35f, veryDim = true), frames.outcome())
        assertEquals(24.9f, frames.lightOfCheck)
    }

    @Test
    fun `a picture at the dim cutoff is judged by the normal strictness`() {
        assertFalse(face(400, score = 0.35f, light = GuardPolicy.DIM_CUTOFF))
        assertEquals(CheckOutcome.Mismatch(0.35f), frames.outcome())
    }

    @Test
    fun `a dim strictness that is set higher than the normal one is not used`() {
        val strictDim = CheckFrames(threshold = 0.45f, dimThreshold = 0.60f)
        assertTrue(face(400, score = 0.50f, light = 20f, of = strictDim))
        // The picture is still a very dim one, and the outcome says so.
        assertEquals(CheckOutcome.Match(0.50f, veryDim = true), strictDim.outcome())
        val stricter = CheckFrames(threshold = 0.45f, dimThreshold = 0.60f)
        assertFalse(face(400, score = 0.44f, light = 20f, of = stricter))
    }

    @Test
    fun `a face in a frame whose light is not known is judged by the normal strictness`() {
        assertTrue(frames.begin(400))
        assertFalse(frames.saw(400, CheckFrames.Seen.Face(0.35f)))
        assertEquals(CheckOutcome.Mismatch(0.35f), frames.outcome())
    }

    @Test
    fun `a frame that could not be measured leaves the light as it was`() {
        assertFalse(noFace(400, light = 120f))
        // It failed before its brightness was known.
        assertTrue(frames.begin(500))
        assertFalse(frames.saw(500, CheckFrames.Seen.Failed("IllegalStateException")))
        assertEquals(Looked(CheckOutcome.Failed("IllegalStateException"), light = 120f), frames.result())
    }

    @Test
    fun `a check whose only frame went wrong before it was measured has failed, with no reading`() {
        assertTrue(frames.begin(400))
        assertFalse(frames.saw(400, CheckFrames.Seen.Failed("IllegalStateException: Image is already closed")))
        assertEquals(Looked(CheckOutcome.Failed("IllegalStateException: Image is already closed"), light = null), frames.result())
    }

    @Test
    fun `a check whose frames all went wrong after they were measured comes with the light of the last one`() {
        // The plain case of a face engine that is broken: every frame is read, measured and then fails.
        assertFalse(failed(400, light = 90f))
        assertEquals(Looked(CheckOutcome.Failed("IllegalStateException: boom"), light = 90f), frames.result())
        assertFalse(failed(500, light = 70f))
        assertEquals(Looked(CheckOutcome.Failed("IllegalStateException: boom"), light = 70f), frames.result())
    }

    @Test
    fun `a frame that went wrong is not forgotten when the exposure changes, and the check looks on for the time that adds`() {
        assertFalse(failed(400, light = 60f))
        exposureRaised(1_500, light = 20f)
        assertEquals(CheckOutcome.Failed("IllegalStateException: boom"), frames.outcome())
        // The camera settles until 2200, and the check then looks until 3200.
        assertFalse(failed(2_300, light = 50f))
        assertFalse(failed(3_200, light = 50f))
        assertTrue(failed(3_201, light = 50f))
        assertEquals(Looked(CheckOutcome.Failed("IllegalStateException: boom"), light = 50f), frames.result())
    }

    @Test
    fun `a frame that went wrong after two faces were scored does not end the check`() {
        assertFalse(face(400, score = 0.20f))
        assertFalse(face(500, score = 0.20f))
        assertFalse(failed(600))
        assertTrue("the third face does", face(700, score = 0.20f))
    }

    @Test
    fun `a frame that only changed the exposure leaves the light as it was`() {
        // It was measured at 20 before the change and was not judged. The check goes by the 120
        // of the frame it judged, also when a later frame goes wrong before it is measured.
        assertFalse(noFace(400, light = 120f))
        exposureRaised(500, light = 20f)
        assertEquals(Looked(CheckOutcome.NoFace("no face"), light = 120f), frames.result())
        assertTrue(frames.begin(1_300))
        assertFalse(frames.saw(1_300, CheckFrames.Seen.Failed("IllegalStateException: Image is already closed")))
        assertEquals(Looked(CheckOutcome.Failed("IllegalStateException: Image is already closed"), light = 120f), frames.result())
    }

    @Test
    fun `a frame that went wrong after one that only changed the exposure has no reading to go by`() {
        // The 20 was measured before the exposure was raised. Nothing was judged in that light.
        exposureRaised(400, light = 20f)
        assertTrue(frames.begin(1_100))
        assertFalse(frames.saw(1_100, CheckFrames.Seen.Failed("IllegalStateException: Image is already closed")))
        assertEquals(Looked(CheckOutcome.Failed("IllegalStateException: Image is already closed"), light = null), frames.result())
    }

    @Test
    fun `a frame that is still being read when the check is asked leaves the light as it was`() {
        assertFalse(noFace(400, light = 120f))
        assertTrue(frames.begin(500))
        frames.measured(20f)
        assertEquals(Looked(CheckOutcome.NoFace("no face"), light = 120f), frames.result())
        // Once it is judged, the check goes by it.
        assertFalse(frames.saw(500, CheckFrames.Seen.NoFace("face turned away")))
        assertEquals(Looked(CheckOutcome.NoFace("face turned away"), light = 20f), frames.result())
    }

    @Test
    fun `nor does it change the light of a check that failed`() {
        assertFalse(failed(400, light = 90f))
        assertTrue(frames.begin(500))
        frames.measured(5f)
        assertEquals(Looked(CheckOutcome.Failed("IllegalStateException: boom"), light = 90f), frames.result())
    }

    @Test
    fun `a check that has seen enough keeps its light, whatever is reported after`() {
        assertTrue(face(400, score = 0.60f, light = 120f))
        frames.measured(5f)
        assertTrue(frames.saw(500, CheckFrames.Seen.NoFace("no face")))
        assertEquals(Looked(CheckOutcome.Match(0.60f), light = 120f), frames.result())
    }

    @Test
    fun `a frame that is measured and not judged gives no reading to a check that has none`() {
        // The first frame went wrong before it was measured, so the check has no light. The
        // second is measured and still being read, and then turns out to change the exposure.
        val closed = CheckFrames.Seen.Failed("IllegalStateException: Image is already closed")
        assertTrue(frames.begin(400))
        assertFalse(frames.saw(400, closed))
        assertTrue(frames.begin(500))
        frames.measured(5f)
        assertEquals(Looked(CheckOutcome.Failed(closed.reason), light = null), frames.result())
        frames.exposureChanged(500)
        assertEquals(Looked(CheckOutcome.Failed(closed.reason), light = null), frames.result())
    }

    @Test
    fun `nor to a check whose face, or whose frame without one, was not measured`() {
        // The service measures every frame before it looks for a face, so it does not report these. The rule holds all the same.
        assertTrue(frames.begin(400))
        assertFalse(frames.saw(400, CheckFrames.Seen.NoFace("no face")))
        assertTrue(frames.begin(500))
        frames.measured(5f)
        assertEquals(Looked(CheckOutcome.NoFace("no face"), light = null), frames.result())

        val other = CheckFrames(threshold = 0.45f, dimThreshold = 0.30f)
        assertTrue(other.begin(400))
        assertFalse(other.saw(400, CheckFrames.Seen.Face(0.35f)))
        assertTrue(other.begin(500))
        other.measured(5f)
        assertEquals(Looked(CheckOutcome.Mismatch(0.35f), light = null), other.result())
    }

    @Test
    fun `a bright frame that only lowered the exposure leaves the light as it was`() {
        // The frame that is not judged can be the brighter one too.
        exposureRaised(400, light = 20f)
        assertFalse(noFace(1_100, light = 60f))
        assertTrue(frames.begin(1_200))
        frames.measured(200f)
        assertEquals("still being read", Looked(CheckOutcome.NoFace("no face"), light = 60f), frames.result())
        frames.exposureChanged(1_200)
        assertEquals(Looked(CheckOutcome.NoFace("no face"), light = 60f), frames.result())
    }

    @Test
    fun `a check whose exposure goes up and down goes by the last frame it judged`() {
        // A room that reads about 46 at normal exposure and 182 at raised exposure. Nothing goes
        // wrong: a frame under 45 raises the exposure, the next one is over 110 and lowers it
        // again, and in between the check judges frames. It runs until it is asked.
        assertFalse(noFace(400, light = 47f))
        exposureRaised(500, light = 44f)
        exposureRaised(1_300, light = 182f) // lowers it again: the camera reports any change the same way
        assertFalse(noFace(2_100, light = 46f))
        exposureRaised(2_200, light = 44f)
        exposureRaised(3_000, light = 185f)
        assertFalse(noFace(3_800, light = 46f))
        exposureRaised(3_900, light = 43f)
        exposureRaised(4_700, light = 185f)
        assertEquals(Looked(CheckOutcome.NoFace("no face"), light = 46f), frames.result())
    }

    @Test
    fun `the light of a frame that was judged is kept when later frames are not measured`() {
        assertFalse(failed(400, light = 90f))
        assertTrue(frames.begin(500))
        assertFalse(frames.saw(500, CheckFrames.Seen.NoFace("no face")))
        assertTrue(frames.begin(600))
        assertFalse(frames.saw(600, CheckFrames.Seen.Failed("IllegalStateException: boom")))
        assertEquals(Looked(CheckOutcome.Failed("IllegalStateException: boom"), light = 90f), frames.result())
    }

    @Test
    fun `a face in a frame that was not measured is not held to the light of a frame before it`() {
        // 0.35 would pass in the dim light of the frame before, whether that one was judged or only changed the exposure.
        assertFalse(face(400, score = 0.10f, light = 20f))
        assertTrue(frames.begin(500))
        assertFalse(frames.saw(500, CheckFrames.Seen.Face(0.35f)))
        assertEquals(Looked(CheckOutcome.Mismatch(0.35f), light = 20f), frames.result())

        val afterExposure = CheckFrames(threshold = 0.45f, dimThreshold = 0.30f)
        assertTrue(afterExposure.begin(400))
        afterExposure.measured(20f)
        afterExposure.exposureChanged(400)
        assertTrue(afterExposure.begin(1_100))
        assertFalse(afterExposure.saw(1_100, CheckFrames.Seen.Face(0.35f)))
        // No frame of this check was both measured and judged, so it comes with no reading.
        assertEquals(Looked(CheckOutcome.Mismatch(0.35f), light = null), afterExposure.result())
    }

    @Test
    fun `what the frames add up to comes with the light of the last frame judged`() {
        assertFalse(noFace(400, light = 90f))
        assertEquals(Looked(CheckOutcome.NoFace("no face"), light = 90f), frames.result())
        assertFalse(failed(500, light = 70f))
        assertEquals(Looked(CheckOutcome.Failed("IllegalStateException: boom"), light = 70f), frames.result())
        assertTrue(face(600, score = 0.60f, light = 80f))
        assertEquals(Looked(CheckOutcome.Match(0.60f), light = 80f), frames.result())
    }

    // Frames that went wrong

    @Test
    fun `a check whose frames all went wrong has failed, and gives the last reason`() {
        assertFalse(failed(400, "IllegalStateException: first"))
        assertFalse(failed(1_800, "IllegalStateException: second"))
        assertTrue(failed(1_801, "IllegalStateException: last"))
        assertEquals(CheckOutcome.Failed("IllegalStateException: last"), frames.outcome())
    }

    @Test
    fun `one frame that went wrong makes the check a failed one, whatever the frames with no face showed`() {
        // A face engine that breaks on faces still says "no face" for the frames without one.
        assertFalse(noFace(400, "face turned away"))
        assertFalse(failed(500))
        assertFalse(noFace(600, "no face"))
        assertTrue(noFace(1_801, "no face"))
        assertEquals(CheckOutcome.Failed("IllegalStateException: boom"), frames.outcome())
    }

    @Test
    fun `a face that was scored decides, also when other frames went wrong`() {
        assertFalse(failed(400))
        assertFalse(face(500, score = 0.20f))
        assertFalse(failed(600))
        assertEquals(CheckOutcome.Mismatch(0.20f), frames.outcome())
        assertTrue(face(700, score = 0.60f))
        assertEquals(CheckOutcome.Match(0.60f), frames.outcome())
    }

    @Test
    fun `frames that went wrong do not use up the three frames a face gets`() {
        assertFalse(face(400, score = 0.20f))
        assertFalse(failed(500))
        assertFalse(failed(600))
        assertFalse(face(700, score = 0.25f))
        assertTrue(face(800, score = 0.15f))
        assertEquals(CheckOutcome.Mismatch(0.25f), frames.outcome())
    }

    @Test
    fun `a frame that went wrong after the time for looking ends a check that saw a face`() {
        assertFalse(face(400, score = 0.20f))
        assertTrue(failed(1_801))
        assertEquals(CheckOutcome.Mismatch(0.20f), frames.outcome())
    }

    @Test
    fun `however many frames go wrong, the check goes on looking until its time is up`() {
        for (t in 400L..1_800L step 100) assertFalse("at $t", failed(t))
        assertTrue(failed(1_801))
    }

    @Test
    fun `asked early, a check with a frame that went wrong has failed`() {
        assertFalse(failed(400))
        assertEquals(CheckOutcome.Failed("IllegalStateException: boom"), frames.outcome())
    }

    @Test
    fun `a check with no frame at all has not failed`() {
        // The camera gave nothing, as when another app holds it. That is no fault of this app.
        assertEquals(CheckOutcome.Skipped("camera busy or unavailable"), frames.outcome())
    }

    // Each face is judged in the light of its own frame (finding 7 of the code review)

    @Test
    fun `a face is judged by the light of its own frame, not by that of the last frame`() {
        // 0.35 is "not you" in normal light. That the room is very dim a second later does not make it the owner.
        assertFalse(face(400, score = 0.35f, light = 120f))
        assertTrue(noFace(1_801, light = 20f))
        assertEquals(Looked(CheckOutcome.Mismatch(0.35f), light = 20f), frames.result())
    }

    @Test
    fun `three faces that each fail in their own light are not you, whatever the light of the last`() {
        assertFalse(face(400, score = 0.40f, light = 120f))
        assertFalse(face(500, score = 0.10f, light = 20f))
        assertTrue(face(600, score = 0.05f, light = 20f))
        assertEquals(Looked(CheckOutcome.Mismatch(0.40f), light = 20f), frames.result())
    }

    @Test
    fun `a face that fails in dim light stays failed when the light comes back`() {
        assertFalse(face(400, score = 0.25f, light = 20f))
        assertTrue(noFace(1_801, light = 120f))
        // The outcome says which strictness the face was held to. The light is that of the last frame judged.
        assertEquals(Looked(CheckOutcome.Mismatch(0.25f, veryDim = true), light = 120f), frames.result())
    }

    @Test
    fun `a match gives the score of the face that matched, not a better one that did not`() {
        // 0.40 failed in normal light. 0.32 passed in very dim light, and that is the face that counts.
        assertFalse(face(400, score = 0.40f, light = 120f))
        assertTrue(face(500, score = 0.32f, light = 20f))
        assertEquals(Looked(CheckOutcome.Match(0.32f, veryDim = true), light = 20f), frames.result())
    }

    @Test
    fun `of the faces that failed, the best score counts, with the strictness it was held to`() {
        assertFalse(face(400, score = 0.28f, light = 20f))
        assertFalse(face(500, score = 0.20f, light = 120f))
        assertTrue(face(600, score = 0.10f, light = 120f))
        assertEquals(Looked(CheckOutcome.Mismatch(0.28f, veryDim = true), light = 120f), frames.result())
    }

    @Test
    fun `of two faces with the same score that failed, the first counts`() {
        assertFalse(face(400, score = 0.28f, light = 20f))
        assertFalse(face(500, score = 0.28f, light = 120f))
        assertEquals(CheckOutcome.Mismatch(0.28f, veryDim = true), frames.outcome())

        val other = CheckFrames(threshold = 0.45f, dimThreshold = 0.30f)
        assertFalse(face(400, score = 0.28f, light = 120f, of = other))
        assertFalse(face(500, score = 0.28f, light = 20f, of = other))
        assertEquals(CheckOutcome.Mismatch(0.28f, veryDim = false), other.outcome())
    }

    @Test
    fun `of the faces that failed the best score counts, not the one nearest to its strictness`() {
        assertFalse(face(400, score = 0.40f, light = 120f))
        assertFalse(face(500, score = 0.29f, light = 20f))
        assertEquals(CheckOutcome.Mismatch(0.40f), frames.outcome())
    }

    @Test
    fun `a face that failed is not let through by a very dim frame that only changed the exposure`() {
        // The camera is covered after the face was seen. The first dark frame only raises the exposure.
        assertFalse(face(400, score = 0.35f, light = 120f))
        exposureRaised(500, light = 8f)
        assertEquals(Looked(CheckOutcome.Mismatch(0.35f), light = 120f), frames.result())
        // The check looks on. The dark frames after the camera has settled are judged, and it goes by their light.
        assertFalse(noFace(1_250, light = 14f))
        assertTrue(noFace(2_250, light = 14f))
        assertEquals(Looked(CheckOutcome.Mismatch(0.35f), light = 14f), frames.result())
    }

    @Test
    fun `nor by a very dim frame that is still being read when the check is asked`() {
        assertFalse(face(400, score = 0.35f, light = 120f))
        assertTrue(frames.begin(500))
        frames.measured(8f)
        assertEquals(Looked(CheckOutcome.Mismatch(0.35f), light = 120f), frames.result())
    }

    @Test
    fun `a face in a frame that was not measured can still be the owner's, by the normal strictness`() {
        assertFalse(face(400, score = 0.10f, light = 20f))
        assertTrue(frames.begin(500))
        assertTrue(frames.saw(500, CheckFrames.Seen.Face(0.50f)))
        assertEquals(Looked(CheckOutcome.Match(0.50f, veryDim = false), light = 20f), frames.result())
    }

    @Test
    fun `a score that is not a number is not you, and does not stand in the way of a face that matches`() {
        assertFalse(face(400, score = Float.NaN, light = 120f))
        assertEquals(CheckOutcome.Mismatch(Float.NaN), frames.outcome())
        assertTrue(face(500, score = 0.60f, light = 120f))
        assertEquals(CheckOutcome.Match(0.60f), frames.outcome())
    }

    @Test
    fun `of the faces that failed, a score that is a number counts before one that is not`() {
        assertFalse(face(400, score = Float.NaN, light = 120f))
        assertFalse(face(500, score = 0.20f, light = 20f))
        assertEquals(CheckOutcome.Mismatch(0.20f, veryDim = true), frames.outcome())
        assertTrue(face(600, score = Float.NaN, light = 120f))
        assertEquals(CheckOutcome.Mismatch(0.20f, veryDim = true), frames.outcome())
    }

    @Test
    fun `a face in normal light is not called dim`() {
        assertTrue(face(400, score = 0.60f, light = 25f))
        assertEquals(CheckOutcome.Match(0.60f, veryDim = false), frames.outcome())
    }
}
