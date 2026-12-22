package io.github.adagioburner.facesecurity

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AppScreensTest {

    /** Every change of "the app has the camera" that was reported, in order. */
    private val reported = mutableListOf<Boolean>()
    private val screens = AppScreens { reported += it }

    private val cameraScreens = listOf(Screen.Enroll, Screen.AddAngle, Screen.Test)

    @Test
    fun `starts on the main screen without claiming the camera`() {
        assertEquals(Screen.Home, screens.screen)
        assertTrue(reported.isEmpty())
    }

    @Test
    fun `opening a camera screen shows it and claims the camera`() {
        for (target in cameraScreens) {
            val claims = mutableListOf<Boolean>()
            val s = AppScreens { claims += it }
            s.open(target)
            assertEquals(target, s.screen)
            assertEquals(listOf(true), claims)
        }
    }

    @Test
    fun `finishing, cancelling or going back hands the camera back`() {
        for (target in cameraScreens) {
            reported.clear()
            screens.open(target)
            screens.close()
            assertEquals(Screen.Home, screens.screen)
            assertEquals(listOf(true, false), reported)
        }
    }

    @Test
    fun `stopping the activity closes the camera screen and hands the camera back`() {
        for (target in cameraScreens) {
            reported.clear()
            screens.open(target)
            screens.appStopped()
            assertEquals(Screen.Home, screens.screen)
            assertEquals(listOf(true, false), reported)
        }
    }

    @Test
    fun `stopping the activity on the main screen changes nothing`() {
        screens.appStopped()
        screens.close()
        assertEquals(Screen.Home, screens.screen)
        assertTrue(reported.isEmpty())
    }

    @Test
    fun `closing twice hands the camera back once`() {
        screens.open(Screen.Test)
        screens.close()
        screens.close()
        screens.appStopped()
        assertEquals(listOf(true, false), reported)
    }

    @Test
    fun `whatever happens, the right screen shows and the camera is claimed exactly while it is a camera screen`() {
        val events: List<Pair<String, Screen?>> = listOf(
            "open Enroll" to Screen.Enroll,
            "open AddAngle" to Screen.AddAngle,
            "open Test" to Screen.Test,
            "close" to null,
            "activity stopped" to null,
        )
        // Every sequence of five events: 3125 of them.
        val length = 5
        var total = 1
        repeat(length) { total *= events.size }
        for (code in 0 until total) {
            var hasCamera = false
            val s = AppScreens {
                assertTrue("the same answer was reported twice", it != hasCamera)
                hasCamera = it
            }
            val names = mutableListOf<String>()
            var rest = code
            repeat(length) {
                val (name, target) = events[rest % events.size]
                rest /= events.size
                names += name
                when (name) {
                    "close" -> s.close()
                    "activity stopped" -> s.appStopped()
                    else -> s.open(target!!)
                }
                val expected = target ?: Screen.Home
                assertEquals("screen after $names", expected, s.screen)
                assertEquals("camera after $names", expected != Screen.Home, hasCamera)
            }
        }
    }
}
