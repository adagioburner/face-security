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

    /**
     * After an unlock the app locks nothing for this long. Whoever just unlocked knew the PIN, and
     * if the app ever locks wrongly again and again, this is the time to open it and turn it off.
     */
    const val UNLOCK_GRACE_MS = 10_000L

    /** How soon a check comes when there is a reason to look early, like a changed setting. */
    const val RESUME_CHECK_MS = 3000L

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
        /**
         * Brightness at the previous check. Null if the camera has not looked since the last fresh
         * start, or since the screen was off for a long time, or if that check had no picture.
         */
        val prevLight: Float? = null,
        /** The wait that was chosen last. A row of matches stretches it. */
        val delayMs: Long,
        /**
         * When the next check is due, on the clock of the `nowMs` that callers pass in. Kept as a
         * time and not as a wait, so that nothing that happens in between (the screen going off
         * and on, a settings change) can push the check back by starting the wait again.
         */
        val dueAtMs: Long,
    )

    /** Why checks are paused. */
    data class Pause(
        val reason: String,
        /** One of the app's own camera screens has the camera. */
        val appCamera: Boolean = false,
    )

    /**
     * Everything the guard's loop remembers from one pass to the next. A fresh start replaces
     * [state]. The rest outlives it.
     */
    data class Session(
        val state: State,
        /** When the phone was last unlocked for real, on the clock of `nowMs`. Null before the first unlock this service saw. */
        val unlockedAtMs: Long? = null,
        /** Why checks are paused, or null while they run. */
        val pause: Pause? = null,
        /** During this pause the phone went out of use and came back with no unlock. */
        val awayWhilePaused: Boolean = false,
    )

    /** The session after something happened, and the lines for the activity log. */
    data class Turn(val session: Session, val log: List<String> = emptyList())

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

    /** A fresh start: nothing counted, nothing seen, and the first check [waitMs] from now. */
    fun start(nowMs: Long, waitMs: Long): State = State(delayMs = waitMs, dueAtMs = nowMs + waitMs)

    /** Brings the next check forward to [RESUME_CHECK_MS] from now. Never pushes it back. */
    fun checkSoon(state: State, nowMs: Long): State = state.copy(
        delayMs = minOf(state.delayMs, RESUME_CHECK_MS),
        dueAtMs = minOf(state.dueAtMs, nowMs + RESUME_CHECK_MS),
    )

    /**
     * Where the guard stands when checks resume after a pause (trusted Wi-Fi, trusted earphones,
     * one of the app's camera screens). Always a fresh start. [hurry] brings the first check
     * forward. There is none after the app's own camera screens: whoever used them got past the
     * app's lock.
     */
    fun afterPause(nowMs: Long, intervalMs: Long, hurry: Boolean): State =
        start(nowMs, if (hurry) minOf(intervalMs, RESUME_CHECK_MS) else intervalMs)

    /** The camera was left off in the dark: try again a full interval from now. */
    fun afterDarkSkip(state: State, nowMs: Long, intervalMs: Long): State =
        state.copy(delayMs = intervalMs, dueAtMs = nowMs + intervalMs)

    /** Where the guard stands when the phone is in use again after the screen was off or locked. */
    fun backInUse(state: State, back: UnlockTracker.Return, nowMs: Long, intervalMs: Long): State = when (back) {
        // Somebody proved who they are: start afresh, with a full interval before the first check.
        UnlockTracker.Return.Unlocked -> start(nowMs, intervalMs)
        // Nobody proved anything. Keep what was counted and seen, and look soon. A check that was
        // due sooner, or already overdue, stays where it was.
        UnlockTracker.Return.ShortBreak -> checkSoon(state, nowMs)
        // The same, except that the light of the last check says nothing about now. The counts
        // stay. If time cleared them, leaving the screen off for a minute would be a way to
        // clear them.
        UnlockTracker.Return.LongBreak -> checkSoon(state, nowMs).copy(prevLight = null)
    }

    /** The session of a service that has just started. */
    fun begin(nowMs: Long, intervalMs: Long): Session = Session(start(nowMs, intervalMs))

    /**
     * The phone is in use again, and [verdict] says what happened while it was not. Only a real
     * unlock gives a fresh start and the time without locks. [noticedBy] is for the log.
     */
    fun backInUse(session: Session, verdict: UnlockTracker.Verdict, noticedBy: String, nowMs: Long, intervalMs: Long): Turn {
        val state = backInUse(session.state, verdict.back, nowMs, intervalMs)
        val seen = "${verdict.evidence}, away ${verdict.awayMs / 1000} s (noticed by $noticedBy)"
        return if (verdict.back == UnlockTracker.Return.Unlocked) {
            Turn(
                session.copy(state = state, unlockedAtMs = nowMs, awayWhilePaused = false),
                listOf("Unlocked: $seen"),
            )
        } else {
            // Nobody proved who they are, so whoever is there now may not be whoever paused the checks.
            Turn(
                session.copy(state = state, awayWhilePaused = session.awayWhilePaused || session.pause != null),
                listOf("Back in use, no unlock seen: $seen"),
            )
        }
    }

    /**
     * Checks are paused for [pause] right now, or run if it is null. To be asked on every pass of
     * the loop while the phone is in use.
     *
     * A pause is a fresh start. When it ends, the first check comes soon instead of a full
     * interval later. After one of the app's own camera screens there is no such hurry: whoever
     * used it got past the app's lock. That holds only while the phone stayed in use. A screen
     * that went off closed the camera screen, and whoever turned it on again has proved nothing.
     */
    fun pauseIs(session: Session, pause: Pause?, nowMs: Long, intervalMs: Long): Turn {
        val log = mutableListOf<String>()
        var s = session
        if (pause != s.pause) {
            log += if (pause != null) "Paused: ${pause.reason}" else "Resumed checks"
            if (pause == null) {
                val hurry = s.pause?.appCamera != true || s.awayWhilePaused
                s = s.copy(state = afterPause(nowMs, intervalMs, hurry))
            }
            s = s.copy(pause = pause, awayWhilePaused = false)
        }
        if (pause != null) s = s.copy(state = start(nowMs, intervalMs))
        return Turn(s, log)
    }

    /** How much of the time after an unlock is left, [sinceUnlockMs] after it. 0 when a lock may happen. */
    fun graceLeftMs(sinceUnlockMs: Long): Long = (UNLOCK_GRACE_MS - sinceUnlockMs).coerceIn(0, UNLOCK_GRACE_MS)

    /** How much is left of the time after the session's last unlock. */
    fun graceLeftMs(session: Session, nowMs: Long): Long = session.unlockedAtMs?.let { graceLeftMs(nowMs - it) } ?: 0

    /**
     * The step after a check that found [outcome] in a picture of brightness [light] (null if no
     * picture was looked at). The next check is due when its wait is over, counted from [nowMs].
     */
    fun afterCheck(state: State, outcome: CheckOutcome, light: Float?, settings: Settings, nowMs: Long): Step {
        val step = usualStep(state, outcome, light, settings)
        return step.copy(state = step.state.copy(dueAtMs = nowMs + step.state.delayMs))
    }

    /** What [outcome] means for the counts, the wait and the lock. */
    private fun usualStep(state: State, outcome: CheckOutcome, light: Float?, settings: Settings): Step {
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
