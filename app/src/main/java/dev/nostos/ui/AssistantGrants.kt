package dev.nostos.ui

import android.Manifest
import android.app.NotificationManager
import android.os.Build
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import dev.nostos.Workspace
import dev.nostos.core.*

@Composable
internal fun LocationToggle(
    selected: Boolean, enabled: Boolean, yolo: Boolean, scope: String, change: (Boolean) -> Unit
) {
    AccessToggle(Ability.Location, selected, enabled, yolo, scope, change)
}

@Composable
internal fun AccessToggle(
    ability: Ability, selected: Boolean, enabled: Boolean, yolo: Boolean, scope: String, change: (Boolean) -> Unit
) {
    val context = LocalContext.current
    val location = ability == Ability.Location
    val alerts = ability == Ability.Reminder
    val permission = when (ability) {
        Ability.Location -> Manifest.permission.ACCESS_COARSE_LOCATION
        Ability.Agenda -> Manifest.permission.READ_CALENDAR
        Ability.Reminder -> Manifest.permission.POST_NOTIFICATIONS
        else -> error("No runtime permission for this tool")
    }
    fun granted() = if (alerts) context.getSystemService(NotificationManager::class.java)?.let {
        it.areNotificationsEnabled() && it.getNotificationChannel("task-reminders")?.importance != NotificationManager.IMPORTANCE_NONE
    } == true else context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED
    var hasPermission by remember { mutableStateOf(granted()) }
    var explaining by remember { mutableStateOf(false) }
    var denied by remember { mutableStateOf(false) }
    val currentChange by rememberUpdatedState(change)
    val currentEnabled by rememberUpdatedState(enabled)
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { result ->
        hasPermission = result && granted()
        denied = !hasPermission
        if (hasPermission && currentEnabled) currentChange(true)
    }
    LifecycleResumeEffect(context) {
        hasPermission = granted()
        if (hasPermission) denied = false
        onPauseOrDispose {}
    }
    Toggle(ability.title, selected, when {
        !enabled -> "Off in this profile."
        selected && !hasPermission -> "Android permission is off. Restore access below."
        location -> "Only when Nostos is open and a tool needs your position. $scope"
        else -> "${ability.detail} $scope"
    }, enabled) {
        if (it) explaining = true else change(false)
    }
    val about = if (alerts) "Reminders save tasks on this device and show their text in a notification. " +
        "Android may delay alerts. Use Clock for time-critical alarms. Turning off this tool keeps scheduled reminders."
    else if (location) "Nostos can share coordinates rounded to two decimal places with your model for local questions, " +
        "or with Open-Meteo for weather. A reply may mention your location. No background tracking."
    else "Android gives Nostos permission to read calendars. An enabled lookup shares times from visible calendars, " +
        "and titles when requested, with your model. Its reply may include these details. No calendar edits."
    if (explaining) Confirm(when {
        location -> "Use your approximate location?"
        alerts -> "Allow reminders?"
        else -> "Read your calendar?"
    }, about + "\n\n" + if (yolo) "YOLO is on. This tool can run without asking again."
            else "Nostos asks for each tool request.",
        "Continue", { explaining = false }) {
        if (granted()) change(true)
        else if (alerts && Build.VERSION.SDK_INT < 33) denied = true
        else ask.launch(permission)
    }
    if (enabled && (denied || selected && !hasPermission)) {
        if (alerts) NotificationSettings()
        else Line(if (location) Icons.Rounded.LocationOff else Icons.Rounded.Event,
            if (location) "Android location permission" else "Android calendar permission",
            if (location) "You can still look up weather by town." else "Calendar drafts work without read access.") {
            runCatching {
                context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}")))
            }.onFailure { denied = true }
        }
    }
}

@Composable
internal fun AbilityGroups(
    selected: Set<Ability>, available: Set<Ability> = Ability.entries.toSet(),
    enabled: Boolean = true, temporary: Boolean = false, change: (Set<Ability>) -> Unit
) {
    var open by remember { mutableStateOf<ToolGroup?>(null) }
    Panel {
        ToolGroup.entries.forEachIndexed { index, group ->
            val members = Ability.entries.filter { it.group == group && it in Ability.starter }
            val expanded = open == group
            val count = members.count { it in selected && it in available }
            val locked = group == ToolGroup.Organizer && temporary
            val (icon, about) = when (group) {
                ToolGroup.Live -> Icons.Rounded.Public to "Web search, weather, places"
                ToolGroup.Everyday -> Icons.Rounded.Schedule to "World clock, dates, units, battery"
                ToolGroup.Phone -> Icons.Rounded.Smartphone to "Apps, settings, clock, maps and drafts"
                ToolGroup.Organizer -> Icons.Rounded.Bookmarks to "Notes, to-do items and lists"
            }
            if (index > 0) Rule()
            Line(icon, group.title, if (locked) "Unavailable in temporary chats." else "$count of ${members.size} on · $about",
                enabled = !locked, end = {
                    if (!locked) Icon(if (expanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore, null)
                }) { open = if (expanded) null else group }
            if (expanded && !locked) members.forEach { ability ->
                Rule()
                Toggle(ability.title, ability in selected && ability in available,
                    if (ability !in available) "Off in this profile." else ability.detail,
                    enabled && ability in available) {
                    change(if (it) selected + ability else selected - ability)
                }
            }
        }
    }
}

@Composable
internal fun EnableAssistant(w: Workspace, owner: Profile, compact: Boolean = false) {
    var show by remember { mutableStateOf(false) }
    val policy = owner.settings.tools
    val chat = w.chat?.takeIf { it.profileId == owner.id }
    val label = if (compact) "Try assistant tools" else "Enable assistant tools"
    if (compact) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), horizontalArrangement = Arrangement.Center) {
            TextButton({ show = true }, enabled = !w.busy) {
                Icon(Icons.Rounded.AutoAwesome, null, Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text(label)
            }
            Glyph(Icons.Rounded.Close, "Dismiss tools suggestion") { w.tools(owner, policy.copy(offerAssistant = false)) }
        }
    } else Secondary(label, !w.busy) { show = true }
    if (show) Confirm("Enable assistant tools?",
        "Add live search with ${policy.searchProvider}, public page reads and saved-page search, weather and places with Open-Meteo, time and unit tools, battery, " +
            "Android actions and the local notebook for ${owner.name}${if (chat != null) " and this chat" else ""}. " +
            "Location, calendar reading and reminder alerts need separate permission.\n\n" +
            if (policy.yolo) "YOLO is on. Enabled tools can run without asking." else "You approve each tool request.",
        "Enable tools", { show = false }, policy.yolo) {
        w.enableStarter(owner)
    }
}
