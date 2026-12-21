package dev.nostos.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import dev.nostos.*
import dev.nostos.core.*
import dev.nostos.net.*

@Composable
fun OverrideSheet(w: Workspace, form: ServerForm, role: Service, close: () -> Unit) {
    val profile = form.profile.copy(base = form.effectiveBase)
    val existing = profile.settings.overrides[role]
    val normal = profile.copy(settings = profile.settings.copy(overrides = profile.settings.overrides - role))
    val fallback = runCatching { normal.resolve(role).url.encodedPath }.getOrDefault("/v1/${role.route}")
    var url by remember { mutableStateOf(existing?.url ?: fallback) }
    var lan by remember { mutableStateOf(existing?.trusted ?: false) }
    var key by remember { mutableStateOf(form.keys.value(role).orEmpty()) }
    var remove by remember { mutableStateOf(form.keys.value(role) == "") }
    var restore by remember { mutableStateOf(false) }
    var confirm by remember { mutableStateOf(false) }
    var tested by remember { mutableStateOf<Check?>(null) }
    val revised = if (restore) normal else profile.copy(settings = profile.settings.copy(
        overrides = profile.settings.overrides + (role to RouteOverride(url, lan))))
    val candidate = remember(revised, key, remove) {
        runCatching {
            val keys = if (restore || key.isBlank() && !remove) form.keys.without(role)
                else form.keys.change(revised, role, if (remove) "" else key)
            val pending = w.prepare(revised, keys)
            pending.resolve(role)
            pending to keys
        }
    }
    val updated = candidate.getOrNull()?.first
    val route = updated?.resolve(role)
    // The form can already contain a tested, pending key. Only the persisted
    // profile can tell us whether clearing the field will reuse a saved key.
    val saved = !restore && route != null && w.profiles.any { prior ->
        prior.id == profile.id && !prior.settings.overrides[role]?.credential.isNullOrBlank() &&
            runCatching { prior.resolve(role).scope.base }.getOrNull() == route.scope.base
    }
    val method = when (role) { Service.Models -> "GET"; Service.Realtime -> "WebSocket"; else -> "POST" }
    val dirty = restore || url != (existing?.url ?: fallback) || lan != (existing?.trusted ?: false) ||
        key != form.keys.value(role).orEmpty() || remove != (form.keys.value(role) == "")
    fun back() { if (dirty) confirm = true else close() }
    Sheet(role.label, ::back) {
        if (!restore) {
            Field("Request path or full URL", url, hint = fallback, keyboard = KeyboardType.Uri) {
                url = it.take(2048)
                lan = false
                key = ""
                remove = false
                tested = null
            }
            if (url.startsWith("http://") || url.startsWith("ws://") || (url.startsWith("/") && profile.trusted) || lan)
                Panel {
                    Toggle("Trust this unencrypted route", lan, Destination.WARNING) {
                        lan = it; tested = null
                    }
                }
            Field(if (saved) "Replace route key" else "Route key (optional)", key, secret = true, enabled = !remove,
                supporting = if (saved) "Leave blank to keep the saved route key." else "Overrides never inherit the server key.") {
                key = it.take(8192)
                tested = null
            }
            if (saved) Panel { Toggle("Remove route key", remove) { remove = it; key = ""; tested = null } }
            TextButton({ restore = true; tested = null }) { Text("Restore $fallback") }
        } else Caption("The server’s default path and credential will apply to this service.")
        Section("Request preview")
        if (route == null) Hint(candidate.exceptionOrNull()?.let(::failure) ?: "Check this route.", error = true)
        else {
            Panel {
                Column(Modifier.padding(16.dp)) {
                    Text(method, style = fonts.labelLarge, color = colors.primary)
                    Text(route.address(role == Service.Realtime), style = fonts.bodyLarge)
                }
                Rule()
                Line(title = "API key", detail = when {
                    route.credential.isBlank() -> "None sent"
                    restore -> "Server key"
                    key.isNotEmpty() -> "Edited route key"
                    else -> "Saved route key"
                })
            }
            LocalNetworkPermission(route.scope.base, route.scope.plain)
            val selectable = role == Service.Models || updated.selection(role).isNotEmpty()
            when {
                role == Service.Speech && updated.settings.voice.streamSpeech ->
                    Hint("Disable the legacy speech socket before overriding HTTP speech.", warning = true)
                role == Service.Transcription && updated.settings.voice.chatAudio ->
                    Caption("Transcription uses Chat audio. This HTTP route stays inactive.")
                !selectable || updated.provider(role, w.profiles)?.id != updated.id ->
                    Caption("Select a model on this server to test the route.")
                else -> key(updated.binding(role)) {
                    val state = tested?.let { w.addCheck(updated, it) } ?: updated
                    TestControls(w, state, candidate.getOrThrow().second, only = role) { tested = it }
                }
            }
        }
        Primary(if (restore) "Use server default" else "Save override",
            enabled = updated != null && (restore || role != Service.Speech || !profile.settings.voice.streamSpeech)) {
            val (fresh, changes) = candidate.getOrThrow()
            val changed = fresh.settings.overrides[role] != profile.settings.overrides[role]
            val invalidated = if (!changed) fresh else {
                val clean = fresh.clearObservations()
                val kept = fresh.currentChecks(w.profiles)
                clean.copy(settings = clean.settings.copy(checks = kept),
                    catalog = if (role == Service.Models) emptyList() else clean.catalog,
                    directory = if (role == Service.Models) Directory() else clean.directory)
            }
            form.keys = changes
            form.profile = tested?.let { w.addCheck(invalidated, it) } ?: invalidated
            close()
        }
        Caption("Apply the profile to keep these changes. A new chat destination is saved separately.")
    }
    if (confirm) Confirm("Discard this route edit?", "The saved route will stay unchanged.", "Discard", { confirm = false }, true, close)
}
