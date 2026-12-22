package io.github.adagioburner.facesecurity

/**
 * Who has the front camera: one of the app's own camera screens, or the background checks. Only
 * one of them can use it at a time, and the screens come first.
 *
 * Call everything here from the main thread. [onChange] runs each time the app takes the camera
 * or gives it back.
 */
internal class CameraHandover(private val onChange: () -> Unit) {

    /** True while one of the app's camera screens is open. Checks wait; protection stays on. */
    var appHasCamera = false
        private set

    private var timesClaimed = 0
    private var stopRunningCheck: (() -> Unit)? = null

    /** The app says that one of its camera screens opened ([on]) or that the last one closed. */
    fun setAppHasCamera(on: Boolean) {
        if (on == appHasCamera) return
        appHasCamera = on
        if (on) {
            timesClaimed++
            // A check in progress loses the camera now. End it, so it lets go before the screen binds.
            stopRunningCheck?.invoke()
            stopRunningCheck = null
        }
        onChange()
    }

    /** A background check's turn with the camera, from [beginCheck] to [endCheck]. */
    class Turn internal constructor(internal val timesClaimedBefore: Int)

    /**
     * A background check asks for the camera. Returns null while a camera screen has it. Otherwise
     * the check may bind the camera, and [stop] is called if a camera screen opens before [endCheck].
     */
    fun beginCheck(stop: () -> Unit): Turn? {
        if (appHasCamera) return null
        stopRunningCheck = stop
        return Turn(timesClaimed)
    }

    /**
     * The check is over. True means it had the camera to itself the whole time. False means a
     * camera screen opened meanwhile, even if it has closed again, so what the check saw is
     * incomplete and must not count.
     */
    fun endCheck(turn: Turn): Boolean {
        stopRunningCheck = null
        return timesClaimed == turn.timesClaimedBefore
    }
}
