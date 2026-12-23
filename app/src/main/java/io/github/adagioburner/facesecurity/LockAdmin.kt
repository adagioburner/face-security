package io.github.adagioburner.facesecurity

import android.app.KeyguardManager
import android.app.admin.DeviceAdminReceiver
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent

/** Device admin with a single policy, "lock the screen", used to lock when a stranger is seen. */
class LockAdmin : DeviceAdminReceiver() {

    /**
     * Someone is trying to switch Face Security off in Settings → Device admin apps. With
     * protection on, lock right away. To remove it yourself, turn protection off in the app first
     * (the app asks you to unlock), or use its "Turn off and uninstall" button.
     *
     * Not on a phone without a lock of its own, where that would only turn the screen off.
     */
    override fun onDisableRequested(context: Context, intent: Intent): CharSequence {
        if (Setup.guardsItsSettings(Prefs(context).armed, lockPermission = true, phoneLock = phoneHasLock(context))) {
            Stats.log("Locked: someone tried to remove the lock permission")
            lockNow(context)
        }
        return context.getString(R.string.admin_disable_warning)
    }

    companion object {
        fun component(context: Context) = ComponentName(context, LockAdmin::class.java)

        private fun dpm(context: Context) = context.getSystemService(DevicePolicyManager::class.java)

        fun isEnabled(context: Context): Boolean = dpm(context).isAdminActive(component(context))

        /**
         * Whether the phone has a PIN, pattern or password. [lockNow] rests on it: on a phone
         * without one it only turns the screen off.
         */
        fun phoneHasLock(context: Context): Boolean = context.getSystemService(KeyguardManager::class.java).isDeviceSecure

        /** Returns false if the app isn't an active device admin. Call it on the main thread. */
        fun lockNow(context: Context): Boolean {
            if (!isEnabled(context)) return false
            return try {
                dpm(context).lockNow()
                // The guard gives a fresh start after the app's own lock, wherever it came from.
                GuardService.appLockedPhone()
                true
            } catch (e: SecurityException) {
                false
            }
        }

        /** Gives up device admin, so the app can be uninstalled normally. */
        fun deactivate(context: Context) {
            if (isEnabled(context)) dpm(context).removeActiveAdmin(component(context))
        }

        /** The system screen with an "Activate" button. */
        fun activationIntent(context: Context): Intent =
            Intent(DevicePolicyManager.ACTION_ADD_DEVICE_ADMIN)
                .putExtra(DevicePolicyManager.EXTRA_DEVICE_ADMIN, component(context))
                .putExtra(
                    DevicePolicyManager.EXTRA_ADD_EXPLANATION,
                    context.getString(R.string.admin_explanation),
                )
    }
}
