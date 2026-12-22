package io.github.adagioburner.facesecurity

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
    fun `opening a camera screen claims the camera before that screen shows`() {
        for (target in cameraScreens) {
            var screenWhenClaimed: Screen? = null
            lateinit var s: AppScreens
            s = AppScreens { if (it) screenWhenClaimed = s.screen }
            s.open(target)
            assertEquals("the claim must come while $target is not showing yet", Screen.Home, screenWhenClaimed)
            assertEquals(target, s.screen)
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
    fun `leaving the app closes the camera screen and hands the camera back`() {
        for (target in cameraScreens) {
            reported.clear()
            screens.open(target)
            screens.appStopped()
            assertEquals(Screen.Home, screens.screen)
            assertEquals(listOf(true, false), reported)
        }
    }

    @Test
    fun `leaving the app from the main screen changes nothing`() {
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
    fun `whatever happens, the camera is claimed exactly while a camera screen shows`() {
        val events: List<Pair<String, (AppScreens) -> Unit>> = listOf(
            "open Enroll" to { it.open(Screen.Enroll) },
            "open AddAngle" to { it.open(Screen.AddAngle) },
            "open Test" to { it.open(Screen.Test) },
            "close" to { it.close() },
            "app stopped" to { it.appStopped() },
        )
        // Every sequence of five events: 3125 of them.
        val length = 5
        var total = 1
        repeat(length) { total *= events.size }
        for (code in 0 until total) {
            var hasCamera = false
            var reports = 0
            val s = AppScreens {
                assertTrue("the same answer was reported twice", it != hasCamera)
                hasCamera = it
                reports++
            }
            val names = mutableListOf<String>()
            var rest = code
            repeat(length) {
                val (name, event) = events[rest % events.size]
                rest /= events.size
                names += name
                event(s)
                assertEquals("after $names", s.screen != Screen.Home, hasCamera)
                if (name == "close" || name == "app stopped") assertFalse("after $names", hasCamera)
            }
        }
    }
}
