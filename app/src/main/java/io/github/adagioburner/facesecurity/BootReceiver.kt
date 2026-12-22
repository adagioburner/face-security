package io.github.adagioburner.facesecurity

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Android doesn't let an app start a camera service from the background (Android 14+),
 * so after a reboot or app update we only post a notification; tapping it re-arms.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (Prefs(context).armed) Notifications.rearm(context)
    }
}
