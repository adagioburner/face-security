package io.github.adagioburner.facesecurity

/**
 * How strictly a face is judged: the score it needs to count as the owner's, which depends on
 * the brightness of the picture it was found in. The checks and the Test screen both judge with
 * this, so the Test screen holds a picture to what a check would hold it to. Plain Kotlin.
 *
 * @param normal the score a face needs.
 * @param dim the score it needs in a very dim picture. Used only if it is lower than [normal].
 */
internal class Strictness(private val normal: Float, dim: Float) {

    // Very dim pictures are grainy and score lower even for the owner, so they get their own strictness.
    private val dim = minOf(dim, normal)

    /**
     * Judges a face that scored [score] in a picture of brightness [light] (0-255). A picture
     * whose brightness is not known is held to the normal strictness, which is never the weaker one.
     */
    fun judge(score: Float, light: Float?): Judged {
        val veryDim = light != null && light < GuardPolicy.DIM_CUTOFF
        return Judged(score, needed = if (veryDim) dim else normal, veryDim = veryDim)
    }
}

/**
 * A face that was scored, and what it was held to: the score it [needed], and whether its
 * picture was [veryDim], so that the strictness for dim light applied.
 */
internal data class Judged(val score: Float, val needed: Float, val veryDim: Boolean) {
    /** Whether the face counts as the owner's. A score exactly at the strictness does, and one that is not a number does not. */
    val isOwner: Boolean get() = score >= needed
}
