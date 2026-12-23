package io.github.adagioburner.facesecurity

import com.google.mlkit.vision.face.FaceLandmark
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.util.Locale

/** What the Test screen says the detector made of a face. */
class FaceReadoutTest {

    // The detector's numbers for the five points, as its library has them.
    private val leftEye = 4
    private val rightEye = 10
    private val nose = 6
    private val mouthLeft = 5
    private val mouthRight = 11

    /** Where the five points are from left to right, in a picture in which the detector's left eye is on the right. */
    private val all = mapOf(leftEye to 290f, rightEye to 210f, nose to 250f, mouthLeft to 280f, mouthRight to 220f)

    private fun without(vararg missing: Int) = all - missing.toSet()

    private fun readout(
        yaw: Float = 0f,
        pitch: Float = 0f,
        roll: Float = 0f,
        widthPx: Int = 200,
        byBox: Boolean = false,
        points: Map<Int, Float> = all,
    ) = FaceReadout.of(yaw, pitch, roll, widthPx, byBox) { points[it] }

    private val vector = floatArrayOf(1f, 0f)

    private fun line(face: FaceResult) = TestText.readout(exposureChanged = false, face)

    private val straight = "Detector: sideways +0°, up or down +0°, tilted +0°, 200 px wide."
    private val eyeOnRight = " Left eye on the right of the detector's picture."
    private val eyeOnLeft = " Left eye on the left of the detector's picture."

    // From the detector's answer

    @Test
    fun `the five points go by the detector's own numbers for them`() {
        assertEquals(leftEye, FaceLandmark.LEFT_EYE)
        assertEquals(rightEye, FaceLandmark.RIGHT_EYE)
        assertEquals(nose, FaceLandmark.NOSE_BASE)
        assertEquals(mouthLeft, FaceLandmark.MOUTH_LEFT)
        assertEquals(mouthRight, FaceLandmark.MOUTH_RIGHT)
        assertEquals(
            listOf(leftEye to "left eye", rightEye to "right eye", nose to "nose", mouthLeft to "left mouth corner", mouthRight to "right mouth corner"),
            FaceReadout.POINTS,
        )
    }

    @Test
    fun `the readout keeps the detector's angles and the face's width as they were given`() {
        val r = readout(yaw = -14.2f, pitch = 3.4f, roll = -7.5f, widthPx = 213)
        assertEquals(-14.2f, r.yaw, 0f)
        assertEquals(3.4f, r.pitch, 0f)
        assertEquals(-7.5f, r.roll, 0f)
        assertEquals(213, r.widthPx)
    }

    @Test
    fun `the readout keeps what the engine says of cutting the face out by its box`() {
        assertEquals(true, readout(byBox = true).byBox)
        assertEquals(false, readout(byBox = false).byBox)
        // It is the engine's word, not a count of the points.
        assertEquals(false, readout(byBox = false, points = without(mouthRight)).byBox)
    }

    @Test
    fun `with all five points found none is missing`() {
        assertEquals(emptyList<String>(), readout().missing)
    }

    @Test
    fun `a point that was not found is named as the detector names it`() {
        assertEquals(listOf("left eye"), readout(points = without(leftEye)).missing)
        assertEquals(listOf("right eye"), readout(points = without(rightEye)).missing)
        assertEquals(listOf("nose"), readout(points = without(nose)).missing)
        assertEquals(listOf("left mouth corner"), readout(points = without(mouthLeft)).missing)
        assertEquals(listOf("right mouth corner"), readout(points = without(mouthRight)).missing)
    }

    @Test
    fun `several points that were not found are named, eyes first, then the nose, then the mouth`() {
        assertEquals(listOf("nose", "right mouth corner"), readout(points = without(mouthRight, nose)).missing)
        assertEquals(
            listOf("left eye", "right eye", "nose", "left mouth corner", "right mouth corner"),
            readout(points = emptyMap()).missing,
        )
    }

    @Test
    fun `the detector is asked for the five points and for no other`() {
        val asked = mutableSetOf<Int>()
        FaceReadout.of(0f, 0f, 0f, 200, false) { asked += it; 250f }
        assertEquals(setOf(leftEye, rightEye, nose, mouthLeft, mouthRight), asked)
    }

    @Test
    fun `whether the detector's left eye is on the left of the picture goes by where the two eyes are`() {
        assertEquals(false, readout().leftEyeOnLeft)
        assertEquals(true, readout(points = all + (leftEye to 210f) + (rightEye to 290f)).leftEyeOnLeft)
        // However little.
        assertEquals(true, readout(points = all + (leftEye to 249.5f) + (rightEye to 250f)).leftEyeOnLeft)
        assertEquals(false, readout(points = all + (leftEye to 250f) + (rightEye to 249.5f)).leftEyeOnLeft)
        // Neither is on the left of the other.
        assertEquals(false, readout(points = all + (leftEye to 250f) + (rightEye to 250f)).leftEyeOnLeft)
    }

    @Test
    fun `without both eyes nothing is said about which is on the left`() {
        assertNull(readout(points = without(leftEye)).leftEyeOnLeft)
        assertNull(readout(points = without(rightEye)).leftEyeOnLeft)
        assertNull(readout(points = without(leftEye, rightEye)).leftEyeOnLeft)
        // The other points do not come into it.
        assertEquals(false, readout(points = without(nose, mouthLeft, mouthRight)).leftEyeOnLeft)
    }

    // On the Test screen

    @Test
    fun `the line gives the three angles with their signs, the width, the points and the side of the left eye`() {
        val face = FaceResult.Found(vector, readout(yaw = 14f, pitch = -3f, roll = 2f, widthPx = 212))
        assertEquals(
            "Detector: sideways +14°, up or down -3°, tilted +2°, 212 px wide. Points: all 5. Left eye on the right of the detector's picture.",
            line(face),
        )
        val other = FaceResult.Found(vector, readout(yaw = -14f, pitch = 3f, roll = -2f, widthPx = 213))
        assertEquals(
            "Detector: sideways -14°, up or down +3°, tilted -2°, 213 px wide. Points: all 5. Left eye on the right of the detector's picture.",
            line(other),
        )
    }

    @Test
    fun `an angle is given to the nearest whole degree`() {
        fun sideways(yaw: Float) = line(FaceResult.Found(vector, readout(yaw = yaw)))!!.substringAfter("sideways ").substringBefore(",")
        assertEquals("+15°", sideways(14.7f))
        assertEquals("+14°", sideways(14.2f))
        assertEquals("-15°", sideways(-14.7f))
        assertEquals("-14°", sideways(-14.2f))
        assertEquals("+35°", sideways(35.4f))
    }

    @Test
    fun `an angle that rounds to nothing reads as plus nothing, whichever side of it it is on`() {
        val face = FaceResult.Found(vector, readout(yaw = -0.4f, pitch = 0.4f, roll = -0f))
        assertEquals("$straight Points: all 5.$eyeOnRight", line(face))
    }

    @Test
    fun `an angle that is not a number reads as a question mark`() {
        val face = FaceResult.Found(vector, readout(yaw = Float.NaN, pitch = 1f, roll = Float.NaN))
        assertEquals("Detector: sideways ?, up or down +1°, tilted ?, 200 px wide. Points: all 5.$eyeOnRight", line(face))
    }

    @Test
    fun `the line and the count have the same digits whatever the phone's language`() {
        val before = Locale.getDefault()
        try {
            Locale.setDefault(Locale.forLanguageTag("ar-EG"))
            val face = FaceResult.Found(vector, readout(yaw = -15f, pitch = 3f, widthPx = 213, byBox = true, points = without(nose)))
            assertEquals(
                "Detector: sideways -15°, up or down +3°, tilted +0°, 213 px wide. Points: 4 of 5, not the nose." +
                    " Cut out by its box, not laid out by its points.$eyeOnRight",
                line(face),
            )
            assertEquals(counts("0 of 0", "1 of 1", "0 of 0"), tally(face))
        } finally {
            Locale.setDefault(before)
        }
    }

    @Test
    fun `each angle is in its own place in the line`() {
        val face = FaceResult.Found(vector, readout(yaw = 1f, pitch = 2f, roll = 3f, widthPx = 4))
        assertEquals("Detector: sideways +1°, up or down +2°, tilted +3°, 4 px wide. Points: all 5.$eyeOnRight", line(face))
    }

    @Test
    fun `a compared face that the engine cut out by its box is said to be`() {
        val face = FaceResult.Found(vector, readout(byBox = true, points = without(mouthLeft)))
        assertEquals(
            "$straight Points: 4 of 5, not the left mouth corner. Cut out by its box, not laid out by its points.$eyeOnRight",
            line(face),
        )
    }

    @Test
    fun `a compared face without an eye and another point is said to be cut out by its box, and nothing is said of its eyes`() {
        val face = FaceResult.Found(vector, readout(byBox = true, points = without(rightEye, mouthRight)))
        assertEquals(
            "$straight Points: 3 of 5, not the right eye, the right mouth corner. Cut out by its box, not laid out by its points.",
            line(face),
        )
    }

    @Test
    fun `whether a face is said to be cut out by its box goes by the engine's word alone`() {
        // Not by how many points there are.
        assertEquals(
            "$straight Points: all 5. Cut out by its box, not laid out by its points.$eyeOnRight",
            line(FaceResult.Found(vector, readout(byBox = true))),
        )
        assertEquals(
            "$straight Points: 4 of 5, not the nose.$eyeOnRight",
            line(FaceResult.Found(vector, readout(byBox = false, points = without(nose)))),
        )
    }

    @Test
    fun `a face that is not compared is not said to be cut out at all`() {
        val face = FaceResult.NoFace("face turned away", readout(yaw = 38f, byBox = true, points = without(leftEye, mouthLeft)))
        assertEquals(
            "Detector: sideways +38°, up or down +0°, tilted +0°, 200 px wide. Points: 3 of 5, not the left eye, the left mouth corner.",
            line(face),
        )
    }

    @Test
    fun `a face with none of its points has its line, which names all five`() {
        val face = FaceResult.Found(vector, readout(byBox = true, points = emptyMap()))
        assertEquals(
            "$straight Points: 0 of 5, not the left eye, the right eye, the nose, the left mouth corner, the right mouth corner." +
                " Cut out by its box, not laid out by its points.",
            line(face),
        )
    }

    @Test
    fun `the line says which side the detector's left eye is on`() {
        val face = FaceResult.Found(vector, readout(points = all + (leftEye to 210f) + (rightEye to 290f)))
        assertEquals("$straight Points: all 5.$eyeOnLeft", line(face))
    }

    @Test
    fun `a face that is found and not compared has its line too`() {
        val small = FaceResult.NoFace("face too small", readout(yaw = -5f, pitch = 12f, widthPx = 48))
        assertEquals("Detector: sideways -5°, up or down +12°, tilted +0°, 48 px wide. Points: all 5.$eyeOnRight", line(small))
        // Turned further up or down than a check compares.
        val down = FaceResult.NoFace("face turned away", readout(pitch = -41f))
        assertEquals("Detector: sideways +0°, up or down -41°, tilted +0°, 200 px wide. Points: all 5.$eyeOnRight", line(down))
    }

    @Test
    fun `there is no line when the detector found no face, or the engine gave no readout`() {
        assertNull(line(FaceResult.NoFace("no face")))
        assertNull(line(FaceResult.Found(vector)))
    }

    @Test
    fun `there is no line for a picture that made the camera change its exposure, which is not judged`() {
        assertNull(TestText.readout(exposureChanged = true, FaceResult.Found(vector, readout(yaw = 14f))))
        assertNull(TestText.readout(exposureChanged = true, FaceResult.NoFace("face turned away", readout(yaw = 38f))))
    }

    // In the activity log

    @Test
    fun `the log line is the verdict, and the detector's line after it when there is one`() {
        assertEquals("Test: Score 0.52: recognized as you. Detector: turned.", TestText.logLine("Score 0.52: recognized as you", "Detector: turned."))
        assertEquals("Test: No usable face: no face (light 120)", TestText.logLine("No usable face: no face (light 120)", null))
    }

    @Test
    fun `the log line of a face that is not compared has the detector's line too`() {
        val face = FaceResult.NoFace("face turned away", readout(yaw = 38f, points = without(mouthLeft)))
        assertEquals(
            "Test: No usable face: face turned away (light 120)." +
                " Detector: sideways +38°, up or down +0°, tilted +0°, 200 px wide. Points: 4 of 5, not the left mouth corner.$eyeOnRight",
            TestText.logLine("No usable face: face turned away (light 120)", line(face)),
        )
    }

    // Over a visit to the Test screen

    private fun compared(yaw: Float, byBox: Boolean = false): FaceResult =
        FaceResult.Found(vector, readout(yaw = yaw, byBox = byBox, points = if (byBox) without(mouthLeft) else all))

    private fun tally(vararg faces: FaceResult) = ReadoutTally().also { t -> faces.forEach { t.add(exposureChanged = false, it) } }.summary()

    private fun counts(a: String, b: String, c: String) =
        "Compared faces cut out by their box, by turn to the side: $a up to 12°, $b from 12° to 24°, $c over 24°."

    @Test
    fun `a visit in which no face was compared has no count`() {
        assertNull(ReadoutTally().summary())
        assertNull(tally(FaceResult.NoFace("no face"), FaceResult.Found(vector)))
    }

    @Test
    fun `the count is of compared faces, and of those among them that were cut out by their box`() {
        assertEquals(counts("1 of 3", "0 of 0", "0 of 0"), tally(compared(0f), compared(5f, byBox = true), compared(-5f)))
    }

    @Test
    fun `a face is counted by how far it is turned to the side, either way`() {
        assertEquals(
            counts("0 of 2", "1 of 3", "2 of 3"),
            tally(
                compared(3f), compared(-11f),
                compared(13f), compared(-20f, byBox = true), compared(24f),
                compared(30f, byBox = true), compared(-35f, byBox = true), compared(-28f),
            ),
        )
    }

    @Test
    fun `a face turned as far as a group reaches is in that group, and one turned further is in the next`() {
        assertEquals(counts("0 of 1", "0 of 0", "0 of 0"), tally(compared(12f)))
        assertEquals(counts("0 of 1", "0 of 0", "0 of 0"), tally(compared(-12f)))
        assertEquals(counts("0 of 0", "0 of 1", "0 of 0"), tally(compared(12.1f)))
        assertEquals(counts("0 of 0", "0 of 1", "0 of 0"), tally(compared(-24f)))
        assertEquals(counts("0 of 0", "0 of 0", "0 of 1"), tally(compared(24.1f)))
        assertEquals(counts("0 of 0", "0 of 0", "0 of 1"), tally(compared(-35f)))
    }

    @Test
    fun `whether a face counts as cut out by its box goes by the engine's word, not by its points`() {
        val allPoints = FaceResult.Found(vector, readout(byBox = true))
        val fewPoints = FaceResult.Found(vector, readout(yaw = 20f, byBox = false, points = without(leftEye, nose)))
        assertEquals(counts("1 of 1", "0 of 1", "0 of 0"), tally(allPoints, fewPoints))
    }

    @Test
    fun `a face that is found and not compared is not counted`() {
        val turned = FaceResult.NoFace("face turned away", readout(yaw = 40f, byBox = true, points = without(mouthLeft)))
        val small = FaceResult.NoFace("face too small", readout(yaw = 2f, widthPx = 40))
        assertNull(tally(turned, small))
        assertEquals(counts("0 of 1", "0 of 0", "0 of 0"), tally(turned, small, compared(0f)))
    }

    @Test
    fun `a picture that made the camera change its exposure is not counted`() {
        val t = ReadoutTally()
        t.add(exposureChanged = true, compared(0f, byBox = true))
        assertNull(t.summary())
        t.add(exposureChanged = false, compared(0f))
        t.add(exposureChanged = true, compared(0f, byBox = true))
        assertEquals(counts("0 of 1", "0 of 0", "0 of 0"), t.summary())
    }

    @Test
    fun `a face whose turn is not a number is counted with those turned furthest`() {
        assertEquals(counts("0 of 0", "0 of 0", "1 of 1"), tally(compared(Float.NaN, byBox = true)))
    }

    @Test
    fun `asking for the count does not start it again`() {
        val t = ReadoutTally()
        t.add(false, compared(0f))
        assertEquals(counts("0 of 1", "0 of 0", "0 of 0"), t.summary())
        t.add(false, compared(0f, byBox = true))
        assertEquals(counts("1 of 2", "0 of 0", "0 of 0"), t.summary())
    }
}
