package dev.nostos.ui

import android.Manifest
import android.app.DatePickerDialog
import android.app.NotificationManager
import android.app.TimePickerDialog
import android.content.Intent
import android.os.Build
import android.provider.Settings
import android.text.format.DateFormat
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.LifecycleResumeEffect
import dev.nostos.core.obj
import dev.nostos.net.failure
import dev.nostos.tools.ReminderTime
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle

internal fun dueLabel(due: Long): String = DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM, FormatStyle.SHORT)
    .format(Instant.ofEpochMilli(due).atZone(ZoneId.systemDefault()))

@Composable
internal fun NotificationSettings() {
    val context = LocalContext.current
    var error by remember { mutableStateOf(false) }
    Line(Icons.Rounded.NotificationsOff, "Android notification settings", "Allow notifications for reminders.") {
        runCatching {
            context.startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName))
        }.onFailure { error = true }
    }
    if (error) Hint("Open Android settings, then Apps, Nostos and Notifications.", error = true)
}

/** Setting a reminder manually grants no tool access. There is no model or network request. */
@Composable
internal fun ReminderPicker(due: Long?, enabled: Boolean, change: (Long?) -> Unit) {
    val context = LocalContext.current
    val notifications = remember(context) { context.getSystemService(NotificationManager::class.java) }
    fun allowed() = notifications != null && notifications.areNotificationsEnabled() &&
        notifications.getNotificationChannel("task-reminders")?.importance != NotificationManager.IMPORTANCE_NONE
    var granted by remember { mutableStateOf(allowed()) }
    var ask by remember { mutableStateOf(false) }
    var denied by remember { mutableStateOf(false) }
    var choosingDay by remember { mutableStateOf(false) }
    var choosingTime by remember { mutableStateOf<LocalDate?>(null) }
    var error by remember { mutableStateOf("") }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        granted = it && allowed()
        denied = !granted
        if (granted) choosingDay = true
    }
    LifecycleResumeEffect(context) {
        granted = allowed()
        if (granted) denied = false
        onPauseOrDispose {}
    }
    Panel {
        Line(Icons.Rounded.Notifications, if (due == null) "Add a reminder" else dueLabel(due),
            "Local notification · Android may delay delivery", enabled) {
            error = ""
            if (allowed()) choosingDay = true else ask = true
        }
        if (due != null) TextButton({ change(null) }, enabled = enabled) { Text("Remove reminder") }
        if (denied || due != null && !granted) NotificationSettings()
    }
    if (error.isNotBlank()) Hint(error, error = true)
    if (ask) Confirm("Show reminder notifications?",
        "Android will show the task text at the time you choose. Creating it here leaves assistant permissions unchanged.",
        "Continue", { ask = false }) {
        if (Build.VERSION.SDK_INT >= 33) permission.launch(Manifest.permission.POST_NOTIFICATIONS)
        else denied = true
    }
    if (choosingDay || choosingTime != null) {
        val start = remember(due) {
            if (due != null) Instant.ofEpochMilli(due).atZone(ZoneId.systemDefault())
            else java.time.ZonedDateTime.now().plusHours(1)
        }
        if (choosingDay) DisposableEffect(context) {
            val picker = DatePickerDialog(context, { _, year, month, day ->
                choosingTime = LocalDate.of(year, month + 1, day)
                choosingDay = false
            }, start.year, start.monthValue - 1, start.dayOfMonth)
            picker.datePicker.minDate = System.currentTimeMillis()
            picker.datePicker.maxDate = java.time.ZonedDateTime.now().plusYears(1).toInstant().toEpochMilli()
            picker.setOnCancelListener { choosingDay = false }
            picker.show()
            onDispose { picker.dismiss() }
        }
        choosingTime?.let { day ->
            DisposableEffect(context, day) {
                val picker = TimePickerDialog(context, { _, hour, minute ->
                    val time = day.atTime(hour, minute)
                    try {
                        val target = ReminderTime.at(obj("at" to time.toString()), Clock.systemDefaultZone())
                        change(target.toInstant().toEpochMilli())
                    } catch (e: Exception) { error = failure(e) }
                    choosingTime = null
                }, start.hour, start.minute, DateFormat.is24HourFormat(context))
                picker.setOnCancelListener { choosingTime = null }
                picker.show()
                onDispose { picker.dismiss() }
            }
        }
    }
}
