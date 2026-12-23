package io.github.adagioburner.facesecurity

import io.github.adagioburner.facesecurity.UnlockTracker.Return
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The unlock tracker and the rules together, against a phone that follows a script. The guard in
 * these tests waits the way the service does: it looks when a screen event arrives and when the
 * tracker's timer says so, and it does not look while the phone sleeps.
 */
class GuardJourneyTest {

    private val interval = 30_000L
    private val settings = GuardPolicy.Settings(
        intervalMs = interval,
        retryMs = 5_000,
        missesToLock = 2,
        noFaceToLock = 0,
        lockOnSuddenDark = true,
    )
    private val stranger = CheckOutcome.Mismatch(0.12f)
    private val owner = CheckOutcome.Match(0.71f)

    /** A phone whose screen and lock screen follow a script. */
    private class Phone(var hasPin: Boolean = true) {
        private data class Shown(val screenOn: Boolean = true, val lockScreen: Boolean = false, val asksForPin: Boolean = false)

        private val shown = sortedMapOf(0L to Shown())
        private val sleeps = mutableListOf<LongRange>()

        /** Times at which Android sends the guard a screen event. */
        val events = sortedSetOf<Long>()

        /** Times at which Android announces a dismissed lock screen. Each is a screen event too. */
        val announcements = sortedSetOf<Long>()

        private fun change(at: Long, f: (Shown) -> Shown) {
            require(at >= shown.lastKey()) { "a script is written in the order of time, and $at comes before ${shown.lastKey()}" }
            shown[at] = f(shown.headMap(at + 1).values.last())
        }

        fun screenOff(at: Long) {
            change(at) { it.copy(screenOn = false) }
            events += at
        }

        fun screenOn(at: Long) {
            change(at) { it.copy(screenOn = true) }
            events += at
        }

        /** The lock screen comes up. Android sends no event for it. */
        fun lockScreenUp(at: Long, asksForPin: Boolean) = change(at) { it.copy(lockScreen = true, asksForPin = asksForPin) }

        /** The lock screen goes away, by a PIN, a fingerprint or a swipe. Android announces it a moment later. */
        fun lockScreenGone(at: Long, announcedAfterMs: Long = 150) {
            change(at) { it.copy(lockScreen = false, asksForPin = false) }
            announcements += at + announcedAfterMs
            events += at + announcedAfterMs
        }

        /** The phone sleeps: the guard's timer stands still, and only a screen event wakes it. */
        fun sleeps(from: Long, to: Long) {
            sleeps += from..to
        }

        fun screenIsOn(at: Long) = shown.headMap(at + 1).values.last().screenOn
        fun lockScreenShows(at: Long) = shown.headMap(at + 1).values.last().lockScreen
        fun asksForPin(at: Long) = shown.headMap(at + 1).values.last().asksForPin
        fun inUse(at: Long) = screenIsOn(at) && !lockScreenShows(at)

        /** When a timer set for [at] fires: at once, or when the sleep it falls into ends. */
        fun timerFires(at: Long): Long = sleeps.firstOrNull { at in it }?.last ?: at
    }

    /** The guard: the tracker, the session, and the service's way of waiting. */
    private inner class Guard(val phone: Phone) {
        val tracker = UnlockTracker(appLockShowsMs = 20_000)
        var session = GuardPolicy.begin(nowMs = 0, intervalMs = interval)
        val log = mutableListOf<String>()

        /** The warnings that are showing because checks keep failing. */
        val warnings = mutableListOf<String>()
        private var heardUpTo = -1L

        /** The guard has stopped itself. */
        var stopped = false

        /**
         * The service's look at the phone's own lock. The service makes it before it starts, at
         * the top of every pass of its loop, and before every lock. Here a test calls it where a
         * pass would begin, and [check] and the earphone steps call it before they lock. Without a
         * PIN the guard stops. Returns whether it has stopped.
         */
        fun stopIfPhoneHasNoLock(): Boolean {
            if (stopped) return true
            log += GuardPolicy.stopsBecause(phone.hasPin) ?: return false
            stopped = true
            return true
        }

        /** What the service does with a lock that was decided: on a phone with no PIN it stops instead. Returns why the phone is locked now, or null. */
        private fun lock(why: String?, at: Long): String? {
            if (why == null || stopIfPhoneHasNoLock()) return null
            tracker.lockedByApp(at)
            return why
        }

        /**
         * The phone is found out of use at [from]. Waits until it is in use again, applies the
         * verdict to the session, and returns the verdict and the time it came.
         */
        fun waitUntilInUse(from: Long): Pair<UnlockTracker.Verdict, Long> {
            assertTrue("the phone is in use at $from", !phone.inUse(from))
            var t = from
            repeat(100_000) {
                phone.announcements.subSet(heardUpTo + 1, t + 1).forEach { tracker.lockScreenDismissed(it, phone.hasPin) }
                heardUpTo = t
                val look = tracker.look(t, phone.screenIsOn(t), phone.lockScreenShows(t), phone.asksForPin(t))
                when (look) {
                    is UnlockTracker.Look.Back -> {
                        val turn = GuardPolicy.backInUse(session, look.verdict, "test", t, interval)
                        session = turn.session
                        log += turn.log
                        return look.verdict to t
                    }
                    is UnlockTracker.Look.Again -> t = minOf(phone.timerFires(t + look.inMs), phone.events.higher(t) ?: Long.MAX_VALUE)
                }
            }
            error("the guard never got a verdict")
        }

        /**
         * A check at [at] that sees [outcome]. Returns why the phone is locked now, or null. On a
         * phone with no PIN nothing is locked: a check that would lock stops the guard instead.
         */
        fun check(at: Long, outcome: CheckOutcome, light: Float? = 120f): String? {
            assertFalse("the guard has stopped", stopped)
            assertTrue("the check at $at is due", session.state.dueAtMs <= at)
            val checked = GuardPolicy.afterCheck(session, outcome, light, settings, at)
            session = checked.session
            log += checked.log
            checked.warn?.let { warnings += it }
            if (checked.allClear) warnings.clear()
            return lock(checked.step.lock, at)
        }

        // Earphones: begin

        /** The timers of earphone waits that have not run out yet: when each does, and whose unlock it belongs to. */
        private val earphoneTimers = mutableListOf<Pair<Long, Long>>()

        /** When the next earphone timer runs out. */
        val nextEarphoneTimerAt get() = earphoneTimers.minOf { it.first }

        /** Earphones that disconnected two seconds ago are reported at [at]. Returns why the phone is locked at once, or null. */
        fun earphonesLost(at: Long, lost: Map<String, String>): String? =
            carryOut(GuardPolicy.earphonesLost(session, lost, lostAtMs = at - 2_000, nowMs = at), at)

        /** The next earphone timer runs out. Returns why the phone is locked then, or null. */
        fun earphoneTimerRunsOut(connected: Set<String> = emptySet()): String? {
            val timer = earphoneTimers.minBy { it.first }
            earphoneTimers -= timer
            val (at, unlockedAt) = timer
            val step = GuardPolicy.earphoneWaitOver(
                session,
                unlockedAtMs = unlockedAt,
                nowMs = at,
                settingOn = true,
                onTrustedWifi = false,
                lockedAlready = phone.asksForPin(at),
                connected = connected,
            )
            return carryOut(step, at)
        }

        private fun carryOut(step: GuardPolicy.EarphoneStep, at: Long): String? {
            session = step.session
            step.log?.let { log += it }
            step.timer?.let { earphoneTimers += (at + it.inMs) to it.unlockedAtMs }
            return lock(step.lock, at)
        }

        // Earphones: end
    }

    @Test
    fun `on a phone with a lock delay, the power button no longer clears a stranger's miss or puts the next check off`() {
        val phone = Phone()
        val guard = Guard(phone)
        assertNull(guard.check(30_000, stranger))
        assertEquals(35_000L, guard.session.state.dueAtMs)

        // Two seconds before the next check: off and on again. Inside the lock delay no lock screen comes up.
        phone.screenOff(33_000)
        phone.screenOn(34_000)
        val (verdict, at) = guard.waitUntilInUse(33_000)

        assertEquals(UnlockTracker.Verdict(Return.ShortBreak, UnlockTracker.NOT_SEEN_LOCKED, awayMs = 1_000), verdict)
        assertEquals("half a second after the screen came on", 34_500L, at)
        assertEquals("the check stays where it was", 35_000L, guard.session.state.dueAtMs)
        assertEquals("unrecognized face", guard.check(35_000, stranger))
    }

    @Test
    fun `doing that before every check does not help either`() {
        val phone = Phone()
        val guard = Guard(phone)
        assertNull(guard.check(30_000, stranger))
        // Off and on every 1.2 seconds, for a minute.
        var t = 31_000L
        var verdicts = 0
        while (t < 91_000) {
            phone.screenOff(t)
            phone.screenOn(t + 600)
            val (verdict, _) = guard.waitUntilInUse(t)
            assertEquals(Return.ShortBreak, verdict.back)
            assertEquals(1, guard.session.state.misses)
            assertEquals(35_000L, guard.session.state.dueAtMs)
            verdicts++
            t += 1_200
        }
        assertEquals(50, verdicts)
        assertEquals("unrecognized face", guard.check(t, stranger))
    }

    @Test
    fun `a phone that locks with the power button and is unlocked with the PIN gets a fresh start`() {
        val phone = Phone()
        val guard = Guard(phone)
        assertNull(guard.check(30_000, stranger))

        phone.screenOff(33_000)
        phone.lockScreenUp(33_050, asksForPin = true)
        phone.sleeps(35_000, 3_600_000)
        phone.screenOn(3_600_000)
        phone.lockScreenGone(3_604_000)
        val (verdict, at) = guard.waitUntilInUse(33_000)

        assertEquals(Return.Unlocked, verdict.back)
        assertEquals(UnlockTracker.SEEN_LOCKED, verdict.evidence)
        assertTrue("known as soon as the lock screen is gone: $at", at in 3_604_000..3_604_300)
        assertEquals(GuardPolicy.start(at, interval), guard.session.state)
        assertEquals(at, guard.session.unlockedAtMs)
        assertEquals("Unlocked: seen locked, away 3571 s (noticed by test)", guard.log.last())
    }

    @Test
    fun `a fingerprint on a dark screen is an unlock even if the phone locked in its sleep, unseen`() {
        val phone = Phone()
        val guard = Guard(phone)
        assertNull(guard.check(30_000, stranger))

        // The screen times out. The phone falls asleep before the lock delay is over, and locks in its sleep.
        phone.screenOff(33_000)
        phone.sleeps(34_500, 600_000)
        phone.lockScreenUp(38_000, asksForPin = true)
        // The fingerprint wakes and unlocks it in one go.
        phone.screenOn(600_000)
        phone.lockScreenGone(600_000, announcedAfterMs = 150)
        val (verdict, at) = guard.waitUntilInUse(33_000)

        assertEquals(UnlockTracker.Verdict(Return.Unlocked, UnlockTracker.ANNOUNCED, awayMs = 567_000), verdict)
        assertEquals("as soon as Android said so", 600_150L, at)
        assertEquals(0, guard.session.state.misses)
        assertEquals(GuardPolicy.UNLOCK_GRACE_MS, GuardPolicy.graceLeftMs(guard.session, at))
    }

    @Test
    fun `with Smart Lock, swiping the lock screen away is not an unlock`() {
        val phone = Phone()
        val guard = Guard(phone)
        assertNull(guard.check(30_000, stranger))

        // The power button puts the lock screen up, but Android asks for nothing.
        phone.screenOff(33_000)
        phone.lockScreenUp(33_050, asksForPin = false)
        phone.screenOn(50_000)
        phone.lockScreenGone(51_000)
        val (verdict, at) = guard.waitUntilInUse(33_000)

        assertEquals(Return.ShortBreak, verdict.back)
        assertEquals(UnlockTracker.STOOD_OPEN, verdict.evidence)
        assertTrue("with no wait for Android's word: $at", at in 51_000..51_300)
        assertEquals(1, guard.session.state.misses)
        assertEquals("the check was overdue and still is", 35_000L, guard.session.state.dueAtMs)
        assertNull("no time without locks", guard.session.unlockedAtMs)

        // Off and on right afterwards is no unlock either: Android's word about the swipe is not kept for it.
        phone.screenOff(at + 100)
        phone.screenOn(at + 2_000)
        val (next, _) = guard.waitUntilInUse(at + 100)
        assertEquals(Return.ShortBreak, next.back)
        assertEquals("unrecognized face", guard.check(at + 2_600, stranger))
    }

    @Test
    fun `with Smart Lock, off, on and a quick swipe on a phone that is awake is not an unlock`() {
        val phone = Phone()
        val guard = Guard(phone)
        assertNull(guard.check(30_000, stranger))

        phone.screenOff(33_000) // the power button
        phone.lockScreenUp(33_250, asksForPin = false) // up once the screen is dark, and asking for nothing
        phone.screenOn(33_500) // the power button again
        phone.lockScreenGone(34_050) // swiped away about half a second after the wake
        val (verdict, _) = guard.waitUntilInUse(33_000)

        assertEquals(UnlockTracker.STOOD_OPEN, verdict.evidence)
        assertEquals("the stranger's miss still stands", 1, guard.session.state.misses)
        assertEquals("and so does the check", 35_000L, guard.session.state.dueAtMs)
        assertNull("no time without locks", guard.session.unlockedAtMs)
    }

    @Test
    fun `with Smart Lock, tapping the phone awake before the power button does not turn the swipe into an unlock`() {
        val phone = Phone()
        val guard = Guard(phone)
        assertNull(guard.check(30_000, stranger))

        phone.screenOff(31_000) // times out, and the lock delay starts
        phone.screenOn(33_000) // tapped awake inside the lock delay
        phone.screenOff(33_300) // the power button, which locks at once
        phone.lockScreenUp(33_350, asksForPin = false)
        phone.screenOn(34_500)
        phone.lockScreenGone(35_000)
        val (verdict, _) = guard.waitUntilInUse(31_000)

        assertEquals(UnlockTracker.STOOD_OPEN, verdict.evidence)
        assertEquals(1, guard.session.state.misses)
        assertNull(guard.session.unlockedAtMs)
    }

    @Test
    fun `after the app locks the phone, the unlock is a fresh start whatever the guard gets to see`() {
        val phone = Phone()
        val guard = Guard(phone)
        assertNull(guard.check(30_000, stranger))
        assertEquals("unrecognized face", guard.check(35_000, stranger))

        // The lock, and an unlock by fingerprint so quick that the guard never looks at the lock screen.
        phone.screenOff(35_020)
        phone.sleeps(35_030, 36_000)
        phone.lockScreenUp(35_040, asksForPin = true)
        phone.screenOn(36_000)
        phone.lockScreenGone(36_000, announcedAfterMs = 900)
        val (verdict, at) = guard.waitUntilInUse(35_020)

        assertEquals(UnlockTracker.Verdict(Return.Unlocked, UnlockTracker.APP_LOCKED, awayMs = 980), verdict)
        assertEquals(36_000L, at)
        assertEquals(GuardPolicy.start(36_000, interval), guard.session.state)
        assertNull("the owner is seen at the first check", guard.check(66_000, owner))
    }

    @Test
    fun `a lock that comes due right after an unlock happens when the ten seconds are over`() {
        val phone = Phone()
        val guard = Guard(phone)
        phone.screenOff(20_000)
        phone.lockScreenUp(20_050, asksForPin = true)
        phone.screenOn(40_000)
        phone.lockScreenGone(42_000)
        val (verdict, unlockedAt) = guard.waitUntilInUse(20_000)
        assertEquals(Return.Unlocked, verdict.back)

        // A changed setting brings a check forward into the ten seconds, and it sees a stranger twice.
        guard.session = guard.session.copy(state = GuardPolicy.checkSoon(guard.session.state, unlockedAt + 500))
        assertNull(guard.check(unlockedAt + 3_500, stranger))
        assertNull("inside the ten seconds", guard.check(unlockedAt + 8_500, stranger))
        assertEquals("unrecognized face", guard.session.state.owedLock)
        assertEquals("the next check comes when they end", unlockedAt + 10_000, guard.session.state.dueAtMs)

        // Off and on in between changes nothing: no unlock, so the lock is still owed.
        phone.screenOff(unlockedAt + 9_000)
        phone.screenOn(unlockedAt + 9_300)
        assertEquals(Return.ShortBreak, guard.waitUntilInUse(unlockedAt + 9_000).first.back)
        assertEquals("unrecognized face", guard.check(unlockedAt + 10_000, CheckOutcome.NoFace("no face")))
    }

    @Test
    fun `earphones lost right after an unlock lock the phone when the ten seconds are over, counted from the last unlock`() {
        val buds = mapOf("AA:01" to "Buds")
        val phone = Phone()
        val guard = Guard(phone)
        phone.screenOff(20_000)
        phone.lockScreenUp(20_050, asksForPin = true)
        phone.screenOn(40_000)
        phone.lockScreenGone(42_000)
        val (_, first) = guard.waitUntilInUse(20_000)
        assertNull("inside the ten seconds", guard.earphonesLost(first + 3_000, buds))

        // The phone is locked and unlocked again, and the earphones, back meanwhile, drop once more.
        phone.screenOff(first + 4_000)
        phone.lockScreenUp(first + 4_050, asksForPin = true)
        phone.screenOn(first + 5_000)
        phone.lockScreenGone(first + 6_000)
        val (verdict, second) = guard.waitUntilInUse(first + 4_000)
        assertEquals(Return.Unlocked, verdict.back)
        assertEquals("Did not lock (Buds disconnected): the phone was unlocked again since", guard.log.last())
        assertNull("inside the new ten seconds", guard.earphonesLost(second + 2_500, buds))

        assertEquals("the first timer is next", first + 10_000, guard.nextEarphoneTimerAt)
        assertTrue("after the second loss, and inside the new ten seconds", second + 2_500 < first + 10_000 && first + 10_000 < second + 10_000)
        assertNull("it does nothing", guard.earphoneTimerRunsOut())
        assertEquals("the second runs out ten seconds after the last unlock", second + 10_000, guard.nextEarphoneTimerAt)
        assertEquals("and locks", "Buds disconnected", guard.earphoneTimerRunsOut())
    }

    @Test
    fun `with Smart Lock, a long time with the screen off is no unlock either, and the second miss locks`() {
        val phone = Phone()
        val guard = Guard(phone)
        assertNull(guard.check(30_000, stranger))

        phone.screenOff(33_000)
        phone.lockScreenUp(33_050, asksForPin = false)
        phone.sleeps(35_000, 900_000)
        phone.screenOn(900_000)
        phone.lockScreenGone(900_400)
        val (verdict, at) = guard.waitUntilInUse(33_000)

        assertEquals(Return.LongBreak, verdict.back)
        assertEquals(1, guard.session.state.misses)
        assertNull("the light of a quarter of an hour ago means nothing", guard.session.state.prevLight)
        assertEquals("unrecognized face", guard.check(at + 100, stranger))
    }

    @Test
    fun `on a phone with no PIN, turning the screen on is never an unlock`() {
        // The guard does not run on a phone with no PIN, and a PIN that is removed while the phone
        // is in use stops it at the next pass. So it can wait on such a phone only if the PIN goes
        // while the phone is out of use, which nobody can do by hand. The tracker's rule for that
        // phone is kept, and this is the one journey through it.
        val phone = Phone()
        val guard = Guard(phone)
        assertFalse(guard.stopIfPhoneHasNoLock())
        assertNull(guard.check(30_000, stranger))

        phone.screenOff(33_000)
        assertFalse("the pass that the screen going off begins still finds the PIN", guard.stopIfPhoneHasNoLock())
        phone.hasPin = false
        phone.lockScreenUp(33_050, asksForPin = false)
        phone.sleeps(35_000, 900_000)
        phone.screenOn(900_000)
        phone.lockScreenGone(900_400)
        val (verdict, _) = guard.waitUntilInUse(33_000)

        assertEquals(Return.LongBreak, verdict.back)
        assertEquals(1, guard.session.state.misses)
        assertNull("the light of a quarter of an hour ago means nothing", guard.session.state.prevLight)
        // The pass that follows finds the phone without a PIN: the guard stops, and checks no more.
        assertTrue(guard.stopIfPhoneHasNoLock())
        assertEquals(noPinLine, guard.log.last())
    }

    private val noPinLine = "Stopped: the phone has no PIN, pattern or password, so locking would only turn the screen off"

    @Test
    fun `a guard that is started on a phone with no PIN stops before it does anything`() {
        val guard = Guard(Phone(hasPin = false))

        assertTrue(guard.stopIfPhoneHasNoLock())
        assertEquals(listOf(noPinLine), guard.log)
    }

    @Test
    fun `when the PIN is removed while the guard runs, it stops at its next pass and says so once`() {
        val phone = Phone()
        val guard = Guard(phone)
        assertFalse(guard.stopIfPhoneHasNoLock())
        assertNull(guard.check(30_000, owner))
        assertFalse(guard.stopIfPhoneHasNoLock())
        assertFalse(guard.stopped)

        phone.hasPin = false
        assertTrue(guard.stopIfPhoneHasNoLock())
        assertTrue(guard.stopIfPhoneHasNoLock())

        assertEquals(1, guard.log.count { it == noPinLine })
    }

    @Test
    fun `a stranger's check that would lock right after the PIN was removed stops the guard instead`() {
        val phone = Phone()
        val guard = Guard(phone)
        assertFalse(guard.stopIfPhoneHasNoLock())
        assertNull(guard.check(30_000, stranger))
        // The pass for the retry has looked, and the PIN goes while it waits for the check.
        assertFalse(guard.stopIfPhoneHasNoLock())
        phone.hasPin = false

        assertNull("nothing is called a lock", guard.check(35_000, stranger))
        assertTrue(guard.stopped)
        assertEquals(noPinLine, guard.log.last())
    }

    @Test
    fun `earphones lost right after the PIN was removed stop the guard instead of locking`() {
        val phone = Phone()
        val guard = Guard(phone)
        assertFalse(guard.stopIfPhoneHasNoLock())
        phone.hasPin = false

        assertNull("nothing is called a lock", guard.earphonesLost(30_000, mapOf("AA:01" to "Buds")))
        assertTrue(guard.stopped)
        assertEquals(noPinLine, guard.log.last())
    }

    @Test
    fun `with the PIN in place the same two misses and the same earphones lock`() {
        val guard = Guard(Phone())
        assertNull(guard.check(30_000, stranger))
        assertEquals("unrecognized face", guard.check(35_000, stranger))
        assertFalse(guard.stopped)

        val other = Guard(Phone())
        assertNotNull(other.earphonesLost(30_000, mapOf("AA:01" to "Buds")))
        assertFalse(other.stopped)
    }

    @Test
    fun `a face engine that keeps failing is noticed although every unlock starts afresh`() {
        val phone = Phone()
        val guard = Guard(phone)
        val failed = CheckOutcome.Failed("IllegalStateException: boom")
        var at = 0L
        // Three short sessions. Each has one check, a full interval after its start, and the check fails.
        for (n in 1..3) {
            at = guard.session.state.dueAtMs
            assertNull(guard.check(at, failed))
            assertEquals(n, guard.session.failedSinceJudged)
            assertEquals("a warning shows from the third failed check on", if (n == 3) 1 else 0, guard.warnings.size)

            // Locked with the power button, and unlocked with the PIN a minute later: a fresh start.
            phone.screenOff(at + 3_000)
            phone.lockScreenUp(at + 3_050, asksForPin = true)
            phone.screenOn(at + 60_000)
            phone.lockScreenGone(at + 64_000)
            val (verdict, back) = guard.waitUntilInUse(at + 3_000)
            assertEquals(Return.Unlocked, verdict.back)
            assertEquals(GuardPolicy.start(back, interval), guard.session.state)
            assertEquals("the unlock leaves the count of failed checks as it is", n, guard.session.failedSinceJudged)
        }
        assertEquals(
            "3 checks have failed since a face was last judged (IllegalStateException: boom). Open the app to see the log.",
            guard.warnings.single(),
        )

        // A check that sees nobody leaves the warning up. One that judges a face takes it away.
        assertNull(guard.check(guard.session.state.dueAtMs, CheckOutcome.NoFace("no face")))
        assertEquals(1, guard.warnings.size)
        assertNull(guard.check(guard.session.state.dueAtMs, owner))
        assertTrue(guard.warnings.isEmpty())
        assertEquals(0, guard.session.failedSinceJudged)
    }
}
