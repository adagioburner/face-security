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

    /**
     * While a lock is put off, a check comes when the time after the unlock ends, if none is due
     * before. But no sooner than this after the last one.
     */
    const val PUT_OFF_MIN_MS = 1000L

    /** Added to the log line of a check whose lock fell into the time after an unlock. */
    const val PUT_OFF = ", lock put off: the phone was unlocked just now"

    /** Added to the log line of a check that locks only because an earlier lock was put off. */
    const val OWED = ", locking: a lock was put off and you were not seen since"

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
        /**
         * Why the phone is to be locked once the time after an unlock is over, or null. A lock that
         * falls into that time is put off, not dropped. A check that sees the owner cancels it,
         * and so does a fresh start: a real unlock, or a pause.
         */
        val owedLock: String? = null,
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
     * Earphones that were lost in the time after an unlock. Their lock waits for that time to end.
     *
     * @param unlockedAtMs the unlock whose time is waited out. It also tells this wait from a later one.
     * @param lost the address and the name of each pair that was lost.
     */
    data class EarphoneWait(val unlockedAtMs: Long, val lost: Map<String, String>)

    /** Call [earphoneWaitOver] in [inMs], for the wait that belongs to the unlock at [unlockedAtMs]. */
    data class EarphoneTimer(val inMs: Long, val unlockedAtMs: Long)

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
        /** A lock for lost earphones that waits for the time after the last unlock to end. The next unlock ends the wait. */
        val earphoneWait: EarphoneWait? = null,
    )

    /** The session after something happened, and the lines for the activity log. */
    data class Turn(val session: Session, val log: List<String> = emptyList())

    /** What to do about earphones that disconnected. */
    data class EarphoneStep(
        val session: Session,
        val log: String? = null,
        /** Why the phone must be locked now, or null. */
        val lock: String? = null,
        /** A timer to start, or null. */
        val timer: EarphoneTimer? = null,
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
     * reading in bed at night): the camera couldn't judge a face anyway.
     *
     * Only when the camera itself saw less than normal light the last time it got a picture. The
     * sensor's word is not taken without that, since a finger covers it. So the camera looks at
     * the first check after an unlock, after a pause and after a long time with the screen off,
     * and again after a check that ended without a picture. And after a look in normal light a
     * drop into darkness (pocket, purse) is looked at and can lock.
     * And not while a lock is owed, because only a look can settle that.
     */
    fun skipCameraInDark(enabled: Boolean, lux: Float?, state: State): Boolean =
        enabled && lux != null && lux < DARK_LUX && state.owedLock == null &&
            state.prevLight != null && state.prevLight < LIGHT_NORMAL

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
                session.copy(state = state, unlockedAtMs = nowMs, awayWhilePaused = false, earphoneWait = null),
                listOfNotNull(
                    "Unlocked: $seen",
                    droppedLock(session.state, "the phone was unlocked"),
                    session.earphoneWait?.let { notLocked(it, "the phone was unlocked again since") },
                ),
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
        if (pause != null) {
            droppedLock(s.state, "checks are paused")?.let { log += it }
            s = s.copy(state = start(nowMs, intervalMs))
        }
        return Turn(s, log)
    }

    /** The log line for a fresh start that drops a lock that was put off, or null if none was. */
    private fun droppedLock(state: State, why: String): String? =
        state.owedLock?.let { "The lock that was put off ($it) is dropped: $why" }

    /** How much of the time after an unlock is left, [sinceUnlockMs] after it. 0 when a lock may happen. */
    fun graceLeftMs(sinceUnlockMs: Long): Long = (UNLOCK_GRACE_MS - sinceUnlockMs).coerceIn(0, UNLOCK_GRACE_MS)

    /** How much is left of the time after the session's last unlock. */
    fun graceLeftMs(session: Session, nowMs: Long): Long = session.unlockedAtMs?.let { graceLeftMs(nowMs - it) } ?: 0

    /** [afterCheck] for a session, which knows when the phone was last unlocked. */
    fun afterCheck(session: Session, outcome: CheckOutcome, light: Float?, settings: Settings, nowMs: Long): Step =
        afterCheck(session.state, outcome, light, settings, nowMs, graceLeftMs(session, nowMs))

    /**
     * Bluetooth earphones disconnected while the phone is in use and the earphone lock applies.
     * Outside the time after an unlock the phone is locked at once. Inside it the lock waits for
     * that time to end, and [earphoneWaitOver] then says whether it still happens.
     *
     * @param lost the address and the name of each pair that was lost.
     * @param lostAtMs when they went. That is a little before now, because a loss is only
     *   reported once it has lasted a moment.
     */
    fun earphonesLost(session: Session, lost: Map<String, String>, lostAtMs: Long, nowMs: Long): EarphoneStep {
        val why = disconnected(lost.values)
        val unlockedAt = session.unlockedAtMs
        val left = graceLeftMs(session, nowMs)
        val waiting = session.earphoneWait
        return when {
            // They went before the last unlock the guard knows of, and whoever unlocked the
            // phone proved who they are. An unlock ends a waiting earphone lock for the same reason.
            unlockedAt != null && lostAtMs < unlockedAt -> EarphoneStep(
                session,
                log = "Did not lock ($why): that was before the phone was unlocked",
            )
            // Locks may happen. This comes before the next case: a lock that still waits, because
            // its timer stood still while the phone slept, must not hold this one up.
            unlockedAt == null || left == 0L -> EarphoneStep(lockedForEarphones(session), lock = why)
            // One lock waits for all of them.
            waiting != null -> EarphoneStep(
                session.copy(earphoneWait = waiting.copy(lost = waiting.lost + lost)),
                log = "Earphones lost ($why): a lock for earphones is waiting already",
            )
            else -> EarphoneStep(
                session.copy(earphoneWait = EarphoneWait(unlockedAt, lost)),
                log = "Will lock ($why) in ${(left + 999) / 1000} s: the phone was unlocked just now",
                timer = EarphoneTimer(left, unlockedAt),
            )
        }
    }

    /**
     * The timer of the earphone wait for the unlock at [unlockedAtMs] has run out. The phone is
     * locked now unless something has changed, and the log says what. If the time after that
     * unlock is not over yet, nothing happens and the answer holds a timer for the rest of it.
     *
     * @param lockedAlready the phone is locked and asks for the PIN or a fingerprint. A screen that
     *   is merely off does not count: Android may be keeping the phone unlocked behind it.
     * @param connected the addresses of the Bluetooth earphones that are connected now.
     */
    fun earphoneWaitOver(
        session: Session,
        unlockedAtMs: Long,
        nowMs: Long,
        settingOn: Boolean,
        onTrustedWifi: Boolean,
        lockedAlready: Boolean,
        connected: Set<String>,
    ): EarphoneStep {
        // Nothing to do if that wait is gone: a lock or an unlock ended it. A wait that began
        // after a later unlock has a timer of its own.
        val waiting = session.earphoneWait?.takeIf { it.unlockedAtMs == unlockedAtMs } ?: return EarphoneStep(session)
        // No lock inside the time after the unlock, whatever the timer did: if it ran out early,
        // wait for the rest.
        val left = graceLeftMs(nowMs - unlockedAtMs)
        if (left > 0) return EarphoneStep(session, timer = EarphoneTimer(left, unlockedAtMs))
        // Earphones that report no address cannot be told apart, so they never count as back.
        val missing = waiting.lost.filterKeys { it.isEmpty() || it !in connected }.values
        val calledOff = when {
            lockedAlready -> "the phone is locked already"
            !settingOn -> "the setting was switched off"
            onTrustedWifi -> "on trusted Wi-Fi"
            missing.isEmpty() -> "they are connected again"
            else -> null
        }
        return if (calledOff == null) {
            EarphoneStep(lockedForEarphones(session), lock = disconnected(missing))
        } else {
            EarphoneStep(session.copy(earphoneWait = null), log = notLocked(waiting, calledOff))
        }
    }

    private fun disconnected(names: Collection<String>) = names.joinToString(" and ") + " disconnected"

    /** The log line for an earphone lock that waited and does not happen. */
    private fun notLocked(waiting: EarphoneWait, why: String) = "Did not lock (${disconnected(waiting.lost.values)}): $why"

    /**
     * The session once the phone is locked for lost earphones. No earphone lock waits any more.
     * And no lock is owed after a check: the phone is locked, and a second lock a moment later
     * would only darken the screen under the owner's fingers.
     */
    private fun lockedForEarphones(session: Session) =
        session.copy(earphoneWait = null, state = session.state.copy(owedLock = null))

    /**
     * The step after a check that found [outcome] in a picture of brightness [light] (null if no
     * picture was looked at).
     *
     * @param graceLeftMs how much is left of the time after an unlock in which the app locks
     *   nothing ([graceLeftMs]). A lock that is due in that time is put off: it stays owed, and
     *   the first check after that time locks unless it sees the owner. Until then checks go on
     *   as usual, with one when the time ends if none is due before.
     */
    fun afterCheck(state: State, outcome: CheckOutcome, light: Float?, settings: Settings, nowMs: Long, graceLeftMs: Long): Step {
        val usual = usualStep(state, outcome, light, settings)
        // A lock that was put off is still owed unless this check saw the owner. A check that
        // could not look settles nothing either way, and neither does one that ended without a
        // picture, which is a failure and not an empty room.
        val looked = outcome is CheckOutcome.Mismatch || (outcome is CheckOutcome.NoFace && light != null)
        val owed = usual.lock ?: state.owedLock.takeIf { looked }
        // With a lock owed, the next check does not wait past the end of the time after the unlock.
        // It is never later than the check the usual rules would run, so putting a lock off does
        // not make it come later than it used to.
        fun byTheEnd(waitMs: Long) = if (graceLeftMs > 0) minOf(waitMs, maxOf(graceLeftMs, PUT_OFF_MIN_MS)) else waitMs
        val step = when {
            outcome is CheckOutcome.Match -> usual.copy(state = usual.state.copy(owedLock = null))
            owed == null ->
                if (state.owedLock == null) usual
                else usual.copy(state = usual.state.copy(delayMs = byTheEnd(minOf(usual.state.delayMs, settings.retryMs))))
            graceLeftMs > 0 -> usual.copy(
                state = usual.state.copy(owedLock = owed, delayMs = byTheEnd(usual.state.delayMs)),
                log = usual.log + PUT_OFF,
                lock = null,
            )
            // Locks may happen. One that is due now goes ahead as usual.
            usual.lock != null -> usual.copy(state = usual.state.copy(owedLock = null))
            // Otherwise this check, which did not see the owner, pays the lock that was put off.
            else -> usual.copy(
                state = usual.state.copy(misses = 0, noFaces = 0, owedLock = null),
                log = usual.log + OWED,
                lock = owed,
            )
        }
        return step.copy(state = step.state.copy(dueAtMs = nowMs + step.state.delayMs))
    }

    /** The rules without the time after an unlock: what [outcome] means for the counts, the wait and the lock. */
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
