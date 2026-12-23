package io.github.adagioburner.facesecurity

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CameraHandoverTest {

    private var changes = 0
    private var stops = 0
    private val handover = CameraHandover { changes++ }

    private fun beginCheck() = handover.beginCheck { stops++ }

    @Test
    fun `a check gets the camera when no camera screen is open, and keeps it to itself`() {
        val turn = beginCheck()
        assertNotNull(turn)
        assertTrue(handover.endCheck(turn!!))
        assertEquals(0, stops)
    }

    @Test
    fun `a check is refused while a camera screen is open`() {
        handover.setAppHasCamera(true)
        assertTrue(handover.appHasCamera)
        assertNull(beginCheck())
    }

    @Test
    fun `checks get the camera again once the camera screen has closed`() {
        handover.setAppHasCamera(true)
        handover.setAppHasCamera(false)
        assertFalse(handover.appHasCamera)
        val turn = beginCheck()
        assertNotNull(turn)
        assertTrue(handover.endCheck(turn!!))
    }

    @Test
    fun `a camera screen that opens during a check stops it at once, and the check does not count`() {
        val turn = beginCheck()!!
        handover.setAppHasCamera(true)
        assertEquals(1, stops)
        assertFalse(handover.endCheck(turn))
    }

    @Test
    fun `a check does not count even when the camera screen has closed again before the check ends`() {
        val turn = beginCheck()!!
        handover.setAppHasCamera(true)
        handover.setAppHasCamera(false)
        assertFalse(handover.endCheck(turn))
    }

    @Test
    fun `a check is stopped only once, however often camera screens open during it`() {
        val turn = beginCheck()!!
        handover.setAppHasCamera(true)
        handover.setAppHasCamera(false)
        handover.setAppHasCamera(true)
        assertEquals(1, stops)
        assertFalse(handover.endCheck(turn))
    }

    @Test
    fun `a camera screen that opens after a check has ended stops nothing`() {
        val turn = beginCheck()!!
        assertTrue(handover.endCheck(turn))
        handover.setAppHasCamera(true)
        assertEquals(0, stops)
    }

    @Test
    fun `the check after an interrupted one counts again`() {
        val first = beginCheck()!!
        handover.setAppHasCamera(true)
        handover.endCheck(first)
        handover.setAppHasCamera(false)

        val second = beginCheck()!!
        assertTrue(handover.endCheck(second))
        assertEquals(1, stops)
    }

    @Test
    fun `the listener hears each change once and no repeats`() {
        handover.setAppHasCamera(false)
        assertEquals(0, changes)
        handover.setAppHasCamera(true)
        handover.setAppHasCamera(true)
        assertEquals(1, changes)
        handover.setAppHasCamera(false)
        handover.setAppHasCamera(false)
        assertEquals(2, changes)
    }
}
