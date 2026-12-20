package dev.nostos.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ManageSearch
import androidx.compose.material.icons.automirrored.rounded.List
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.input.KeyboardType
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
    var loading by remember { mutableStateOf<Job?>(null) }
    var models by remember { mutableStateOf(false) }
    var report by remember { mutableStateOf(false) }
    var saveAfterPick by remember { mutableStateOf(false) }
    var voiceAfterSave by remember { mutableStateOf(false) }
    var remove by remember { mutableStateOf(false) }
    var advanced by remember { mutableStateOf(false) }
    var checked by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val focus = LocalFocusManager.current
    val shorthand = p.base.isNotBlank() && "://" !in p.base
    val base = p.resolvedApi()
    val changed = original != null && (base.trimEnd('/') != original.base.trimEnd('/') || p.protocol != original.protocol)
    val saved = !changed && original != null && original.credential.isNotEmpty()
    var automatic by remember(changed) { mutableStateOf(original == null || changed) }
    val editing = !w.pendingEditor && loading == null
    val fallback = remember { generateSequence(1) { it + 1 }.map { "Server $it" }.first { name ->
        w.profiles.none { it.name.equals(name, true) }
    } }
    val input = p.copy(base = base, name = p.name.ifBlank { fallback })
    fun activeKey(): String? = if (!changed && original != null && !clearKey && key.isBlank()) null else key.trim()
    fun resetCatalog() {
        checked = false
        val prior = original?.takeIf { activeKey() == null && it.gatewayCatalogs == p.gatewayCatalogs }
        p = p.copy(catalog = prior?.catalog.orEmpty(), directory = prior?.directory ?: Directory())
        error = ""
    }
    fun finish(endpoint: Profile, voice: Boolean) {
        if (!service && endpoint.model.isBlank() && endpoint.catalog.isNotEmpty()) {
            saveAfterPick = true
            voiceAfterSave = voice
            models = true
            return
        }
        w.saveProfile(endpoint, activeKey()?.let { dev.nostos.data.KeyEdits().change(endpoint, null, it) } ?: dev.nostos.data.KeyEdits(), service) { error = it }
    }
    fun check(save: Boolean, voice: Boolean = false) {
        focus.clearFocus()
        error = ""
        if (save && (!automatic || checked)) {
            finish(input, voice)
            return
        }
        loading = scope.launch(start = CoroutineStart.LAZY) {
            try {
                val fetched = w.discover(input, activeKey()?.let { dev.nostos.data.KeyEdits().change(input, null, it) } ?: dev.nostos.data.KeyEdits())
                p = p.copy(catalog = fetched.catalog, directory = fetched.directory)
                checked = true
                if (save) finish(fetched, voice) else report = true
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                error = failure(e)
            } finally { loading = null }
        }
        loading?.start()
    }
    PageForm(if (original == null) "Connect an endpoint" else "Edit endpoint", { if (!w.pendingEditor) w.back() }, extra = {
        if (loading != null) TextButton({ loading?.cancel() }) { Text("Cancel") }
        else TextButton({ check(true) }, enabled = editing) { Text("Save") }
    }) {
        if (original == null) Text("One server can handle chat, transcription, speech and Realtime.", color = colors.onSurfaceVariant,
            style = fonts.bodyMedium)
        Field("Endpoint name", p.name, hint = fallback, enabled = editing) { p = p.copy(name = it.take(60)) }
        Field("Base URL", p.base, hint = "IP, host:port or https://ai.example/v1", keyboard = KeyboardType.Uri, enabled = editing,
            supporting = if (shorthand || p.gatewayCatalogs) "Will use $base" else "A bare address uses HTTPS and /v1. Custom prefixes stay fixed.") {
            p = p.withAddress(it).copy(gatewayCatalogs = false)
            key = ""
            checked = false
            error = ""
        }
        if (base.startsWith("http:", true) || p.trusted || shorthand && runCatching {
                Destination.privateAddress(Destination.parse(base, false).url.host)
            }.getOrDefault(false)) {
            Panel(color = colors.tertiaryContainer) {
                Toggle("Trust this LAN endpoint", p.trusted, (if (shorthand) "Use HTTP for this address. " else "") + Destination.WARNING, editing) {
                    if (shorthand) {
                        key = ""
                        p = p.withAddress(p.base).copy(model = "", gatewayCatalogs = p.gatewayCatalogs)
                        checked = false
                    }
                    p = p.copy(trusted = it)
                    error = ""
                }
            }
        }
        if (gatewayAddress(p.base)) Panel {
            Toggle("Gateway catalogs", p.gatewayCatalogs,
                "Use /v1. For a managed gateway, also read /api on this host without sending your key.", editing) { selected ->
                val next = p.copy(gatewayCatalogs = selected)
                p = if (next.resolvedApi().trimEnd('/') == base.trimEnd('/')) next else {
                    key = ""
                    next.copy(model = "", credential = "")
                }
                resetCatalog()
                if (selected) automatic = true
            }
        }
        LocalNetworkPermission(base, p.trusted)
        if (changed) Hint("A different address or protocol creates a separate profile. Check the model and enter a new key if needed.", warning = true)
        Field(if (saved) "Replace saved API key" else "API key (optional)", key, secret = true,
            enabled = editing && !clearKey, supporting = if (saved) "Leave blank to keep the saved key." else "Protected by Android Keystore.") {
            key = it
            resetCatalog()
        }
        if (saved) Panel { Toggle("Remove saved key", clearKey, enabled = editing) { clearKey = it; key = ""; resetCatalog() } }
        Panel {
            if (!checked) Toggle("Discover on save", automatic, "Read service and model lists from this address only.", editing) { automatic = it }
            Line(Icons.AutoMirrored.Rounded.ManageSearch, when {
                loading != null -> "Checking services…"
                p.directory.checked -> "Services & models"
                else -> "Discover services & models"
            }, if (p.directory.checked) "${p.catalog.size} models · ${p.directory.voiceCount} voice IDs"
                else "No prompts or recordings", editing, end = {
                if (loading != null) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                else Icon(Icons.Rounded.ChevronRight, null)
            }) { if (p.directory.checked) report = true else check(false) }
        }
        if (error.isNotEmpty()) {
            RevealResult(error) {
                Column {
                    Hint(error, error = true)
                    if (automatic && !checked && (service || p.model.isNotBlank()))
                        TextButton({ automatic = false; check(true) }, enabled = editing) { Text("Save without discovery") }
                }
            }
        }
        if (!service) {
            Section("Text protocol")
            Choices(Protocol.entries, p.protocol, { it.label }) { protocol ->
                if (editing && protocol != p.protocol) {
                    p = p.copy(protocol = protocol)
                    if (original?.credential?.isNotEmpty() == true) {
                        checked = false
                        p = p.copy(catalog = emptyList(), directory = Directory())
                    }
                }
            }
            Field("Model or agent ID", p.model, enabled = editing, hint = "Choose on save or enter an ID",
                trailing = {
                    Glyph(Icons.AutoMirrored.Rounded.List, "Browse chat models", editing, colors.primary) {
                        if (p.catalog.isEmpty()) check(false) else { saveAfterPick = false; models = true }
                    }
                }) { p = p.copy(model = it.take(384)) }
            Panel {
                Line(Icons.Rounded.Tune, "Request options", enabled = editing, end = {
                    Icon(if (advanced) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore, null)
                }) { advanced = !advanced }
                if (advanced) {
                    Toggle("Stream replies", p.stream, "Turn off for JSON-only servers.", editing) { p = p.copy(stream = it) }
                    if (p.stream && p.protocol == Protocol.Chat)
                        Toggle("Request usage", p.usage, "Adds stream_options.include_usage.", editing) { p = p.copy(usage = it) }
                }
            }
        }
        Panel { Toggle("Voice service only", service, "For a separate transcription, speech or Realtime server.", editing) { service = it } }
        Primary(if (service) "Save service" else if (original == null || changed) "Save & start chat" else "Save endpoint",
            Icons.Rounded.Check, editing, w.pendingEditor) { check(true) }
        if (!service && !w.addingService) OutlinedButton({ check(true, true) }, enabled = editing,
            modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp)) { Text("Save & set up voice") }
        if (original != null) {
            TextButton({ remove = true }, enabled = editing, modifier = Modifier.fillMaxWidth()) { Text("Remove endpoint", color = colors.error) }
        }
    }
    if (report) Sheet("Services & models", { report = false }) {
        Text(input.display(w.prefs.hideHosts) + " · ${p.catalog.size} models", style = fonts.bodyMedium, color = colors.onSurfaceVariant)
        if (!service && p.catalog.isNotEmpty()) {
            Primary("Choose a chat model", Icons.AutoMirrored.Rounded.List) {
                report = false
                saveAfterPick = false
                models = true
            }
        }
        ServiceReport(p)
        if (!service && !w.addingService) OutlinedButton({ report = false; check(true, true) },
            modifier = Modifier.fillMaxWidth().heightIn(min = 50.dp)) { Text("Save & set up voice") }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            TextButton({ report = false; check(false) }) { Text("Refresh") }
            TextButton({ report = false }) { Text("Done") }
        }
    }
    if (models) ModelList(input, close = { models = false }, hideHost = w.prefs.hideHosts) {
        p = p.copy(model = it)
        models = false
        if (saveAfterPick) finish(input.copy(model = it), voiceAfterSave)
    }
    if (remove && original != null) Confirm("Remove endpoint?", "The saved API key will be deleted. Remove its conversations first.",
        "Remove", { remove = false }, danger = true) {
        w.removeProfile(original)
        w.back()
    }
}

@Composable
fun ModelDetails(info: ModelInfo, close: () -> Unit) {
    fun flag(value: Boolean?) = when (value) { true -> "Yes"; false -> "No"; null -> "Unknown" }
    AlertDialog(onDismissRequest = close, title = { Text("Model details") }, text = {
        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(9.dp)) {
            Text(info.id, style = fonts.titleMedium)
            Section("Reported by server")
            if (info.services.isNotEmpty()) Text(info.services.joinToString(" · ") { it.label })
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
        ModelList(current, { list = false }, current = manual, hideHost = w.prefs.hideHosts) { manual = it; list = false }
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
                            chosen = w.refreshServices(current)
                            list = true
                        } catch (e: CancellationException) { throw e }
                        catch (e: Exception) { error = failure(e) }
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
