package io.github.adagioburner.facesecurity

/** What one look through the camera found. */
internal sealed interface CheckOutcome {
    data class Match(val score: Float) : CheckOutcome
    data class Mismatch(val score: Float) : CheckOutcome

    /** No face, or a face that couldn't be judged. */
    data class NoFace(val reason: String) : CheckOutcome

    /** The check could not look at all. */
    data class Skipped(val reason: String) : CheckOutcome

    /** One of the app's camera screens had the camera or took it, so the check says nothing. */
    data object Interrupted : CheckOutcome
}

/**
 * The guard's rules: what the result of a check means for the counts, the next check and the lock.
 * Plain Kotlin with no Android classes, so unit tests can cover every rule.
 *
 * Light levels are the brightness of the camera picture, 0-255, unless they are called lux.
 */
internal object GuardPolicy {
    const val LIGHT_NORMAL = 50f // brightness considered normal light
    const val LIGHT_DARK = 25f // brightness considered dark
    const val LIGHT_DROP_RATIO = 2.5f // "sudden darkness" must be at least this many times darker
    const val LIGHT_LOW = 40f // below this, "no face" isn't counted toward the no-face lock
    const val DIM_CUTOFF = 25f // below this light level, the dim-light strictness applies
    const val DARK_LUX = 3f // ambient light below this: too dark to bother with the camera

    /** The reason FaceEngine gives when the face itself is too dark to judge. */
    const val TOO_DARK = "too dark"

    /** The owner's settings that the rules depend on. */
    data class Settings(
        val intervalMs: Long,
        val retryMs: Long,
        val missesToLock: Int,
        /** 0 means never lock for seeing no face. */
        val noFaceToLock: Int,
        val lockOnSuddenDark: Boolean,
    )

    /** What the guard remembers from one check to the next while the phone stays in use. */
    data class State(
        /** Checks in a row that saw someone else. */
        val misses: Int = 0,
        /** Checks in a row with no face, in usable light. */
        val noFaces: Int = 0,
        /** Brightness at the previous check, or null if there was none since the phone was unlocked. */
        val prevLight: Float? = null,
        /** Wait before the next check. */
        val delayMs: Long,
    )

    enum class Counter { Matches, Misses, NoFace, Skipped }

    /** What to do after a check. */
    data class Step(
        val state: State,
        /** The line for the activity log. */
        val log: String,
        /** The statistic to add one to, if any. */
        val counter: Counter? = null,
        /** The score to show as the last one, if the check produced one that counts. */
        val score: Float? = null,
        /** Why the phone must be locked now, or null. */
        val lock: String? = null,
    )

    /** A drop from normal light to near darkness between two checks. */
    fun suddenDark(before: Float?, now: Float?): Boolean =
        before != null && now != null && before >= LIGHT_NORMAL && now <= LIGHT_DARK && now * LIGHT_DROP_RATIO <= before

    /**
     * Whether to leave the camera off because the light sensor says it is very dark (for example
     * reading in bed at night): the camera couldn't judge a face anyway. Not when the previous
     * check was in normal light, because a sudden drop into darkness (pocket, purse) must still be
     * checked and can lock.
     */
    fun skipCameraInDark(enabled: Boolean, lux: Float?, prevLight: Float?): Boolean =
        enabled && lux != null && lux < DARK_LUX && (prevLight == null || prevLight < LIGHT_NORMAL)

    /**
     * The step after a check that found [outcome] in a picture of brightness [light] (null if no
     * picture was looked at).
     */
    fun afterCheck(state: State, outcome: CheckOutcome, light: Float?, settings: Settings): Step {
        val n = settings.intervalMs
        if (outcome is CheckOutcome.Interrupted) {
            // What the check saw, if anything, is incomplete and counts for nothing. The next check
            // waits a full interval, as after any visit to the app's camera screens.
            return Step(state.copy(delayMs = n), "Check interrupted: the app is using the camera")
        }
        var s = state
        if (outcome !is CheckOutcome.Skipped) {
            val before = state.prevLight
            s = s.copy(prevLight = light)
            // Sudden darkness: normal light at the previous check, near-dark now, the phone stayed
            // unlocked in between, and the face wasn't confirmed. Lock right away.
            if (settings.lockOnSuddenDark && outcome !is CheckOutcome.Match && suddenDark(before, light)) {
                return Step(
                    state = s.copy(misses = 0, delayMs = n),
                    log = "Sudden darkness (light %.0f → %.0f), face not confirmed".format(before, light),
                    counter = if (outcome is CheckOutcome.NoFace) Counter.NoFace else null,
                    lock = "sudden darkness",
                )
            }
        }
        val shownLight = light ?: -1f
        val dim = if (light != null && light < DIM_CUTOFF) ", dim" else ""
        return when (outcome) {
            is CheckOutcome.Match -> Step(
                // Each match in a row stretches the wait, up to twice the interval.
                state = s.copy(misses = 0, noFaces = 0, delayMs = if (s.delayMs < n) n else minOf((s.delayMs * 1.5).toLong(), 2 * n)),
                log = "You (score %.2f, light %.0f%s)".format(outcome.score, shownLight, dim),
                counter = Counter.Matches,
                score = outcome.score,
            )
            is CheckOutcome.Mismatch -> {
                val misses = s.misses + 1
                val lock = misses >= settings.missesToLock
                Step(
                    state = s.copy(misses = if (lock) 0 else misses, noFaces = 0, delayMs = settings.retryMs),
                    log = "Not you (score %.2f, light %.0f%s), %d/%d".format(outcome.score, shownLight, dim, misses, settings.missesToLock),
                    counter = Counter.Misses,
                    score = outcome.score,
                    lock = if (lock) "unrecognized face" else null,
                )
            }
            is CheckOutcome.NoFace -> {
                // Low light is the one innocent reason for not seeing a face, so it doesn't count
                // (and doesn't reset the count either).
                val lowLight = outcome.reason == TOO_DARK || shownLight < LIGHT_LOW
                val k = settings.noFaceToLock
                if (lowLight || k == 0) {
                    Step(
                        state = s.copy(delayMs = n),
                        log = "No face (%s, light %.0f)%s".format(outcome.reason, shownLight, if (lowLight && k > 0) ", low light, not counted" else ""),
                        counter = Counter.NoFace,
                    )
                } else {
                    val noFaces = s.noFaces + 1
                    val lock = noFaces >= k
                    Step(
                        state = s.copy(noFaces = if (lock) 0 else noFaces, delayMs = n),
                        log = "No face (%s, light %.0f), %d/%d".format(outcome.reason, shownLight, noFaces, k),
                        counter = Counter.NoFace,
                        lock = if (lock) "no face seen $k times" else null,
                    )
                }
            }
            is CheckOutcome.Skipped -> Step(s.copy(delayMs = n), "Skipped (${outcome.reason})", Counter.Skipped)
            is CheckOutcome.Interrupted -> error("handled above")
        }
    }
}
