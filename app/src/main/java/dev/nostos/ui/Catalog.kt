package dev.nostos.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.List
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.unit.dp
import dev.nostos.Workspace
import dev.nostos.core.*
import dev.nostos.net.failure
import kotlinx.coroutines.*

private fun Profile.report(service: Service): String {
    val count = catalog.count { it.evidence(service) == Evidence.Used || it.evidence(service) == Evidence.Reported }
    val possible = catalog.count { it.evidence(service) == Evidence.Hint }
    val alternate = catalog.count { it.evidence(service) == Evidence.Alternate }
    val other = if (service == Service.Chat || service == Service.Responses)
        catalog.count { it.matches(service) && it.evidence(service) == Evidence.Unknown } else 0
    return buildList {
        if (used(service)) add("Used here")
        else if (service in directory.reported || count > 0) add("Reported")
        if (count > 0) add(if (count == 1) "1 model" else "$count models")
        if (alternate > 0) add(if (alternate == 1) "1 alternate profile" else "$alternate alternate profiles")
        if (possible > 0) add("$possible by name")
        directory.gateway?.let { hints ->
            if (service == Service.Transcription) {
                if (hints.transcriptionReady == false) add("Not ready")
                if (hints.transcriptionReady == true) add("Reports ready")
            }
            if (service == Service.Speech) {
                if (hints.speechAvailable == false) add("Catalog unavailable")
                if (hints.catalogIds.isNotEmpty()) {
                    add(if (hints.catalogIds.size == 1) "1 catalog ID" else "${hints.catalogIds.size} catalog IDs")
                    if (!used(service)) add("Route unconfirmed")
                }
                if (hints.streamIds.isNotEmpty()) add("${hints.streamIds.size} other stream IDs")
            }
        }
        if (other > 0 && count == 0) add(if (other == 1) "1 candidate" else "$other candidates")
    }.joinToString(" · ").ifEmpty { "Unconfirmed" }
}

@Composable
fun ServiceReport(profile: Profile) {
    val roles = remember(profile) {
        listOf(Service.Chat, Service.Responses, Service.ChatAudio, Service.Transcription, Service.Speech, Service.Realtime)
            .map { it to profile.report(it) }
            .filterNot { (s, status) -> s == Service.ChatAudio && status == "Unconfirmed" }
    }
    Panel {
        roles.forEachIndexed { index, (service, status) ->
            if (index > 0) HorizontalDivider(Modifier.padding(horizontal = 16.dp), color = colors.outlineVariant)
            val icon = when (service) {
                Service.Chat -> Icons.Rounded.Forum
                Service.Responses -> Icons.Rounded.AutoAwesome
                Service.ChatAudio -> Icons.Rounded.Hearing
                Service.Transcription -> Icons.Rounded.Mic
                Service.Speech -> Icons.Rounded.RecordVoiceOver
                else -> Icons.Rounded.GraphicEq
            }
            Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Icon(icon, null, tint = colors.primary, modifier = Modifier.size(22.dp))
                Column(Modifier.weight(1f)) {
                    Text(service.label, style = fonts.titleSmall)
                    Text("/${service.route}", style = fonts.bodySmall, color = colors.onSurfaceVariant)
                }
                Text(status, Modifier.weight(.9f), style = fonts.labelMedium,
                    textAlign = androidx.compose.ui.text.style.TextAlign.End,
                    color = if (status == "Unconfirmed") colors.onSurfaceVariant else colors.primary)
            }
        }
    }
    Text("Candidates and alternate profiles need testing. Unconfirmed routes can still work with a manual ID.",
        color = colors.onSurfaceVariant, style = fonts.bodySmall)
}

@Composable
fun CatalogField(
    w: Workspace, profile: Profile?, service: Service, label: String, value: String,
    hint: String = "", supporting: String = "", voiceFor: String? = null, refresh: Boolean = true, change: (String) -> Unit,
) {
    var browsing by remember(profile?.id, service) { mutableStateOf(false) }
    val focus = LocalFocusManager.current
    val eligible = remember(profile, service, voiceFor) {
        if (voiceFor != null) profile?.voicesFor(service, voiceFor)?.size ?: 0
        else profile?.let { p ->
            (p.catalog.filter { it.matches(service) }.map { it.id } +
                p.directory.gateway?.candidates(service).orEmpty()).distinct().size
        } ?: 0
    }
    val noun = if (voiceFor == null) "models" else "voices"
    val action = "Browse ${service.label.lowercase()} $noun"
    val hints = profile?.directory?.gateway
    val context = when {
        hints == null || voiceFor != null -> ""
        service == Service.Transcription && hints.transcriptionReady == false -> "The server reports transcription is not ready."
        service == Service.Transcription && hints.transcriptionBackend.isNotBlank() ->
            "Backend · ${hints.transcriptionBackend}. The server may expect a different request ID."
        service == Service.Speech && value in hints.streamIds -> "Streaming ID. Preview it here to check WAV synthesis."
        service == Service.Speech && value in hints.catalogIds -> "Catalog ID. Preview it to check synthesis on this route."
        service == Service.Speech && hints.speechAvailable == false -> "The server reports speech is unavailable."
        else -> ""
    }
    val note = when {
        profile == null -> "Choose a server first."
        eligible > 0 -> "$eligible listed · Tap the list to choose."
        profile.directory.checked -> "No matches reported. You can enter an ID."
        else -> if (refresh) "Open the list to discover $noun." else "Enter an ID or choose from the list."
    }
    Field(label, value, hint = hint, supporting = listOf(supporting, context, note).filter { it.isNotBlank() }.joinToString(" "),
        trailing = {
            Glyph(Icons.AutoMirrored.Rounded.List, action, enabled = profile != null, tint = colors.primary) {
                focus.clearFocus()
                browsing = true
            }
        }, change = change)
    if (browsing && profile != null) ModelList(profile, close = { browsing = false }, service = service,
        current = value, voiceFor = voiceFor, workspace = w.takeIf { refresh }, hideHost = w.prefs.hideHosts) {
        change(it)
        browsing = false
    }
}

/** The same cached and searchable list serves chat, each voice model, and the distinct voice IDs. */
@Composable
fun ModelList(
    p: Profile, close: () -> Unit, service: Service = p.protocol.service, current: String = p.model,
    voiceFor: String? = null, workspace: Workspace? = null, hideHost: Boolean = false,
    pick: (String) -> Unit,
) {
    var filter by remember { mutableStateOf("") }
    var detail by remember { mutableStateOf<ModelInfo?>(null) }
    var all by remember { mutableStateOf(false) }
    var loading by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    val scope = rememberCoroutineScope()
    val text = service == Service.Chat || service == Service.Responses
    val voices = remember(p, service, voiceFor) { p.voicesFor(service, voiceFor.orEmpty()) }
    val hints = p.directory.gateway
    val candidates = if (voiceFor == null) hints?.candidates(service).orEmpty() else emptyList()
    val catalog = remember(p, service, voiceFor, current) {
        val list = if (voiceFor == null) {
            (p.catalog + candidates.map { ModelInfo(it) }).distinctBy { it.id }
                .sortedBy { it.evidence(service).ordinal }
        } else voices.map { ModelInfo(it.id) }
        if (current.validId() && list.none { it.id == current }) listOf(ModelInfo(current)) + list else list
    }
    val matches = remember(catalog, current, service, voiceFor) {
        if (voiceFor != null) catalog else catalog.filter { it.id == current || it.id in candidates || it.matches(service) }
    }
    val title = when {
        voiceFor != null -> "Choose a voice"
        text -> "Choose a model"
        else -> "${service.label} model"
    }
    Sheet(title, close) {
        Text(p.display(hideHost), color = colors.onSurfaceVariant, style = fonts.bodyMedium)
        if (workspace != null) {
            Panel {
                Line(Icons.Rounded.Sync, if (loading) "Checking services…" else "Refresh services & models",
                    "Contacts this server only", !loading) {
                    loading = true
                    error = ""
                    scope.launch {
                        try { workspace.refreshServices(p) }
                        catch (e: CancellationException) { throw e }
                        catch (e: Exception) { error = failure(e) }
                        finally { loading = false }
                    }
                }
            }
            if (error.isNotEmpty()) Hint(error, error = true)
        }
        if (voiceFor == null && matches.size != catalog.size) {
            Choices(listOf(false, true), all, { if (it) "All models · ${catalog.size}" else "Matches · ${matches.size}" }) { all = it }
        }
        if (catalog.isNotEmpty()) Field(if (voiceFor == null) "Search models" else "Search voices", filter) { filter = it }
        val found = remember(filter, catalog, matches, all) {
            (if (all) catalog else matches).filter { it.id.contains(filter.trim(), ignoreCase = true) }
        }
        if (found.isEmpty()) {
            Text(when {
                filter.isNotBlank() -> "No matches for this search."
                voiceFor != null -> "No voices listed. Enter a voice ID manually or leave it blank for the server default."
                catalog.isNotEmpty() -> "No model advertises this role. Check All models or enter an ID manually."
                else -> "No models listed. You can enter an ID manually."
            }, style = fonts.bodyMedium)
        } else LazyColumn(Modifier.fillMaxWidth().heightIn(max = 400.dp).background(colors.surfaceContainerLowest, panelRound)) {
            items(found, key = { it.id }) { m ->
                val summary = buildList {
                    if (voiceFor != null) add(when (voices.find { it.id == m.id }?.used) {
                        true -> Evidence.Used.label
                        false -> if (service == Service.Speech && voiceFor == hints?.defaultSpeech &&
                            m.id == hints?.defaultVoice) "Server default" else Evidence.Reported.label
                        null -> Evidence.Configured.label
                    })
                    else {
                        val evidence = m.evidence(service)
                        if (evidence != Evidence.Unknown) add(evidence.label)
                        else if (m.id in candidates) add(when {
                            service == Service.Transcription -> "Backend name · Check request ID"
                            m.id in hints?.catalogIds.orEmpty() -> "Catalog ID · Preview first"
                            else -> "Streaming ID · Preview first"
                        })
                        else if (m.id == current) add(Evidence.Configured.label)
                        else if (!text || all) add(m.services.joinToString { it.label }.ifEmpty { Evidence.Unknown.label })
                        if (m.preferred || service == Service.Chat && hints?.preferred == m.id) add("Server preference")
                        if (service == Service.Speech && hints?.defaultSpeech == m.id) add("Server default")
                        if (m.loaded == true) add("Loaded")
                        if (m.loaded == false) add("Not loaded")
                        m.context?.let { add(if (it > 4000) "${it / 1024}K context" else "$it context") }
                        if (m.image == true) add("Vision")
                        if (m.audio == true) add("Audio input")
                        if (m.reasoning == true) add("Reasoning")
                    }
                }
                Line(if (m.id == current) Icons.Rounded.CheckCircle else null, m.id, summary.joinToString(" · "), end = {
                    if (voiceFor == null) Glyph(Icons.Rounded.Info, "Details for ${m.id}", tint = colors.onSurfaceVariant) { detail = m }
                }) { pick(m.id) }
            }
        }
        Text(if (candidates.isNotEmpty() && service == Service.Speech)
            "These IDs may include aliases. Preview to check this server’s speech endpoint."
            else "Only “Used here” indicates a successful request. A server may ignore optional settings.",
            style = fonts.bodySmall, color = colors.onSurfaceVariant)
        TextButton(close, Modifier.align(Alignment.End)) { Text("Enter manually") }
    }
    detail?.let { ModelDetails(it) { detail = null } }
}
