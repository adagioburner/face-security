package io.github.adagioburner.facesecurity

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

internal enum class Screen { Home, Enroll, AddAngle, Test }

/**
 * Which screen is showing, and with it who has the camera.
 *
 * The camera screens (registering a face, adding an angle, testing) need the camera for
 * themselves, so background checks wait while one is open. Protection is not switched off for
 * them. Every way out of a camera screen hands the camera back at once: finishing, Cancel, Back,
 * and the activity being stopped.
 *
 * [setAppHasCamera] is told each time the answer changes.
 */
internal class AppScreens(private val setAppHasCamera: (Boolean) -> Unit) {

    var screen by mutableStateOf(Screen.Home)
        private set

    fun open(target: Screen) = show(target)

    /** Finished, cancelled or Back: return to the main screen. */
    fun close() = show(Screen.Home)

    /**
     * The activity was stopped: the Home button, a switch to another app, or the screen going
     * off. A camera screen does not stay open behind that, because checks must go on while the
     * owner is away from the app. In split-screen and similar modes the activity is not stopped,
     * so a camera screen stays open, and checks wait, for as long as it is visible.
     */
    fun appStopped() = show(Screen.Home)

    private fun show(target: Screen) {
        val hadCamera = screen != Screen.Home
        val needsCamera = target != Screen.Home
        if (needsCamera != hadCamera) setAppHasCamera(needsCamera)
        screen = target
    }
}
