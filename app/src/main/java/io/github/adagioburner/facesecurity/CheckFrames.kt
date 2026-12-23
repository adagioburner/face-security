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
 * @param threshold the score a face needs to count as the owner's.
 * @param dimThreshold the score it needs in a very dim picture. Used only if it is lower than [threshold].
 */
internal class CheckFrames(private val threshold: Float, dimThreshold: Float) {

    /** What one frame showed. */
    sealed interface Seen {
        /** A face, and how well it matches the registered one. */
        data class Face(val score: Float) : Seen

        /** No face, or one that couldn't be judged. */
        data class NoFace(val reason: String) : Seen

        /** Something went wrong with the frame, so it says nothing about who is there. */
        data class Failed(val reason: String) : Seen
    }

    // Very dim pictures are grainy and score lower even for the owner, so they get their own strictness.
    private val dimThreshold = minOf(dimThreshold, threshold)

    /** Frames looked at so far, also those that only measured the light. */
    private var frames = 0
    private var lastLight: Float? = null

    /** The best score of the faces seen so far, or null if no frame showed one. */
    private var best: Float? = null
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
        return true
    }

    /** The brightness of the frame, which is measured before anything else is done with it. */
    @Synchronized
    fun measured(brightness: Float) {
        lastLight = brightness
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
     */
    @Synchronized
    fun saw(tMs: Long, seen: Seen): Boolean {
        // A check that has seen enough stays that way.
        if (done) return true
        val timeUp = tMs > lookUntilMs
        when (seen) {
            is Seen.Face -> {
                if (best.let { it == null || seen.score > it }) best = seen.score
                faces++
                done = seen.score >= thresholdFor(lastLight) || faces >= MAX_FACE_FRAMES || timeUp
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
     * What the frames so far add up to, with the brightness of the last one that was measured.
     * Asked when the check has seen enough, and also when it ran out of time before that. Both
     * are read in one go, so they cannot come from different moments.
     *
     * A face that was scored decides. Without one, a frame that failed makes the check a failed
     * one, whatever the other frames showed: a face engine that breaks on faces still answers
     * "no face" for the frames without one, and that must not hide the failure. A check that got
     * frames and judged none of them has failed as well, and has no reading to go by.
     */
    @Synchronized
    fun result(): Looked {
        val score = best
        val failure = lastFailure
        val reason = lastNoFace
        return when {
            score != null -> Looked(if (score >= thresholdFor(lastLight)) CheckOutcome.Match(score) else CheckOutcome.Mismatch(score), lastLight)
            failure != null -> Looked(CheckOutcome.Failed(failure), lastLight)
            reason != null -> Looked(CheckOutcome.NoFace(reason), lastLight)
            frames == 0 -> Looked.NO_FRAME
            else -> Looked.NOT_JUDGED
        }
    }

    private fun thresholdFor(light: Float?) = if (light != null && light < GuardPolicy.DIM_CUTOFF) dimThreshold else threshold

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
