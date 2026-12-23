package io.github.adagioburner.facesecurity

/**
 * Works out, when the phone is in use again after the screen was off or the lock screen was up,
 * whether somebody unlocked it in between.
 *
 * Only a real unlock earns a fresh start, because whoever entered the PIN or used the fingerprint
 * is taken to be the owner. A screen that merely went off and on proves nothing. If that counted
 * as an unlock, pressing the power button twice would clear the counts and put off the next check.
 *
 * The guard cannot watch the lock all the time: the phone sleeps, and Android reports some things
 * a moment late. So this class works from looks, taken when a screen event arrives and on a
 * timer, and it says when to look next. It can be wrong both ways. It takes Android's word for an
 * unlock it did not see, unless it saw the lock screen standing open. And once it has seen that,
 * it calls a later unlock "no unlock". The owner then gets no fresh start: an early check, with
 * the counts from before and no time without locks.
 *
 * The phone can come back for a moment and go again before there is a verdict. Then it all counts
 * as one time away.
 *
 * Plain Kotlin with no Android classes. Call it from one thread only.
 *
 * @param appLockShowsMs after the app locks the phone, the guard finds it out of use within this
 *   time: the longest a check can keep the guard from looking, and a little more.
 */
internal class UnlockTracker(private val appLockShowsMs: Long) {

    enum class Return {
        /** The phone was locked and somebody unlocked it. */
        Unlocked,

        /** No unlock was seen and the phone was away for less than [SHORT_BREAK_MS]: carry on as before. */
        ShortBreak,

        /** No unlock was seen, and it was away so long that the light of the last check means nothing now. */
        LongBreak,
    }

    /**
     * What happened while the phone was not in use.
     *
     * @param evidence what the verdict rests on, for the log.
     * @param awayMs how long the phone was not in use.
     */
    data class Verdict(val back: Return, val evidence: String, val awayMs: Long)

    /** When the phone was first found out of use, since the last verdict. */
    private var awaySince: Long? = null

    /** When it was last found out of use after having been in use, or after the last verdict. */
    private var outSince: Long? = null

    /** When it was found in use again, as far as that still stands. The wait for Android's word runs from here. */
    private var inUseSince: Long? = null
    private var lockedByAppAt: Long? = null
    private var sawLocked = false
    private var openSince: Long? = null
    private var openLast = 0L
    private var sawOpenLockScreen = false
    private var sawDismissed = false

    /** What to do after a look at the phone. */
    sealed interface Look {
        /** It is in use again, and this is what happened while it was not. */
        data class Back(val verdict: Verdict) : Look

        /** Look again after this long, or sooner if a screen event comes first. */
        data class Again(val inMs: Long) : Look
    }

    /**
     * One look at the phone while the guard waits for it to be in use again. In use means the
     * screen is on and no lock screen is up. Keep looking, as often as this says, until it
     * answers [Look.Back].
     *
     * @param credentialsRequired Android says the phone is locked and wants the PIN, pattern,
     *   password, fingerprint or face (`KeyguardManager.isDeviceLocked`).
     */
    fun look(nowMs: Long, screenOn: Boolean, lockScreenShowing: Boolean, credentialsRequired: Boolean): Look {
        if (!screenOn || lockScreenShowing) return Look.Again(notInUse(nowMs, screenOn, lockScreenShowing, credentialsRequired))
        inUse(nowMs)?.let { return Look.Back(it) }
        // Too early to say: come back when the wait for Android's word is over.
        val backAt = inUseSince ?: nowMs
        return Look.Again((backAt + SETTLE_MS - nowMs).coerceAtLeast(1))
    }

    /**
     * The guard looked and found the phone not in use: the screen is off, or the lock screen is up.
     * Returns how long to wait before the next look, unless a screen event comes first.
     *
     * @param credentialsRequired Android says the phone is locked and wants the PIN, pattern,
     *   password, fingerprint or face (`KeyguardManager.isDeviceLocked`).
     */
    fun notInUse(nowMs: Long, screenOn: Boolean, lockScreenShowing: Boolean, credentialsRequired: Boolean): Long {
        if (awaySince == null) awaySince = nowMs
        val out = outSince ?: nowMs.also { outSince = it }
        // Android's word about a dismissed lock screen is waited for from the moment the phone is
        // in use (see [inUse]). A lock screen that is up now starts that wait over, because a new
        // dismissal can follow.
        if (lockScreenShowing) inUseSince = null
        // How much longer an open lock screen must stand before it is believed, while one is timed.
        var openFor: Long? = null
        when {
            credentialsRequired -> sawLocked = true
            lockScreenShowing -> {
                // A lock screen that asks for nothing: the phone has no PIN, or Android is keeping
                // it unlocked (Smart Lock). One such look is not believed, for two reasons. Right
                // after the screen goes off, Android's "locked" answer can lag behind the lock
                // screen. And while a fingerprint unlock is finishing, the lock screen is still up
                // for a moment but no longer asks for anything. It is believed once it has stood
                // open for [OPEN_FOR_MS], by looks no further apart than [OPEN_GAP_MS]. A longer
                // gap means the phone slept in between, and anything may have happened.
                val since = openSince?.takeIf { nowMs - openLast <= OPEN_GAP_MS } ?: nowMs.also { openSince = it }
                openLast = nowMs
                if (nowMs - since >= OPEN_FOR_MS) sawOpenLockScreen = true else openFor = since + OPEN_FOR_MS - nowMs
            }
            else -> openSince = null
        }
        val usual = when {
            // Nothing more to learn: whatever comes, it was locked.
            sawLocked -> SLOW_LOOK_MS
            // Look often right after the phone stops being in use, when the lock screen may be
            // about to come up, and while somebody is at the lock screen.
            nowMs - out < EARLY_MS || screenOn -> QUICK_LOOK_MS
            // Otherwise seldom. This timer does not wake a sleeping phone, so with the screen off
            // it costs nothing.
            else -> SLOW_LOOK_MS
        }
        // While an open lock screen is being timed, the next look comes at the moment it will have
        // stood open long enough. Every screen event brings a look of its own and starts the
        // timer again, so looks at a fixed pace could land late, and a swipe in that time would
        // pass for an unlock.
        // Never zero: the guard would look again at once, and again.
        return if (openFor != null && !sawLocked && !sawOpenLockScreen) minOf(usual, openFor).coerceAtLeast(1) else usual
    }

    /**
     * Android announced that the lock screen was dismissed (`ACTION_USER_PRESENT`). It tells of an
     * unlock that happened faster than the guard could look, like a fingerprint on a dark screen.
     * Android also sends it for a swipe on a lock screen that asks for nothing, so that case is
     * ruled out by [deviceSecure] (the phone has a PIN, pattern or password) and by what
     * [notInUse] saw.
     *
     * The announcement comes a moment after the lock screen is gone, so it can be late. One that
     * arrives after the verdict, or within [SETTLE_MS] of the phone going out of use again after
     * it, belongs to the time away before and is ignored: no lock screen comes up and is
     * dismissed that fast.
     */
    fun lockScreenDismissed(nowMs: Long, deviceSecure: Boolean) {
        val away = awaySince ?: return
        if (deviceSecure && nowMs - away >= SETTLE_MS) sawDismissed = true
    }

    /**
     * The app locked the phone itself. On a phone with a PIN, Android then asks for it. Whatever
     * the looks show afterwards, the next time the phone is in use counts as an unlock, so that
     * the time without locks always follows the app's own lock. On a phone with no PIN that is
     * true for whoever turns the screen on, but there the app's lock keeps nobody out anyway.
     */
    fun lockedByApp(nowMs: Long) {
        lockedByAppAt = nowMs
    }

    /**
     * The guard looked and found the phone in use. Returns what happened while it was not, or null
     * when it is too early to say. Android announces a dismissed lock screen a moment after the
     * lock screen is gone, so before deciding that nobody unlocked the phone, look again in
     * [SETTLE_MS].
     *
     * If the phone goes out of use again before there is a verdict, the wait starts over the next
     * time, unless it was gone for less than [EARLY_MS]. Through so short a gap the guard was
     * looking quickly and saw no lock screen, and without this exception switching the screen
     * off and on fast enough would keep the guard waiting, and its checks with it.
     */
    fun inUse(nowMs: Long): Verdict? {
        val away = awaySince ?: return Verdict(Return.ShortBreak, NEVER_AWAY, 0)
        outSince?.let { if (nowMs - it >= EARLY_MS) inUseSince = null }
        outSince = null
        // The app's lock counts only if the phone stopped being in use soon after it. Otherwise
        // somebody unlocked it again before the guard looked, and that was not this time.
        val lockedByApp = lockedByAppAt?.let { away - it <= appLockShowsMs } ?: false
        val announced = sawDismissed && !sawOpenLockScreen
        val unlocked = lockedByApp || sawLocked || announced
        val backAt = inUseSince ?: nowMs.also { inUseSince = it }
        // Once the lock screen was seen standing open, Android's word changes nothing: no wait.
        if (!unlocked && !sawOpenLockScreen && nowMs - backAt < SETTLE_MS) return null
        val verdict = Verdict(
            back = when {
                unlocked -> Return.Unlocked
                backAt - away < SHORT_BREAK_MS -> Return.ShortBreak
                else -> Return.LongBreak
            },
            evidence = when {
                sawLocked -> SEEN_LOCKED
                lockedByApp -> APP_LOCKED
                announced -> ANNOUNCED
                sawOpenLockScreen -> STOOD_OPEN
                else -> NOT_SEEN_LOCKED
            },
            awayMs = backAt - away,
        )
        awaySince = null
        inUseSince = null
        lockedByAppAt = null
        sawLocked = false
        openSince = null
        sawOpenLockScreen = false
        sawDismissed = false
        return verdict
    }

    companion object {
        /** A screen that was off for less than this, with no unlock, is the same sitting. */
        const val SHORT_BREAK_MS = 60_000L

        /** How long to wait for Android's word that the lock screen was dismissed. */
        const val SETTLE_MS = 500L

        /** A lock screen that asks for nothing is believed once it has stood open this long. */
        const val OPEN_FOR_MS = 600L

        const val QUICK_LOOK_MS = 300L
        const val SLOW_LOOK_MS = 5000L

        /**
         * Looks at an open lock screen further apart than this do not count as one standing open.
         * A little more than the slow looks, which come this far apart only while the phone is awake.
         */
        const val OPEN_GAP_MS = SLOW_LOOK_MS + 1000L

        /**
         * For this long after the phone stops being in use, looks come quickly. Longer than
         * [OPEN_FOR_MS]. It is also the longest the phone can be gone between two returns without
         * the wait for Android's word starting over.
         */
        const val EARLY_MS = 1000L

        const val SEEN_LOCKED = "seen locked"
        const val APP_LOCKED = "the app had locked it"
        const val ANNOUNCED = "Android announced it"
        const val STOOD_OPEN = "the lock screen asked for nothing"
        const val NOT_SEEN_LOCKED = "it was not seen locked"
        const val NEVER_AWAY = "it never left use"
    }
}
