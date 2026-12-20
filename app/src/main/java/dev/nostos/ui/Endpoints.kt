package dev.nostos.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ManageSearch
import androidx.compose.material.icons.automirrored.rounded.List
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.nostos.*
import dev.nostos.core.*
import dev.nostos.net.*
import kotlinx.coroutines.*

@Composable
fun Endpoints(w: Workspace) {
    PageForm("Endpoints", w::back, extra = {
        Glyph(Icons.Rounded.Add, "Add endpoint", !w.busy) { w.editProfile() }
    }) {
        Text("Each conversation stays with the model and server you chose.", style = fonts.bodyMedium, color = colors.onSurfaceVariant)
        w.profiles.forEach { p ->
            Panel {
                Line(if (p.trusted) Icons.Rounded.LockOpen else Icons.Rounded.Lock, p.name,
                    p.base + "\n" + if (p.model.isEmpty()) "Voice service" else "${p.protocol.label} · ${p.model}",
                    enabled = !w.busy) { w.editProfile(p) }
            }
        }
        Primary("Add endpoint", Icons.Rounded.Add, !w.busy) { w.editProfile() }
    }
}

@Composable
fun EndpointEditor(w: Workspace) {
    val original = w.editing
    var p by remember { mutableStateOf(original ?: Profile()) }
    var key by remember { mutableStateOf("") }
    var clearKey by remember { mutableStateOf(false) }
    var service by remember { mutableStateOf(w.addingService || original != null && original.model.isEmpty()) }
    var error by remember { mutableStateOf("") }
    var loading by remember { mutableStateOf(false) }
    var models by remember { mutableStateOf(false) }
    var remove by remember { mutableStateOf(false) }
    var advanced by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val focus = LocalFocusManager.current
    val changed = original != null && (p.base.trimEnd('/') != original.base.trimEnd('/') || p.protocol != original.protocol)
    val saved = !changed && original != null && original.credential.isNotEmpty()
    val editing = !w.pendingEditor && !loading
    fun activeKey(): String? = if (saved && !clearKey && key.isEmpty()) null else key.trim()
    fun save() {
        focus.clearFocus()
        error = ""
        w.saveProfile(p, activeKey(), service) { error = it }
    }
    fun discover() {
        focus.clearFocus()
        error = ""
        loading = true
        scope.launch {
            try {
                val fetched = w.discover(p, activeKey())
                p = p.copy(catalog = fetched)
                models = true
            } catch (e: Exception) { error = failure(e) }
            finally { loading = false }
        }
    }
    PageForm(if (original == null) "Connect an endpoint" else "Edit endpoint", { if (!w.pendingEditor) w.back() }, extra = {
        TextButton({ save() }, enabled = editing) { Text("Save") }
    }) {
        if (original == null) Text("Use an OpenAI-compatible server. You can add more later.", color = colors.onSurfaceVariant,
            style = fonts.bodyMedium)
        Field("Endpoint name", p.name, hint = "Home server", enabled = editing) { p = p.copy(name = it.take(60)) }
        Field("Base URL", p.base, hint = "https://ai.example/v1", keyboard = KeyboardType.Uri, enabled = editing,
            supporting = "Include the API prefix. Routes are appended to this path.") {
            p = p.withAddress(it)
            if (key.isNotEmpty()) key = ""
            error = ""
        }
        if (p.base.trim().startsWith("http:", true) || p.trusted) {
            Panel(color = colors.tertiaryContainer) {
                Toggle("Trust this LAN endpoint", p.trusted, Destination.WARNING, editing) {
                    p = p.copy(trusted = it)
                    error = ""
                }
            }
        }
        LocalNetworkPermission(p.base, p.trusted)
        if (changed) Hint("A different address or protocol creates a separate profile. Check the model and enter a new key if needed.", warning = true)
        Field(if (saved) "Replace saved API key" else "API key (optional)", key, secret = true,
            enabled = editing && !clearKey, supporting = if (saved) "Leave blank to keep the saved key." else "Protected by Android Keystore.") {
            key = it
        }
        if (saved) Panel { Toggle("Remove saved key", clearKey) { clearKey = it; key = "" } }
        Panel { Toggle("Voice service only", service, "For a separate transcription, speech or Realtime server.", editing) { service = it } }
        if (!service) {
            Section("Text protocol")
            Choices(Protocol.entries, p.protocol, { it.label }) { if (editing) p = p.copy(protocol = it) }
            Field("Model or agent ID", p.model, enabled = editing, hint = "Enter manually or discover") { p = p.copy(model = it) }
            OutlinedButton({ discover() }, enabled = editing, modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp)) {
                if (loading) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                else Icon(Icons.AutoMirrored.Rounded.ManageSearch, null)
                Spacer(Modifier.width(10.dp))
                Text(if (loading) "Looking for models…" else "Discover models")
            }
            if (p.catalog.isNotEmpty()) {
                Panel { Line(Icons.Rounded.GppGood, "Model information", "${p.catalog.size} saved · last discovery") { models = true } }
            }
            Panel {
                Line(Icons.Rounded.Tune, "Request options", end = {
                    Icon(if (advanced) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore, null)
                }) { advanced = !advanced }
                if (advanced) {
                    Toggle("Stream replies", p.stream, "Turn off for JSON-only servers.") { p = p.copy(stream = it) }
                    if (p.stream && p.protocol == Protocol.Chat)
                        Toggle("Request usage", p.usage, "Adds stream_options.include_usage.") { p = p.copy(usage = it) }
                }
            }
        }
        if (error.isNotEmpty()) Hint(error, error = true)
        Primary(if (service) "Save service" else if (original == null || changed) "Save & start chat" else "Save endpoint",
            Icons.Rounded.Check, editing, w.pendingEditor) { save() }
        if (original != null) {
            TextButton({ remove = true }, modifier = Modifier.fillMaxWidth()) { Text("Remove endpoint", color = colors.error) }
        }
    }
    if (models) ModelList(p, close = { models = false }) {
        p = p.copy(model = it)
        models = false
    }
    if (remove && original != null) Confirm("Remove endpoint?", "The saved API key will be deleted. Remove its conversations first.",
        "Remove", { remove = false }, danger = true) {
        w.removeProfile(original)
        w.back()
    }
}

@Composable
fun ModelList(p: Profile, close: () -> Unit, pick: (String) -> Unit) {
    var filter by remember { mutableStateOf("") }
    var detail by remember { mutableStateOf<ModelInfo?>(null) }
    Sheet("Choose a model", close) {
        Text(p.display(), color = colors.onSurfaceVariant, style = fonts.bodyMedium)
        Field("Search models", filter) { filter = it }
        val found = remember(filter, p.catalog) { p.catalog.filter { it.id.contains(filter.trim(), ignoreCase = true) } }
        if (found.isEmpty()) Text("No matching models", style = fonts.bodyMedium)
        LazyColumn(Modifier.fillMaxWidth().heightIn(max = 400.dp).background(colors.surfaceContainerLowest, panelRound)) {
            items(found, key = { it.id }) { m ->
                val summary = buildList {
                    if (m.loaded == true) add("Loaded")
                    if (m.loaded == false) add("Not loaded")
                    m.context?.let { add(if (it > 4000) "${it / 1024}K context" else "$it context") }
                    if (m.image == true) add("Vision")
                    if (m.audio == true) add("Audio input")
                    if (m.reasoning == true) add("Reasoning")
                }
                Line(if (m.id == p.model) Icons.Rounded.CheckCircle else null, m.id, summary.joinToString(" · "), end = {
                    Glyph(Icons.Rounded.Info, "Details for ${m.id}", tint = colors.onSurfaceVariant) { detail = m }
                }) { pick(m.id) }
            }
        }
        Text("The server reports these capabilities. A model listing alone doesn’t verify them.",
            style = fonts.bodySmall, color = colors.onSurfaceVariant)
    }
    detail?.let { ModelDetails(it) { detail = null } }
}

@Composable
fun ModelDetails(info: ModelInfo, close: () -> Unit) {
    fun flag(value: Boolean?) = when (value) { true -> "Yes"; false -> "No"; null -> "Unknown" }
    AlertDialog(onDismissRequest = close, title = { Text("Model details") }, text = {
        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(9.dp)) {
            Text(info.id, style = fonts.titleMedium)
            Section("Reported by server")
            listOf("Vision" to info.image, "Audio input" to info.audio, "Reasoning" to info.reasoning,
                "Function calling" to info.tools, "Loaded" to info.loaded).forEach { (label, value) ->
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text(label); Text(flag(value), color = colors.primary)
                }
            }
            info.context?.let { Text("Context window · $it tokens") }
            if (info.alternate.isNotEmpty()) Text("Alternate server profile only · " + info.alternate.joinToString())
            if (info.serverTools.isNotEmpty()) Text("Remote tools · " + info.serverTools.joinToString())
            Section("Observed in this app")
            Text(info.observed.joinToString(" · ").ifEmpty { "No successful requests yet." })
            Text("A successful request can still ignore optional controls. Audio input does not imply Realtime or speech synthesis.", color = colors.onSurfaceVariant, style = fonts.bodySmall)
        }
    }, confirmButton = { TextButton(close) { Text("Done") } })
}

@Composable
fun ModelPicker(w: Workspace, close: () -> Unit) {
    var chosen by remember { mutableStateOf(w.profile?.takeIf { it.model.isNotBlank() } ?: w.selected ?: w.profiles.firstOrNull { it.model.isNotBlank() }) }
    var manual by remember(chosen?.id) { mutableStateOf(if (chosen?.id == w.chat?.profileId && w.chat?.realtime == false) w.chat?.model.orEmpty() else chosen?.model.orEmpty()) }
    var list by remember { mutableStateOf(false) }
    var loading by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    val scope = rememberCoroutineScope()
    val current = chosen
    if (list && current != null) {
        ModelList(current.copy(model = manual), { list = false }) { manual = it; list = false }
        return
    }
    Sheet("Model & endpoint", close) {
        if (w.messages.isNotEmpty() || w.chat?.draft?.isNotEmpty() == true)
            Hint("Changing the destination starts a new chat. This conversation stays where it is.", icon = Icons.Rounded.Shield)
        Panel {
            w.profiles.filter { it.model.isNotBlank() }.forEach { p ->
                Line(if (p.id == current?.id) Icons.Rounded.RadioButtonChecked else Icons.Rounded.RadioButtonUnchecked,
                    p.name, p.base + " · " + p.protocol.label, !loading, end = {}) { chosen = p }
            }
            Line(Icons.Rounded.Add, "Connect another endpoint", enabled = !loading) { close(); w.editProfile() }
        }
        if (current != null) {
            Field("Model or agent ID", manual) { manual = it }
            Panel {
                if (current.catalog.isNotEmpty()) Line(Icons.AutoMirrored.Rounded.List, "Browse saved models", "${current.catalog.size} available offline") { list = true }
                Line(Icons.Rounded.Sync, if (loading) "Checking…" else "Refresh models", "Contacts ${current.host()}", !loading) {
                    loading = true
                    error = ""
                    scope.launch {
                        try {
                            val items = w.discover(current, null)
                            w.refreshModels(current, items)
                            chosen = current.copy(catalog = items)
                            list = true
                        } catch (e: Exception) { error = failure(e) }
                        finally { loading = false }
                    }
                }
            }
            if (error.isNotEmpty()) Hint(error, error = true)
            Primary(if (current.id == w.chat?.profileId && manual == w.chat?.model) "Use this model" else "Start new chat",
                Icons.Rounded.Check, !loading && manual.isNotBlank() && !w.busy) { w.choose(current, manual); close() }
        }
    }
}
