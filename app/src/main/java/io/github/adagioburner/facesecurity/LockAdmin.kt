package io.github.adagioburner.facesecurity

import android.app.admin.DeviceAdminReceiver
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent

/** Device admin with a single policy, "lock the screen", used to lock when a stranger is seen. */
class LockAdmin : DeviceAdminReceiver() {

    companion object {
        fun component(context: Context) = ComponentName(context, LockAdmin::class.java)

        private fun dpm(context: Context) = context.getSystemService(DevicePolicyManager::class.java)

        fun isEnabled(context: Context): Boolean = dpm(context).isAdminActive(component(context))

        /** Returns false if the app isn't an active device admin. */
        fun lockNow(context: Context): Boolean {
            if (!isEnabled(context)) return false
            return try {
                dpm(context).lockNow()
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
