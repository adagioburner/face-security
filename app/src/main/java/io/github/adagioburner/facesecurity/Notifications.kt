package io.github.adagioburner.facesecurity

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat

object Notifications {
    const val CHANNEL_SERVICE = "service"
    const val CHANNEL_ALERTS = "alerts"
    const val ID_SERVICE = 1
    const val ID_REARM = 2
    const val ID_PROBLEM = 3
    const val ID_CHECKS = 4

    fun createChannels(context: Context) {
        val nm = context.getSystemService(NotificationManager::class.java)
        // Minimum importance: no sound, no status bar icon, collapsed at the bottom of the shade.
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_SERVICE, "Running", NotificationManager.IMPORTANCE_MIN).apply {
                setShowBadge(false)
            }
        )
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ALERTS, "Needs attention", NotificationManager.IMPORTANCE_DEFAULT)
        )
    }

    private fun openApp(context: Context, rearm: Boolean): PendingIntent =
        PendingIntent.getActivity(
            context, if (rearm) 1 else 0,
            Intent(context, MainActivity::class.java)
                .putExtra(MainActivity.EXTRA_REARM, rearm)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

    fun service(context: Context): Notification =
        NotificationCompat.Builder(context, CHANNEL_SERVICE)
            .setSmallIcon(android.R.drawable.ic_lock_lock)
            .setContentTitle("Face Security is active")
            .setContentIntent(openApp(context, rearm = false))
            .setOngoing(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .build()

    /** Protection is switched on and not running. Says what it takes to turn it back on: a tap, or first a lock on the phone. */
    fun rearm(context: Context) =
        post(context, ID_REARM, "Face Security is off", GuardPolicy.offNotice(LockAdmin.phoneHasLock(context)), rearm = true)

    fun problem(context: Context, text: String) = post(context, ID_PROBLEM, "Face Security can't lock", text, rearm = false)

    /** Checks keep failing. Taken away again with [cancel] when one works. */
    fun checksFail(context: Context, text: String) = post(context, ID_CHECKS, "Face Security can't check", text, rearm = false)

    private fun post(context: Context, id: Int, title: String, text: String, rearm: Boolean) {
        createChannels(context)
        val nm = context.getSystemService(NotificationManager::class.java)
        if (!nm.areNotificationsEnabled()) return
        nm.notify(
            id,
            NotificationCompat.Builder(context, CHANNEL_ALERTS)
                .setSmallIcon(android.R.drawable.ic_lock_lock)
                .setContentTitle(title)
                .setContentText(text)
                // The whole text when the notification is opened out, not only its first line.
                .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                .setContentIntent(openApp(context, rearm))
                .setAutoCancel(true)
                .build()
        )
    }

    fun cancel(context: Context, id: Int) =
        context.getSystemService(NotificationManager::class.java).cancel(id)
}
