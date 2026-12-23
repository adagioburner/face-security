package io.github.adagioburner.facesecurity

/**
 * The camera frames of one check: which of them to look at, when the check has seen enough, and
 * what they add up to. Plain Kotlin, so these rules can be tested without a camera.
 *
 * The camera thread reports the frames one after the other. For each frame it calls [begin], and
 * if that says yes, [measured] and then either [exposureChanged] or [saw], with the time it gave
 * to [begin]. The guard asks for the [result] from the main thread, so every function takes the
 * lock.
 *
 * Each face is judged in the light of its own frame, by [Strictness], as on the Test screen.
 *
 * @param threshold the score a face needs to count as the owner's.
 * @param dimThreshold the score it needs in a very dim picture. Used only if it is lower than [threshold].
 */
internal class CheckFrames(threshold: Float, dimThreshold: Float) {

    /** What one frame showed. */
    sealed interface Seen {
        /** A face, and how well it matches the registered one. */
        data class Face(val score: Float) : Seen

        /** No face, or one that couldn't be judged. */
        data class NoFace(val reason: String) : Seen

        /** Something went wrong with the frame, so it says nothing about who is there. */
        data class Failed(val reason: String) : Seen
    }

    private val strictness = Strictness(threshold, dimThreshold)

    /** Frames looked at so far, also those that only measured the light. */
    private var frames = 0

    /** The brightness of the frame that is being looked at, once it is measured. A face is judged by it. */
    private var frameLight: Float? = null

    /**
     * The brightness of the last frame that was both measured and judged. It goes with the
     * [result]. The brightness of a frame that was not judged is not kept: one that only made
     * the camera change its exposure was measured before that change, and one that is still
     * being read when the check is asked has shown nothing yet. A frame that went wrong before
     * it was measured was judged, as a failure, and leaves the light as it was.
     */
    private var light: Float? = null

    /** The face that counts as the owner's, or null if no frame showed one. It ends the check. */
    private var owner: Judged? = null

    /** Of the faces that do not count as the owner's, the one with the best score. */
    private var best: Judged? = null
    private var faces = 0
    private var lastNoFace: String? = null
    private var lastFailure: String? = null
    private var settleUntilMs = 0L
    private var lookUntilMs = WARMUP_MS + LOOK_MS
    private var done = false

    /**
     * Whether to look at a frame that arrives [tMs] after the check began, and counts it if so.
     * Not during the warm-up, not while the camera settles after a change of exposure, and not
     * once the check has seen enough.
     */
    @Synchronized
    fun begin(tMs: Long): Boolean {
        if (done || tMs < WARMUP_MS || tMs < settleUntilMs) return false
        frames++
        frameLight = null
        return true
    }

    /** The brightness of the frame, which is measured before anything else is done with it. */
    @Synchronized
    fun measured(brightness: Float) {
        frameLight = brightness
    }

    /**
     * The frame that began at [tMs] made the camera change its exposure, and says nothing more.
     * The camera gets time to settle, and the check looks a bit longer.
     */
    @Synchronized
    fun exposureChanged(tMs: Long) {
        settleUntilMs = tMs + SETTLE_MS
        lookUntilMs = maxOf(lookUntilMs, tMs + SETTLE_MS + LOOK_AFTER_SETTLE_MS)
    }

    /**
     * What the frame that began at [tMs] showed. Returns true when the check has seen enough.
     *
     * A face that matches ends the check at once. Otherwise the check looks at a few more frames
     * and keeps the best score, so one bad frame doesn't count as "not you". The time for looking
     * is not a clock that ends the check: it ends at the first frame that began after that time.
     *
     * A face is judged here, in the light of this frame, and that verdict stands: no later frame
     * changes what the face was held to. A face in a frame that was not measured is held to the
     * normal strictness, not to the light of a frame before it.
     */
    @Synchronized
    fun saw(tMs: Long, seen: Seen): Boolean {
        // A check that has seen enough stays that way.
        if (done) return true
        val timeUp = tMs > lookUntilMs
        // The frame is judged now, so the check goes by its light. One that went wrong before
        // it was measured leaves the light as it was.
        frameLight?.let { light = it }
        when (seen) {
            is Seen.Face -> {
                val judged = strictness.judge(seen.score, frameLight)
                if (judged.isOwner) owner = judged
                // The best score counts. One that is a number counts before one that is not.
                else if (best.let { it == null || it.score.isNaN() || judged.score > it.score }) best = judged
                faces++
                done = judged.isOwner || faces >= MAX_FACE_FRAMES || timeUp
            }
            is Seen.NoFace -> {
                lastNoFace = seen.reason
                done = timeUp
            }
            is Seen.Failed -> {
                lastFailure = seen.reason
                done = timeUp
            }
        }
        return done
    }

    /**
     * What the frames so far add up to, with the brightness of the last one that was measured and judged.
     * Asked when the check has seen enough, and also when it ran out of time before that. Both
     * are read in one go, so they cannot come from different moments.
     *
     * A face that was scored decides: the one that counts as the owner's, or else the best of
     * the others. Without one, a frame that failed makes the check a failed
     * one, whatever the other frames showed: a face engine that breaks on faces still answers
     * "no face" for the frames without one, and that must not hide the failure. A check that got
     * frames and judged none of them has failed as well, and has no reading to go by.
     */
    @Synchronized
    fun result(): Looked {
        val owner = owner
        val best = best
        val failure = lastFailure
        val reason = lastNoFace
        return when {
            owner != null -> Looked(CheckOutcome.Match(owner.score, owner.veryDim), light)
            best != null -> Looked(CheckOutcome.Mismatch(best.score, best.veryDim), light)
            failure != null -> Looked(CheckOutcome.Failed(failure), light)
            reason != null -> Looked(CheckOutcome.NoFace(reason), light)
            frames == 0 -> Looked.NO_FRAME
            else -> Looked.NOT_JUDGED
        }
    }

    companion object {
        /** Frames in this time after the check began are not looked at: auto-exposure is still settling. */
        const val WARMUP_MS = 300L

        /** How long the check looks after the warm-up. */
        const val LOOK_MS = 1500L

        /** Frames in this time after a change of exposure are not looked at. */
        const val SETTLE_MS = 700L

        /** How long the check looks, at least, once the camera has settled after a change of exposure. */
        const val LOOK_AFTER_SETTLE_MS = 1000L

        /** Frames with a face to score before deciding "not you". */
        const val MAX_FACE_FRAMES = 3

        /**
         * How long the guard waits for a check to see enough before it asks for the [result] as
         * it stands: a look with one change of exposure early on, and a second and a half more.
         */
        const val GIVE_UP_MS = WARMUP_MS + LOOK_MS + SETTLE_MS + LOOK_AFTER_SETTLE_MS + 1500
    }
}
