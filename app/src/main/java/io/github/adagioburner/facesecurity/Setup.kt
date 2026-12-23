package io.github.adagioburner.facesecurity

/**
 * What protection needs before it can be started. Plain Kotlin: the app only fills it in.
 *
 * @param phoneLock the phone has a PIN, pattern or password. The app's lock rests on it: without
 *   one, locking only turns the screen off, and whoever holds the phone turns it on again.
 */
internal data class Setup(
    val camera: Boolean,
    val face: Boolean,
    val lockPermission: Boolean,
    val phoneLock: Boolean,
) {
    /** Everything is there, so protection can be started and the main screen shown. */
    val ready: Boolean get() = camera && face && lockPermission && phoneLock

    /** Whether to start the guard now: protection is switched on, everything is there, and it is not running yet. */
    fun startsGuard(switchedOn: Boolean, running: Boolean): Boolean = switchedOn && ready && !running

    companion object {
        /**
         * Whether the app locks the phone to keep its own settings safe: when it is opened, and
         * when someone sets out to remove its permission to lock. Only with protection switched
         * on, and only where a lock keeps someone out. On a phone without a lock of its own it
         * would turn the screen off and stop nobody.
         */
        fun guardsItsSettings(switchedOn: Boolean, lockPermission: Boolean, phoneLock: Boolean): Boolean =
            switchedOn && lockPermission && phoneLock

        /** What the setup step for the phone's own lock says. */
        fun phoneLockStep(phoneLock: Boolean): String {
            val what = "Face Security locks the screen. After that the phone's own PIN, pattern or password is what keeps a stranger out."
            return if (phoneLock) what
            else "$what\n\nThis phone has none, so locking would only turn the screen off. Protection does not run until it has one."
        }
    }
}
