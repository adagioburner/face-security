package io.github.adagioburner.facesecurity

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class JudgingTest {

    private val strictness = Strictness(normal = 0.45f, dim = 0.30f)

    @Test
    fun `in normal light a face needs the normal score`() {
        assertEquals(Judged(0.50f, needed = 0.45f, veryDim = false), strictness.judge(0.50f, light = 120f))
        assertTrue(strictness.judge(0.50f, light = 120f).isOwner)
        assertFalse(strictness.judge(0.44f, light = 120f).isOwner)
    }

    @Test
    fun `a score exactly at the strictness is the owner's, and one a hair under it is not`() {
        assertTrue(strictness.judge(0.45f, light = 120f).isOwner)
        assertTrue(strictness.judge(0.30f, light = 10f).isOwner)
        assertFalse(strictness.judge(0.4499f, light = 120f).isOwner)
        assertFalse(strictness.judge(0.2999f, light = 10f).isOwner)
    }

    @Test
    fun `a strong score in a very dim picture still needed only the dim strictness`() {
        assertEquals(Judged(0.60f, needed = 0.30f, veryDim = true), strictness.judge(0.60f, light = 10f))
    }

    @Test
    fun `a picture with no light at all is a very dim one`() {
        assertEquals(Judged(0.35f, needed = 0.30f, veryDim = true), strictness.judge(0.35f, light = 0f))
    }

    @Test
    fun `in a very dim picture a face needs the dim score`() {
        assertEquals(Judged(0.35f, needed = 0.30f, veryDim = true), strictness.judge(0.35f, light = 24.9f))
        assertTrue(strictness.judge(0.35f, light = 24.9f).isOwner)
        assertFalse(strictness.judge(0.29f, light = 0f).isOwner)
    }

    @Test
    fun `a picture at the dim cutoff is not very dim`() {
        assertEquals(Judged(0.35f, needed = 0.45f, veryDim = false), strictness.judge(0.35f, light = GuardPolicy.DIM_CUTOFF))
        assertEquals(25f, GuardPolicy.DIM_CUTOFF)
    }

    @Test
    fun `a picture whose light is not known is held to the normal strictness`() {
        assertEquals(Judged(0.35f, needed = 0.45f, veryDim = false), strictness.judge(0.35f, light = null))
    }

    @Test
    fun `a dim strictness that is set higher than the normal one is not used`() {
        val odd = Strictness(normal = 0.45f, dim = 0.60f)
        assertEquals(Judged(0.50f, needed = 0.45f, veryDim = true), odd.judge(0.50f, light = 20f))
        assertEquals(Judged(0.50f, needed = 0.45f, veryDim = false), odd.judge(0.50f, light = 120f))
    }

    @Test
    fun `a score that is not a number is nobody's`() {
        assertFalse(strictness.judge(Float.NaN, light = 120f).isOwner)
        assertFalse(strictness.judge(Float.NaN, light = 10f).isOwner)
    }

    // What the Test screen says

    @Test
    fun `the Test screen says the score, the verdict, the light and the strictness that applied`() {
        assertEquals(
            "Score %.2f: recognized as you (light %.0f, strictness %.2f)".format(0.52f, 63f, 0.45f),
            TestText.face(strictness.judge(0.52f, light = 63.4f), light = 63.4f),
        )
        assertEquals(
            "Score %.2f: NOT recognized (light %.0f, strictness %.2f)".format(0.31f, 63f, 0.45f),
            TestText.face(strictness.judge(0.31f, light = 63.4f), light = 63.4f),
        )
    }

    @Test
    fun `in a very dim picture the Test screen names the dim-light strictness`() {
        assertEquals(
            "Score %.2f: recognized as you (light %.0f, dim-light strictness %.2f)".format(0.31f, 18f, 0.30f),
            TestText.face(strictness.judge(0.31f, light = 18f), light = 18f),
        )
        assertEquals(
            "Score %.2f: NOT recognized (light %.0f, dim-light strictness %.2f)".format(0.29f, 18f, 0.30f),
            TestText.face(strictness.judge(0.29f, light = 18f), light = 18f),
        )
    }

    @Test
    fun `a check's frame and the Test screen's picture get the same verdict for the same face and light`() {
        // Both go through Strictness, which is the point: this fails if either stops doing so.
        // The faces are unit vectors whose score against the registered one is their first number.
        val enrolled = listOf(floatArrayOf(1f, 0f))
        for (light in listOf(0f, 10f, 24.9f, 25f, 44f, 120f, 255f)) for (score in listOf(-1f, 0.29f, 0.30f, 0.35f, 0.44f, 0.45f, 0.90f)) {
            val frames = CheckFrames(threshold = 0.45f, dimThreshold = 0.30f)
            assertTrue(frames.begin(400))
            frames.measured(light)
            frames.saw(400, CheckFrames.Seen.Face(score))
            val outcome = frames.result().outcome
            val line = TestText.picture(light, exposureChanged = false, FaceResult.Found(floatArrayOf(score, 0f)), enrolled, strictness)
            assertEquals("score $score in light $light: $line", outcome is CheckOutcome.Match, line.contains("recognized as you"))
            assertEquals("score $score in light $light: $line", outcome is CheckOutcome.Mismatch, line.contains("NOT recognized"))
            val dim = (outcome as? CheckOutcome.Match)?.veryDim ?: (outcome as CheckOutcome.Mismatch).veryDim
            assertEquals("score $score in light $light: $line", dim, line.contains("dim-light strictness"))
        }
    }

    @Test
    fun `the Test screen's line for a picture gives the best score against the registered faces, in the light of that picture`() {
        val enrolled = listOf(floatArrayOf(0f, 1f), floatArrayOf(1f, 0f))
        val face = FaceResult.Found(floatArrayOf(0.35f, 0.10f))
        assertEquals(TestText.face(Judged(0.35f, needed = 0.45f, veryDim = false), 120f), TestText.picture(120f, false, face, enrolled, strictness))
        assertEquals(TestText.face(Judged(0.35f, needed = 0.30f, veryDim = true), 18f), TestText.picture(18f, false, face, enrolled, strictness))
        assertEquals(TestText.noFace("face too small", 18f), TestText.picture(18f, false, FaceResult.NoFace("face too small"), enrolled, strictness))
    }

    @Test
    fun `a picture that made the camera change its exposure is not judged on the Test screen, whatever it shows`() {
        val enrolled = listOf(floatArrayOf(1f, 0f))
        assertEquals(TestText.adjusting(20f), TestText.picture(20f, true, FaceResult.Found(floatArrayOf(0.90f, 0f)), enrolled, strictness))
        assertEquals(TestText.adjusting(20f), TestText.picture(20f, true, FaceResult.NoFace("no face"), enrolled, strictness))
    }

    @Test
    fun `the Test screen rounds the light it shows, as the log does`() {
        assertEquals("No usable face: no face (light %.0f)".format(64f), TestText.noFace("no face", light = 63.6f))
        assertEquals("Adjusting to the light (light %.0f)".format(64f), TestText.adjusting(light = 63.6f))
        // So a picture just under the dim cutoff of 25 reads "light 25" with the dim-light strictness.
        assertEquals(
            "Score %.2f: recognized as you (light %.0f, dim-light strictness %.2f)".format(0.35f, 25f, 0.30f),
            TestText.face(strictness.judge(0.35f, light = 24.9f), light = 24.9f),
        )
    }

    @Test
    fun `the line under the verdict gives the number of pictures a check really looks at`() {
        assertEquals(3, CheckFrames.MAX_FACE_FRAMES)
        assertTrue(TestText.ONE_PICTURE, TestText.ONE_PICTURE.contains("looks at up to three and needs one"))
    }

    @Test
    fun `the Test screen gives the light also when it finds no face or changes the exposure`() {
        assertEquals("No usable face: too dark (light %.0f)".format(12f), TestText.noFace("too dark", light = 12f))
        assertEquals("Adjusting to the light (light %.0f)".format(20f), TestText.adjusting(light = 20f))
    }

    @Test
    fun `a reason with a percent sign is shown as it is`() {
        assertEquals("No usable face: 100% odd %d (light " + "%.0f".format(12f) + ")", TestText.noFace("100% odd %d", light = 12f))
    }
}
