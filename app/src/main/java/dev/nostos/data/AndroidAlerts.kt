package dev.nostos.data

import android.Manifest
import android.annotation.SuppressLint
import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import dev.nostos.R
import dev.nostos.ReminderActivity
import dev.nostos.net.Problem
import kotlinx.coroutines.*

internal class AndroidAlerts(private val app: Context) : AlertPlatform {
    private val manager get() = app.getSystemService(NotificationManager::class.java)
        ?: throw Problem("Notifications are unavailable.")
    private val channel = "task-reminders"
    private val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT

    override fun enabled(): Boolean {
        if (Build.VERSION.SDK_INT >= 33 && app.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED) return false
        if (!manager.areNotificationsEnabled()) return false
        if (manager.getNotificationChannel(channel) == null) {
            manager.createNotificationChannel(NotificationChannel(channel, "Reminders", NotificationManager.IMPORTANCE_DEFAULT)
                .apply { description = "Local reminders you set in Nostos" })
        }
        return manager.getNotificationChannel(channel)?.importance?.let { it != NotificationManager.IMPORTANCE_NONE } == true
    }

    override fun next(at: Long?) {
        val alarm = app.getSystemService(AlarmManager::class.java) ?: throw Problem("Device alarms are unavailable.")
        val operation = PendingIntent.getBroadcast(app, 0, Intent(app, ReminderReceiver::class.java), flags)
        // One inexact alarm for the earliest task. No exact alarm privilege, wake lock or polling.
        if (at == null) alarm.cancel(operation)
        else alarm.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, operation)
    }

    @SuppressLint("MissingPermission")
    override fun post(item: Reminder): Boolean {
        if (!enabled()) return false
        val open = Intent(app, ReminderActivity::class.java)
            .putExtra("item", item.id).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        val intent = PendingIntent.getActivity(app, item.id, open, flags)
        fun notice() = Notification.Builder(app, channel).setSmallIcon(R.drawable.ic_reminder)
            .setCategory(Notification.CATEGORY_REMINDER).setContentTitle("Nostos reminder")
        val public = notice().setContentText("Unlock to see your task.").build()
        val notification = notice().setContentText(item.text)
            .setStyle(Notification.BigTextStyle().bigText(item.text)).setWhen(item.due)
            .setVisibility(Notification.VISIBILITY_PRIVATE).setPublicVersion(public)
            .setAutoCancel(true).setContentIntent(intent).setOnlyAlertOnce(true).build()
        manager.notify(channel, item.id, notification)
        return true
    }

    override fun dismiss(id: Int) = manager.cancel(channel, id)
}

/** This receiver never creates a workspace, performs inference or uses the network. */
class ReminderReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val app = context.applicationContext
        val token = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                History(app).use { Reminders(app, it).deliver() }
            } catch (_: Exception) {
                // Pending rows are rechecked on the next launch. Never reset a failed database.
            } finally {
                token.finish()
            }
        }
    }
}
