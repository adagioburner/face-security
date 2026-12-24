package io.github.adagioburner.facesecurity

import io.github.adagioburner.facesecurity.UnlockTracker.Return
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class UnlockTrackerTest {

    private val appLockShows = 20_000L
    private val tracker = UnlockTracker(appLockShows)
    private val settle = UnlockTracker.SETTLE_MS

    /** The screen is off and no lock screen is up: what the guard sees inside the phone's own lock delay. */
    private fun screenOff(at: Long) = tracker.notInUse(at, screenOn = false, lockScreenShowing = false, credentialsRequired = false)

    /** Locked for real: the lock screen is up and wants the PIN or a fingerprint. */
    private fun locked(at: Long, screenOn: Boolean = false) =
        tracker.notInUse(at, screenOn = screenOn, lockScreenShowing = true, credentialsRequired = true)

    /** The lock screen is up but asks for nothing. */
    private fun openLockScreen(at: Long, screenOn: Boolean = false) =
        tracker.notInUse(at, screenOn = screenOn, lockScreenShowing = true, credentialsRequired = false)

    /** Android announced a dismissed lock screen. */
    private fun dismissed(at: Long, secure: Boolean = true) = tracker.lockScreenDismissed(at, deviceSecure = secure)

    /** The phone is in use and stays so: asks at once and, if that is too early to say, again after the wait. */
    private fun verdict(at: Long): UnlockTracker.Verdict = tracker.inUse(at) ?: tracker.inUse(at + settle)!!

    private fun backInUse(at: Long): Return = verdict(at).back

    // What counts as an unlock

    @Test
    fun `a phone seen locked was unlocked when it is in use again, and that is known at once`() {
        screenOff(0)
        locked(5_000)
        assertEquals(UnlockTracker.Verdict(Return.Unlocked, UnlockTracker.SEEN_LOCKED, awayMs = 8_000), tracker.inUse(8_000))
    }

    @Test
    fun `a phone seen locked with the screen on was unlocked too`() {
        // The usual look while somebody types the PIN.
        locked(0, screenOn = true)
        assertEquals(Return.Unlocked, tracker.inUse(4_000)?.back)
    }

    @Test
    fun `Android's word that the phone is locked counts even at a look that does not show the lock screen`() {
        // The two answers come from different parts of Android and can be a moment apart.
        tracker.notInUse(0, screenOn = false, lockScreenShowing = false, credentialsRequired = true)
        assertEquals(UnlockTracker.SEEN_LOCKED, tracker.inUse(4_000)?.evidence)
    }

    @Test
    fun `seen locked stays true whatever later looks show`() {
        // Unlocked and switched off again before the guard saw the phone in use.
        locked(0)
        screenOff(4_000)
        assertEquals(Return.Unlocked, tracker.inUse(9_000)?.back)
    }

    @Test
    fun `a screen that went off and on with no lock is not an unlock`() {
        screenOff(0)
        screenOff(300)
        assertEquals(UnlockTracker.Verdict(Return.ShortBreak, UnlockTracker.NOT_SEEN_LOCKED, awayMs = 2_000), verdict(2_000))
    }

    @Test
    fun `a dismissed lock screen on a phone with a PIN is an unlock the guard was too slow to see`() {
        // The screen timed out, the phone locked while asleep, and a fingerprint woke and unlocked it at once.
        screenOff(0)
        dismissed(3_599_900)
        assertEquals(UnlockTracker.Verdict(Return.Unlocked, UnlockTracker.ANNOUNCED, awayMs = 3_600_000), tracker.inUse(3_600_000))
    }

    @Test
    fun `a dismissal is not forgotten at a later look`() {
        screenOff(0)
        dismissed(2_000)
        screenOff(4_000)
        assertEquals(Return.Unlocked, tracker.inUse(9_000)?.back)
    }

    @Test
    fun `a dismissed lock screen on a phone without a PIN is not an unlock`() {
        screenOff(0)
        dismissed(1_900, secure = false)
        assertEquals(Return.ShortBreak, backInUse(2_000))
    }

    @Test
    fun `a dismissal announced while the phone was in use is ignored`() {
        dismissed(0)
        screenOff(1_000)
        assertEquals(Return.ShortBreak, backInUse(2_000))
    }

    @Test
    fun `a dismissal announced within half a second of the phone going out of use belongs to the time before`() {
        // Too soon for a lock screen to have come up and been dismissed since.
        screenOff(10_000)
        dismissed(10_000 + settle - 1)
        assertEquals(Return.ShortBreak, backInUse(12_000))

        screenOff(20_000)
        dismissed(20_000 + settle)
        assertEquals(Return.Unlocked, tracker.inUse(22_000)?.back)
    }

    @Test
    fun `a late announcement does not turn the next off-and-on into an unlock`() {
        // Smart Lock: the lock screen stood open and somebody swiped it away. Rightly no unlock.
        openLockScreen(0)
        openLockScreen(300)
        openLockScreen(600)
        assertEquals(Return.ShortBreak, tracker.inUse(2_000)?.back)
        // The screen goes off again at once, and only now the swipe's announcement arrives.
        screenOff(2_100)
        dismissed(2_200)
        assertEquals(Return.ShortBreak, backInUse(3_000))
    }

    // Waiting for Android's word

    @Test
    fun `with no unlock seen it is too early to say until half a second has passed`() {
        screenOff(0)
        assertNull(tracker.inUse(2_000))
        assertNull(tracker.inUse(2_000 + settle - 1))
        assertEquals(Return.ShortBreak, tracker.inUse(2_000 + settle)?.back)
    }

    @Test
    fun `a dismissal announced just after the phone is in use still makes it an unlock`() {
        // Android takes the lock screen away first and says so afterwards.
        screenOff(0)
        assertNull(tracker.inUse(40_000))
        dismissed(40_050)
        assertEquals(Return.Unlocked, tracker.inUse(40_100)?.back)
    }

    @Test
    fun `the wait starts again when a lock screen comes up in between`() {
        // A new dismissal can follow, so its announcement is waited for anew.
        screenOff(0)
        assertNull(tracker.inUse(2_000))
        openLockScreen(2_200, screenOn = true)
        assertNull("in use again, but only since 2400", tracker.inUse(2_400))
        assertNull(tracker.inUse(2_000 + settle))
        assertEquals(Return.ShortBreak, tracker.inUse(2_400 + settle)?.back)
    }

    @Test
    fun `the wait starts again when a lock screen comes up behind a dark screen too`() {
        screenOff(0)
        assertNull(tracker.inUse(2_000))
        openLockScreen(2_200, screenOn = false)
        assertNull(tracker.inUse(2_400))
        assertNull(tracker.inUse(2_000 + settle))
        assertEquals(Return.ShortBreak, tracker.inUse(2_400 + settle)?.back)
    }

    @Test
    fun `an announcement for a return that got no verdict counts although the phone has just gone again`() {
        // The half second in which an announcement is ignored runs from the start of the time away,
        // not from the last time the phone went out of use.
        screenOff(0)
        assertNull("unlocked by fingerprint, and Android's word is late", tracker.inUse(2_000))
        screenOff(2_300)
        dismissed(2_400)
        assertEquals(UnlockTracker.ANNOUNCED, tracker.inUse(4_000)?.evidence)
    }

    @Test
    fun `switching the screen off and on cannot keep the guard waiting`() {
        // Off and on again every 0.4 seconds, never in use for the half second the wait takes.
        screenOff(0)
        var at = 1_000L
        var verdict: UnlockTracker.Verdict? = null
        while (verdict == null && at < 10_000) {
            verdict = tracker.inUse(at)
            if (verdict == null) screenOff(at + 300)
            at += 400
        }
        assertEquals(Return.ShortBreak, verdict?.back)
        assertEquals("decided at the first look half a second after it was first back", 1_000L + 2 * 400, at - 400)
    }

    /** The screen went off with no lock screen, came on for under half a second, and went off again. */
    private fun backForAMoment() {
        listOf(0L, 300L, 600L, 900L, 1_200L).forEach { screenOff(it) }
        assertNull("too early to say", tracker.inUse(2_000))
        screenOff(2_300)
    }

    @Test
    fun `after the phone was back for a moment, the next return waits for Android's word again`() {
        backForAMoment()
        // Two hours asleep, locked unseen, and a fingerprint unlocks it before the guard looks.
        assertNull(tracker.inUse(7_200_000))
        dismissed(7_200_100)
        assertEquals(UnlockTracker.ANNOUNCED, tracker.inUse(7_200_100)?.evidence)
    }

    @Test
    fun `after the phone was back for a moment, the time away is still measured to the return that lasted`() {
        backForAMoment()
        assertEquals(
            UnlockTracker.Verdict(Return.LongBreak, UnlockTracker.NOT_SEEN_LOCKED, awayMs = 7_200_000),
            verdict(7_200_000),
        )
    }

    @Test
    fun `after the phone was back for a moment, the quick looks start over`() {
        listOf(0L, 300L, 600L, 900L, 1_200L).forEach { screenOff(it) }
        assertNull(tracker.inUse(2_000))
        assertEquals(listOf(300L, 300L, 300L, 300L, 5000L), listOf(2_300L, 2_600L, 2_900L, 3_200L, 3_500L).map { screenOff(it) })
    }

    @Test
    fun `after the phone was back for a moment, a lock screen standing open is still believed in time`() {
        // Smart Lock. Tapped awake inside the lock delay, then the power button, which locks at once.
        listOf(0L, 300L, 600L, 900L, 1_200L).forEach { screenOff(it) }
        assertNull(tracker.inUse(2_000))
        var at = 2_300L
        at += screenOff(at) // the look on the screen-off event comes before the lock screen is up
        while (at < 3_500) at += openLockScreen(at) // the guard's own timer, as often as it asked for
        // Woken 1.2 seconds after the power button, and swiped away half a second later.
        openLockScreen(3_500, screenOn = true)
        openLockScreen(3_800, screenOn = true)
        dismissed(4_000)
        assertEquals(UnlockTracker.STOOD_OPEN, tracker.inUse(4_000)?.evidence)
    }

    @Test
    fun `a gap of a second or more starts the wait over, a shorter one does not`() {
        screenOff(0)
        assertNull(tracker.inUse(10_000))
        screenOff(10_100)
        assertNull("gone for a second: the wait starts at 11100", tracker.inUse(10_100 + UnlockTracker.EARLY_MS))
        assertNull(tracker.inUse(11_100 + settle - 1))
        assertEquals(Return.ShortBreak, tracker.inUse(11_100 + settle)?.back)

        screenOff(20_000)
        assertNull(tracker.inUse(30_000))
        screenOff(30_100)
        assertEquals(
            "gone for just under a second: the wait ran on from 30000 and is over",
            Return.ShortBreak, tracker.inUse(30_099 + UnlockTracker.EARLY_MS)?.back,
        )
    }

    @Test
    fun `asked while the phone was never out of use, it is not an unlock`() {
        assertEquals(UnlockTracker.Verdict(Return.ShortBreak, UnlockTracker.NEVER_AWAY, awayMs = 0), tracker.inUse(1_000))
    }

    // A lock screen that asks for nothing (no PIN, or Smart Lock)

    @Test
    fun `swiping away a lock screen that stood open is not an unlock`() {
        // Smart Lock: the power button puts the lock screen up, but it asks for nothing.
        openLockScreen(0)
        openLockScreen(300)
        openLockScreen(600)
        dismissed(1_900)
        assertEquals(UnlockTracker.Verdict(Return.ShortBreak, UnlockTracker.STOOD_OPEN, awayMs = 2_000), verdict(2_000))
    }

    @Test
    fun `after a lock screen that stood open there is no wait for Android's word`() {
        // Whatever Android announces, it was a swipe.
        openLockScreen(0)
        openLockScreen(300)
        openLockScreen(600)
        assertEquals(UnlockTracker.STOOD_OPEN, tracker.inUse(700)?.evidence)
    }

    @Test
    fun `a lock screen that stood open is not forgotten when a later look no longer shows it`() {
        openLockScreen(0)
        openLockScreen(300)
        openLockScreen(600)
        screenOff(900)
        dismissed(1_900)
        assertEquals(UnlockTracker.STOOD_OPEN, tracker.inUse(2_000)?.evidence)
    }

    @Test
    fun `an open lock screen counts the same with the screen on`() {
        // The lock screen came up while the phone slept. Somebody wakes it and swipes a second later.
        screenOff(0)
        openLockScreen(30_000, screenOn = true)
        openLockScreen(30_300, screenOn = true)
        openLockScreen(30_600, screenOn = true)
        dismissed(30_900)
        assertEquals(Return.ShortBreak, backInUse(31_000))
    }

    @Test
    fun `one look at an open lock screen is not believed`() {
        // While a fingerprint unlock is finishing, the lock screen is still up but asks for nothing.
        screenOff(0)
        openLockScreen(40_000, screenOn = true)
        dismissed(40_100)
        assertEquals(Return.Unlocked, tracker.inUse(40_200)?.back)
    }

    @Test
    fun `an open lock screen seen for less than 600 ms is not believed either`() {
        openLockScreen(0)
        openLockScreen(300)
        openLockScreen(UnlockTracker.OPEN_FOR_MS - 1)
        dismissed(800)
        assertEquals(Return.Unlocked, tracker.inUse(900)?.back)
    }

    @Test
    fun `an open lock screen has to stand open without a break`() {
        openLockScreen(0)
        screenOff(300) // the lock screen was gone for one look
        openLockScreen(700)
        dismissed(800)
        assertEquals(Return.Unlocked, tracker.inUse(900)?.back)
    }

    @Test
    fun `two looks at an open lock screen far apart are not one that stood open`() {
        // One look while Android's "locked" answer lags, and one hours later while a fingerprint unlock is finishing.
        openLockScreen(900)
        openLockScreen(7_200_000, screenOn = true)
        dismissed(7_200_100)
        assertEquals(Return.Unlocked, tracker.inUse(7_200_200)?.back)
    }

    @Test
    fun `an open lock screen first seen at a slow look is looked at again when it has stood long enough`() {
        // Smart Lock, and the lock screen came up five seconds after the screen timed out.
        repeat(4) { screenOff(it * 300L) }
        assertEquals(5000L, screenOff(1_200))
        assertEquals("not five seconds later, when the phone may be asleep", UnlockTracker.OPEN_FOR_MS, openLockScreen(6_200))
        assertEquals("believed now, so back to seldom", 5000L, openLockScreen(6_800))
        dismissed(19_900)
        assertEquals(UnlockTracker.STOOD_OPEN, verdict(20_000).evidence)
    }

    @Test
    fun `slow looks at an open lock screen do count as one that stood open`() {
        // The phone slept through the look that was due 0.6 seconds after the first.
        openLockScreen(0)
        openLockScreen(UnlockTracker.SLOW_LOOK_MS)
        dismissed(19_900)
        assertEquals(UnlockTracker.STOOD_OPEN, verdict(20_000).evidence)
    }

    @Test
    fun `screen events that bring extra looks do not delay the look that believes an open lock screen`() {
        // Each event starts the guard's timer again. The next look still comes when 0.6 seconds are up.
        assertEquals(300L, openLockScreen(0, screenOn = true))
        assertEquals(300L, openLockScreen(299, screenOn = true))
        assertEquals(1L, openLockScreen(599, screenOn = true))
        assertEquals(300L, openLockScreen(600, screenOn = true))
        dismissed(700)
        assertEquals(UnlockTracker.STOOD_OPEN, tracker.inUse(800)?.evidence)
    }

    @Test
    fun `off, on and a swipe within a second, on a phone that is awake, is not an unlock`() {
        // Smart Lock and a power button that locks at once. The lock screen comes up a quarter of a
        // second after the screen went off, and is swiped away 0.8 seconds later.
        var next = screenOff(0)
        assertEquals(300L, next)
        next = openLockScreen(300)
        assertEquals(300L, next)
        next = openLockScreen(500, screenOn = true) // the power button again: an event, and a look
        assertEquals(300L, next)
        next = openLockScreen(800, screenOn = true)
        assertEquals("the look that makes 0.6 seconds", 100L, next)
        openLockScreen(900, screenOn = true)
        dismissed(1_200)
        assertEquals(UnlockTracker.STOOD_OPEN, tracker.inUse(1_200)?.evidence)
    }

    @Test
    fun `a gap of more than six seconds between looks at an open lock screen starts over`() {
        openLockScreen(0)
        openLockScreen(UnlockTracker.OPEN_GAP_MS)
        dismissed(19_900)
        assertEquals("six seconds apart still counts", Return.ShortBreak, backInUse(20_000))

        openLockScreen(30_000)
        openLockScreen(30_000 + UnlockTracker.OPEN_GAP_MS + 1) // the phone slept before this look
        dismissed(39_900)
        assertEquals(Return.Unlocked, tracker.inUse(40_000)?.back)
    }

    @Test
    fun `Android's late word that the phone is locked beats the open lock screen seen just before`() {
        // Right after the screen goes off, the lock screen can be up before Android says "locked".
        openLockScreen(0)
        locked(300)
        dismissed(49_900)
        assertEquals(Return.Unlocked, tracker.inUse(50_000)?.back)
    }

    @Test
    fun `seen locked wins over a lock screen that stood open before`() {
        // Smart Lock held the phone open at first and then let go, so the PIN was needed after all.
        openLockScreen(0)
        openLockScreen(700)
        locked(30_000)
        assertEquals(Return.Unlocked, tracker.inUse(31_000)?.back)
    }

    // How long it was away

    @Test
    fun `with no unlock, under a minute away is a short break and a minute or more a long one`() {
        screenOff(100)
        assertEquals(Return.ShortBreak, backInUse(100 + UnlockTracker.SHORT_BREAK_MS - 1))
        screenOff(100)
        assertEquals(Return.LongBreak, backInUse(100 + UnlockTracker.SHORT_BREAK_MS))
    }

    @Test
    fun `the time away counts from the first look to the moment it is back, not to the verdict`() {
        screenOff(1_000)
        screenOff(50_000)
        assertNull(tracker.inUse(60_900))
        assertEquals(UnlockTracker.Verdict(Return.ShortBreak, UnlockTracker.NOT_SEEN_LOCKED, awayMs = 59_900), tracker.inUse(60_900 + settle))
    }

    // The app's own lock

    @Test
    fun `a lock by the app counts as locked even if the guard never saw it`() {
        tracker.lockedByApp(nowMs = 0)
        screenOff(400)
        assertEquals(UnlockTracker.Verdict(Return.Unlocked, UnlockTracker.APP_LOCKED, awayMs = 500), tracker.inUse(900))
    }

    @Test
    fun `a lock by the app counts whatever the looks show afterwards`() {
        tracker.lockedByApp(nowMs = 0)
        openLockScreen(400)
        openLockScreen(700)
        openLockScreen(1_000)
        assertEquals(Return.Unlocked, tracker.inUse(5_000)?.back)
    }

    @Test
    fun `when the app locked the phone and the guard saw it locked, the log names what it saw`() {
        tracker.lockedByApp(nowMs = 0)
        locked(400)
        assertEquals(UnlockTracker.SEEN_LOCKED, tracker.inUse(5_000)?.evidence)
    }

    @Test
    fun `a lock by the app while the screen is already off counts, however long it had been off`() {
        screenOff(0)
        tracker.lockedByApp(nowMs = 300_000)
        assertEquals(Return.Unlocked, tracker.inUse(310_000)?.back)
    }

    @Test
    fun `a lock by the app that the guard never saw take hold does not count for a later time`() {
        // The phone was unlocked again before the guard looked, so it never saw it out of use.
        tracker.lockedByApp(nowMs = 0)
        screenOff(appLockShows)
        assertEquals(Return.Unlocked, tracker.inUse(appLockShows + 2_000)?.back)

        tracker.lockedByApp(nowMs = 100_000)
        screenOff(100_000 + appLockShows + 1)
        assertEquals(Return.ShortBreak, backInUse(100_000 + appLockShows + 2_000))
    }

    // Starting over

    @Test
    fun `everything is forgotten once the phone is in use again`() {
        tracker.lockedByApp(nowMs = 0)
        locked(0)
        dismissed(8_900)
        assertEquals(Return.Unlocked, tracker.inUse(9_000)?.back)

        // Neither the lock seen, the app's lock nor the dismissal carries over.
        screenOff(10_000)
        assertEquals(Return.ShortBreak, backInUse(11_000))

        // Nor does a dismissal announced now, while the phone is in use.
        dismissed(15_000)
        screenOff(20_000)
        assertEquals(Return.ShortBreak, backInUse(21_000))

        // Nor an open lock screen: it does not rule out the next unlock.
        openLockScreen(30_000)
        openLockScreen(30_700)
        assertEquals(Return.ShortBreak, backInUse(31_000))
        screenOff(40_000)
        dismissed(40_900)
        assertEquals(Return.Unlocked, tracker.inUse(41_000)?.back)

        // Nor the time it went away: this short break is not measured from the first one.
        screenOff(200_000)
        assertEquals(Return.ShortBreak, backInUse(201_000))
    }

    @Test
    fun `an open lock screen from the last time does not make one look count this time`() {
        openLockScreen(0)
        openLockScreen(700)
        assertEquals(Return.ShortBreak, backInUse(1_000))
        screenOff(1_600)
        openLockScreen(2_100, screenOn = true)
        dismissed(2_200)
        assertEquals(Return.Unlocked, tracker.inUse(2_300)?.back)
    }

    @Test
    fun `an open lock screen from the last time does not count this time even with no other look in between`() {
        openLockScreen(0)
        openLockScreen(700)
        assertEquals(Return.ShortBreak, backInUse(1_000))
        // The very next look, well within six seconds of the last one, shows an open lock screen again.
        openLockScreen(1_500, screenOn = true)
        dismissed(2_100)
        assertEquals(Return.Unlocked, tracker.inUse(2_200)?.back)
    }

    @Test
    fun `the moment of the last return is not taken for the moment of this one`() {
        screenOff(0)
        assertEquals(Return.ShortBreak, backInUse(100))
        screenOff(10_000)
        assertNull("too early to say, however long ago the last return was", tracker.inUse(10_300))
        dismissed(10_600)
        assertEquals(UnlockTracker.Verdict(Return.Unlocked, UnlockTracker.ANNOUNCED, awayMs = 300), tracker.inUse(10_700))
    }

    // One look, as the service takes it

    private fun look(at: Long, screenOn: Boolean, lockScreen: Boolean = false, asksForPin: Boolean = false) =
        tracker.look(at, screenOn = screenOn, lockScreenShowing = lockScreen, credentialsRequired = asksForPin)

    @Test
    fun `a look at a phone that is out of use says when to look again`() {
        assertEquals(UnlockTracker.Look.Again(300), look(0, screenOn = false))
        assertEquals("a lit lock screen is not in use", UnlockTracker.Look.Again(300), look(2_000, screenOn = true, lockScreen = true))
        assertEquals(UnlockTracker.Look.Again(5000), look(2_300, screenOn = false, lockScreen = true, asksForPin = true))
    }

    @Test
    fun `a look at a phone back in use asks for the rest of the half second, then gives the verdict`() {
        look(0, screenOn = false)
        assertEquals(UnlockTracker.Look.Again(500), look(9_000, screenOn = true))
        assertEquals("woken early by a screen event", UnlockTracker.Look.Again(200), look(9_300, screenOn = true))
        assertEquals("a timer that fires a millisecond early", UnlockTracker.Look.Again(1), look(9_499, screenOn = true))
        assertEquals(
            UnlockTracker.Look.Back(UnlockTracker.Verdict(Return.ShortBreak, UnlockTracker.NOT_SEEN_LOCKED, awayMs = 9_000)),
            look(9_500, screenOn = true),
        )
    }

    @Test
    fun `a look at a phone back in use after it was seen locked gives the verdict at once`() {
        look(0, screenOn = false, lockScreen = true, asksForPin = true)
        assertEquals(
            UnlockTracker.Look.Back(UnlockTracker.Verdict(Return.Unlocked, UnlockTracker.SEEN_LOCKED, awayMs = 9_000)),
            look(9_000, screenOn = true),
        )
    }

    // When to look next

    @Test
    fun `looks in the first second after the phone goes out of use come quickly, later ones seldom`() {
        val waits = (0 until 6).map { screenOff(1_000_000 + it * 300L) }
        assertEquals(listOf(300L, 300L, 300L, 300L, 5000L, 5000L), waits)
        assertEquals(300L, UnlockTracker(appLockShows).notInUse(0, screenOn = false, lockScreenShowing = false, credentialsRequired = false))
    }

    @Test
    fun `screen events that bring extra looks do not use up the quick ones`() {
        assertEquals(300L, screenOff(0))
        assertEquals(300L, screenOff(20))
        assertEquals(300L, screenOff(40))
        assertEquals(300L, screenOff(60))
        assertEquals(300L, screenOff(999))
        assertEquals(5000L, screenOff(1_000))
    }

    @Test
    fun `looks stay quick while the screen is on at a lock screen that asks for nothing`() {
        repeat(5) { screenOff(it * 300L) }
        assertEquals(5000L, screenOff(2_000))
        assertEquals(300L, openLockScreen(9_000, screenOn = true))
        assertEquals(300L, openLockScreen(9_300, screenOn = true))
        assertEquals("also once it is believed", 300L, openLockScreen(9_600, screenOn = true))
        assertEquals(5000L, openLockScreen(9_900, screenOn = false))
    }

    @Test
    fun `once a lock screen stood open there is nothing left to time`() {
        openLockScreen(0)
        openLockScreen(600)
        assertEquals(5000L, screenOff(2_000))
        assertEquals("a new sighting, but it is believed already", 5000L, openLockScreen(30_000))
    }

    @Test
    fun `once the phone was seen locked there is nothing more to learn, and looks come seldom`() {
        assertEquals(300L, screenOff(0))
        assertEquals(5000L, locked(300))
        assertEquals(5000L, locked(600, screenOn = true))
        assertEquals(5000L, openLockScreen(900, screenOn = true))
    }

    @Test
    fun `the quick first looks start over each time the phone goes out of use`() {
        repeat(6) { screenOff(it * 300L) }
        backInUse(10_000)
        assertEquals(300L, screenOff(20_000))
    }

    @Test
    fun `the first looks are spaced so that a lock screen standing open is believed within a second`() {
        // Smart Lock and a power button that locks at once: off, and on again half a second later.
        var at = 0L
        var looks = 0
        while (at < UnlockTracker.EARLY_MS) {
            at += openLockScreen(at)
            looks++
        }
        assertEquals(4, looks)
        dismissed(at)
        assertEquals(Return.ShortBreak, backInUse(at))
    }
}
