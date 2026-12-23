package io.github.adagioburner.facesecurity

import kotlin.math.abs

/** What the Test screen says about one picture. Plain Kotlin, so tests can read it. */
internal object TestText {

    /**
     * The line for a picture of brightness [light] in which the face engine found [face].
     * The face is held to what a check would hold it to in that light. A picture that made the
     * camera change its exposure is not judged, as in a check.
     */
    fun picture(light: Float, exposureChanged: Boolean, face: FaceResult, enrolled: List<FloatArray>, strictness: Strictness): String =
        if (exposureChanged) adjusting(light) else when (face) {
            is FaceResult.Found -> face(strictness.judge(FaceMath.bestScore(face.embedding, enrolled), light), light)
            is FaceResult.NoFace -> noFace(face.reason, light)
        }

    fun face(judged: Judged, light: Float): String = "Score %.2f: %s (light %.0f, %s %.2f)".format(
        judged.score,
        if (judged.isOwner) "recognized as you" else "NOT recognized",
        light,
        if (judged.veryDim) "dim-light strictness" else "strictness",
        judged.needed,
    )

    fun noFace(reason: String, light: Float): String = "No usable face: %s (light %.0f)".format(reason, light)

    /**
     * What the detector made of the face in a picture, for the line under the verdict, or null
     * when there is nothing to say: the detector found no face at all, or the picture made the
     * camera change its exposure and is not judged.
     *
     * It is there so that what the detector does on this phone can be seen: how far it finds a
     * face turned, with its own signs, how wide, and whether it found the five points that lay
     * a face onto the model's layout. An eye or a mouth corner is called left or right as the
     * detector calls it. The line also says on which side of the detector's picture the left eye
     * is. That picture is not the preview under the line, which is mirrored.
     */
    fun readout(exposureChanged: Boolean, face: FaceResult): String? {
        if (exposureChanged) return null
        val r = face.readout ?: return null
        val all = FaceReadout.POINTS.size
        val head = "Detector: sideways ${degrees(r.yaw)}, up or down ${degrees(r.pitch)}, tilted ${degrees(r.roll)}, ${r.widthPx} px wide."
        val points = if (r.missing.isEmpty()) " Points: all $all." else " Points: ${all - r.missing.size} of $all, not the ${r.missing.joinToString(", the ")}."
        // Said only of a face that was compared. One that is too dark was cut out too, and nothing is said of it.
        val cut = if (face is FaceResult.Found && r.byBox) " Cut out by its box, not laid out by its points." else ""
        val eyes = when (r.leftEyeOnLeft) {
            true -> " Left eye on the left of the detector's picture."
            false -> " Left eye on the right of the detector's picture."
            null -> ""
        }
        return head + points + cut + eyes
    }

    /**
     * Whole degrees with their sign, and a question mark for an angle that is not a number.
     * In the same digits whatever the phone's language, like the width beside it.
     */
    private fun degrees(angle: Float): String {
        if (angle.isNaN()) return "?"
        val whole = Math.round(angle)
        return if (whole < 0) "$whole°" else "+$whole°"
    }

    /** The Test screen's line for the activity log: the [verdict], and the [readout] if there is one. */
    fun logLine(verdict: String, readout: String?): String = "Test: $verdict" + (readout?.let { ". $it" } ?: "")

    fun adjusting(light: Float): String = "Adjusting to the light (light %.0f)".format(light)

    /** Under the verdict, so that one picture is not taken for a whole check. The number is [CheckFrames.MAX_FACE_FRAMES]. */
    const val ONE_PICTURE = "This is one picture. A background check looks at up to three and needs one of them to be recognized."
}

/**
 * Over one visit to the Test screen: how many faces were compared, and how many of them the
 * engine cut out by their box for want of the five points, by how far they were turned to the
 * side. The log gets one picture every few seconds. This counts them all. Plain Kotlin.
 */
internal class ReadoutTally {
    private val compared = IntArray(UP_TO.size + 1)
    private val byBox = IntArray(UP_TO.size + 1)

    /**
     * Counts the face of a picture, if it was compared. A picture that made the camera change
     * its exposure is not counted, as the Test screen does not judge it.
     */
    @Synchronized
    fun add(exposureChanged: Boolean, face: FaceResult) {
        if (exposureChanged || face !is FaceResult.Found) return
        val r = face.readout ?: return
        val turned = abs(r.yaw)
        // A turn that is not a number goes with the furthest.
        val i = UP_TO.indexOfFirst { turned <= it }.let { if (it < 0) UP_TO.size else it }
        compared[i]++
        if (r.byBox) byBox[i]++
    }

    /** The line for the log when the visit ends, or null when no face was compared in it. */
    @Synchronized
    fun summary(): String? {
        if (compared.sum() == 0) return null
        val parts = compared.indices.map { i ->
            "${byBox[i]} of ${compared[i]} " + when (i) {
                0 -> "up to ${UP_TO[0]}°"
                UP_TO.size -> "over ${UP_TO[i - 1]}°"
                else -> "from ${UP_TO[i - 1]}° to ${UP_TO[i]}°"
            }
        }
        return "Compared faces cut out by their box, by turn to the side: ${parts.joinToString(", ")}."
    }

    companion object {
        /**
         * The turns to the side, in degrees, that the count is kept by. Google's table of what the
         * detector can find changes at 12. The engine compares faces turned up to 35.
         */
        val UP_TO = listOf(12, 24)
    }
}
