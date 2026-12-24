package io.github.adagioburner.facesecurity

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

    fun adjusting(light: Float): String = "Adjusting to the light (light %.0f)".format(light)

    /** Under the verdict, so that one picture is not taken for a whole check. The number is [CheckFrames.MAX_FACE_FRAMES]. */
    const val ONE_PICTURE = "This is one picture. A background check looks at up to three and needs one of them to be recognized."
}
