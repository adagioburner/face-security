package io.github.adagioburner.facesecurity

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SetupTest {

    private val complete = Setup(camera = true, face = true, lockPermission = true, phoneLock = true)
    private val both = listOf(false, true)

    @Test
    fun `protection can start when everything is there`() {
        assertTrue(complete.ready)
    }

    @Test
    fun `it cannot start while any one thing is missing`() {
        assertFalse(complete.copy(camera = false).ready)
        assertFalse(complete.copy(face = false).ready)
        assertFalse(complete.copy(lockPermission = false).ready)
        // A phone with no PIN, pattern or password: locking would only turn the screen off.
        assertFalse(complete.copy(phoneLock = false).ready)
    }

    @Test
    fun `of all sixteen combinations only the complete one is ready`() {
        val ready = both.flatMap { c -> both.flatMap { f -> both.flatMap { l -> both.map { p -> Setup(c, f, l, p) } } } }.filter { it.ready }
        assertEquals(listOf(complete), ready)
    }

    @Test
    fun `the guard is started when protection is switched on, everything is there and it is not running`() {
        assertTrue(complete.startsGuard(switchedOn = true, running = false))
    }

    @Test
    fun `it is not started when protection is switched off, when it runs already, or when something is missing`() {
        assertFalse(complete.startsGuard(switchedOn = false, running = false))
        assertFalse(complete.startsGuard(switchedOn = true, running = true))
        assertFalse(complete.startsGuard(switchedOn = false, running = true))
        for (missing in listOf(
            complete.copy(camera = false), complete.copy(face = false), complete.copy(lockPermission = false), complete.copy(phoneLock = false),
        )) {
            assertFalse("$missing", missing.startsGuard(switchedOn = true, running = false))
        }
    }

    @Test
    fun `the guard is started in exactly one of the sixty-four cases`() {
        val started = mutableListOf<String>()
        for (c in both) for (f in both) for (l in both) for (p in both) for (on in both) for (running in both) {
            if (Setup(c, f, l, p).startsGuard(switchedOn = on, running = running)) {
                started += "camera=$c face=$f permission=$l phoneLock=$p on=$on running=$running"
            }
        }
        assertEquals(listOf("camera=true face=true permission=true phoneLock=true on=true running=false"), started)
    }

    @Test
    fun `the app locks for its own settings only with protection on, the permission to lock and a lock on the phone`() {
        val locks = both.flatMap { on -> both.flatMap { permission -> both.map { phoneLock -> Triple(on, permission, phoneLock) } } }
            .filter { (on, permission, phoneLock) -> Setup.guardsItsSettings(on, permission, phoneLock) }
        assertEquals(listOf(Triple(true, true, true)), locks)
    }

    private val whatTheStepIsFor =
        "Face Security locks the screen. After that the phone's own PIN, pattern or password is what keeps a stranger out."

    @Test
    fun `on a phone with a lock the step only says what it is for`() {
        assertEquals(whatTheStepIsFor, Setup.phoneLockStep(phoneLock = true))
    }

    @Test
    fun `on a phone without one it says that locking would only turn the screen off, and that protection does not run`() {
        assertEquals(
            "$whatTheStepIsFor\n\nThis phone has none, so locking would only turn the screen off. " +
                "Protection does not run until it has one.",
            Setup.phoneLockStep(phoneLock = false),
        )
    }
}
