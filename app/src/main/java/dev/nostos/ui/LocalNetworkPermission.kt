package dev.nostos.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Lan
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.core.net.toUri
import androidx.lifecycle.compose.LifecycleResumeEffect
import dev.nostos.net.Destination

/** Android's nearby-device permission is separate from our per-profile HTTP opt-in. */
@Composable
fun LocalNetworkPermission(base: String? = null, trusted: Boolean = false) {
    if (Build.VERSION.SDK_INT < 37) return
    if (base != null && !remember(base,trusted) {
            runCatching { Destination.parse(base,trusted).localNetwork }.getOrDefault(false)
        }) return
    val context = LocalContext.current
    val permission = Manifest.permission.ACCESS_LOCAL_NETWORK
    fun granted() = context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED
    var allowed by remember { mutableStateOf(granted()) }
    var denied by remember { mutableStateOf(false) }
    val launch = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        allowed = it
        denied = !it
    }
    LifecycleResumeEffect(Unit) {
        allowed = granted()
        onPauseOrDispose {}
    }
    if (allowed && base != null) return
    Panel {
        Line(Icons.Rounded.Lan, when {
            allowed -> "Local network access is on"
            denied -> "Open Android permissions"
            else -> "Allow local network access"
        }, if (allowed) "Manage Android permissions for servers on your network."
            else "Android requires Nearby devices access to reach local servers. Nostos only connects to endpoints you choose.") {
            if (allowed || denied) {
                context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, "package:${context.packageName}".toUri()))
            } else launch.launch(permission)
        }
    }
}
