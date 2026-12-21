package dev.nostos.ui

import android.content.Intent
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.FactCheck
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.*
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import dev.nostos.*
import dev.nostos.Section as PrefPage
import dev.nostos.core.*
import dev.nostos.data.recordingsToRemove
import dev.nostos.net.*
import java.util.Locale

@Composable
fun Settings(w: Workspace) {
    when (w.section) {
        PrefPage.Overview -> Overview(w)
        PrefPage.Appearance -> PageForm("Appearance", w::back) {
            val p = w.prefs
            Box(Modifier.fillMaxWidth().padding(vertical = 8.dp), contentAlignment = Alignment.Center) {
                Beacon(Modifier.size(140.dp))
            }
            Section("Theme")
            Choices(Appearance.entries, p.appearance, { it.label }) { w.preferences(p.copy(appearance = it)) }
            Caption("Applies to chat, voice and the Android assistant.")
            Panel {
                Toggle("Dynamic colour", p.dynamic, "Use the Android system palette for controls and surfaces.") {
                    w.preferences(p.copy(dynamic = it))
                }
            }
        }
        PrefPage.Privacy -> Privacy(w)
        PrefPage.Chat -> ChatPreferences(w)
        PrefPage.About -> About(w)
    }
}

private class SettingLink(val icon: ImageVector, val title: String, val words: String, val open: () -> Unit)

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Overview(w: Workspace) {
    val server = w.selected
    var search by remember { mutableStateOf(false) }
    var query by remember { mutableStateOf("") }
    var tests by remember { mutableStateOf(false) }
    var retest by remember { mutableStateOf(false) }
    val focus = remember { FocusRequester() }
    fun leaveSearch() { search = false; query = "" }
    BackHandler(search, ::leaveSearch)
    val main = listOf(
        SettingLink(Icons.Rounded.Dns, "Servers & models", "endpoint connection server profile defaults switch") { w.navigate(Page.Endpoints) },
        SettingLink(Icons.Rounded.GraphicEq, "Voice & dictation", "mic push talk hands free interrupt on device transcribe microphone") { w.navigate(Page.VoiceSetup) },
        SettingLink(Icons.Rounded.AutoAwesome, "Default assistant", "android gesture shortcut permission") { w.navigate(Page.Assistant) },
        SettingLink(Icons.Rounded.ChatBubbleOutline, "Chat preferences", "instructions enter send prompts") { w.section = PrefPage.Chat },
        SettingLink(Icons.Rounded.Contrast, "Appearance", "theme system dark light dynamic colour color") { w.section = PrefPage.Appearance },
        SettingLink(Icons.Rounded.Tune, "Tools & MCP", "permissions yolo calculator clock wikipedia network web search actions") { w.navigate(Page.Tools) },
        SettingLink(Icons.Rounded.Shield, "Privacy & data", "audio usage recordings delete storage temporary recent preview hide host lan permission") { w.section = PrefPage.Privacy },
        SettingLink(Icons.Rounded.Info, "About Nostos", "help issues github license agpl version") { w.section = PrefPage.About }
    )
    val extra = buildList {
        add(SettingLink(Icons.Rounded.Hearing, "Listening", "pause sensitivity quick balanced relaxed local test") {
            w.navigate(Page.VoiceSetup); w.listeningRequested = true
        })
        if (server != null) {
            add(SettingLink(Icons.Rounded.Cable, "Advanced routes", "path url http https API key port network") {
                w.editProfile(server); w.editor().go(FormPage.Routes)
            })
            add(SettingLink(Icons.AutoMirrored.Rounded.FactCheck, "Test services", "last test errors results") { tests = true })
            for (role in server.mainRoles()) {
                val words = when (role) {
                    Service.Speech -> "voice output speech synthesis tts wav pcm websocket"
                    Service.Chat, Service.Responses -> "chat completions responses stream reasoning"
                    Service.Realtime -> "realtime session call socket"
                    else -> "transcription stt speech to text dictation"
                }
                add(SettingLink(Icons.Rounded.Tune, "${server.roleTitle(role)} model", words + " " + server.selection(role)) {
                    val provider = server.provider(role, w.profiles)
                    if (provider != null && provider.id != server.id) w.navigate(Page.VoiceSetup, server)
                    else w.editProfile(server, role)
                })
            }
        }
    }
    PageForm("Settings", { if (search) leaveSearch() else w.back() }, extra = {
        Glyph(if (search) Icons.Rounded.Close else Icons.Rounded.Search, if (search) "Close search" else "Search settings") {
            if (search) leaveSearch() else search = true
        }
    }) {
        if (search) {
            LaunchedEffect(Unit) { focus.requestFocus() }
            Field("Search settings", query, Modifier.focusRequester(focus)) { query = it }
            val entries = (main + extra).filter { (it.title + " " + it.words).contains(query.trim(), true) }
            if (entries.isEmpty()) Caption("No settings found. Try “voice”, “server” or “storage”.")
            else LinkGroup(entries)
        } else {
            if (server == null) Panel {
                Line(Icons.Rounded.Add, "Connect a server", "Use your own models for chat and voice.") {
                    if (w.profiles.isEmpty()) w.editProfile() else w.navigate(Page.Endpoints)
                }
            } else Panel {
                Column(Modifier.padding(horizontal = 16.dp, vertical = 6.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(server.name, style = fonts.titleLarge,
                            modifier = Modifier.weight(1f).clickable(onClickLabel = "Edit server") { w.editProfile(server) })
                        TextButton({ w.navigate(Page.Endpoints) }) { Text("Switch") }
                    }
                    StatusSummary(w, server) { role ->
                        when (role) {
                            Service.Models -> { w.editProfile(server); w.editor().go(FormPage.Address) }
                            Service.Chat, Service.Responses -> {
                                if (role == server.protocol.service) w.editProfile(server, role)
                                else { w.editProfile(server); w.editor().go(FormPage.Routes) }
                            }
                            else -> w.editProfile(server, role)
                        }
                    }
                    val checked = server.currentChecks(w.profiles).isNotEmpty()
                    FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        TextButton({ tests = true }) { Text(if (checked) "View results" else "Test services") }
                        if (checked) TextButton({ retest = true; tests = true }, enabled = !w.busy) { Text("Test again") }
                        else TextButton({ w.editProfile(server) }) { Text("Edit server") }
                    }
                }
            }
            LinkGroup(main.take(3))
            LinkGroup(main.drop(3))
        }
    }
    if (tests && server != null) TestSheet(w, server, retest) { tests = false; retest = false }
}

@Composable
private fun LinkGroup(items: List<SettingLink>) {
    Panel {
        items.forEachIndexed { i, link ->
            if (i > 0) Rule(52)
            Line(link.icon, link.title, click = link.open)
        }
    }
}

@Composable
private fun ChatPreferences(w: Workspace) {
    val p = w.prefs
    val owner = w.selected
    var draft by remember(owner?.id) { mutableStateOf(owner?.settings?.instructions.orEmpty()) }
    var discard by remember { mutableStateOf(false) }
    val dirty = owner != null && draft != owner.settings.instructions
    fun exit() { if (dirty) discard = true else w.back() }
    BackHandler(dirty, ::exit)
    PageForm("Chat preferences", ::exit) {
        Panel {
            Toggle("Send with Enter", p.enterToSend, "Shift + Enter starts a new line on a keyboard.") {
                w.preferences(p.copy(enterToSend = it))
            }
            Rule()
            Toggle("Temporary by default", p.temporaryByDefault, "Applies to new chats and the Android assistant.") {
                w.preferences(p.copy(temporaryByDefault = it))
            }
        }
        if (owner != null) {
            Section("New chats on ${owner.name}")
            Field("Default instructions", draft, multi = true,
                supporting = "Included in new conversations. Use Chat controls to change an existing conversation.") {
                draft = it.take(8000)
            }
            Primary("Save instructions", enabled = dirty) { w.instructions(owner, draft); w.back() }
        } else Caption("Connect a server to set default instructions.")
    }
    if (discard) Confirm("Discard instructions?", "Unsaved edits will be lost.", "Discard", { discard = false }, true, w::back)
}

private fun usage(bytes: Long) = when {
    bytes == 0L -> "0 MiB"
    bytes < 104_858L -> "Less than 0.1 MiB"
    else -> String.format(Locale.getDefault(), "%.1f MiB", bytes / 1048576.0)
}

@Composable
private fun Privacy(w: Workspace) {
    val p = w.prefs
    var limit by remember(p.audioLimitMiB) { mutableStateOf(p.audioLimitMiB.toString()) }
    var discard by remember { mutableStateOf(false) }
    val count = w.recordings.size
    val newLimit = limit.toIntOrNull()?.takeIf { it in 0..8192 }
    val dirty = limit != p.audioLimitMiB.toString()
    fun exit() { if (dirty) discard = true else w.back() }
    BackHandler(dirty, ::exit)
    PageForm("Privacy & data", ::exit) {
        Section("Assistant audio")
        Panel {
            Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(usage(w.audioBytes), style = fonts.headlineMedium)
                Caption("$count saved · ${p.audioLimitMiB} MiB limit")
                LinearProgressIndicator(progress = { (w.audioBytes.toFloat() / w.audioLimit.coerceAtLeast(1L)).coerceIn(0f,1f) },
                    modifier = Modifier.fillMaxWidth())
            }
            Rule()
            Line(Icons.Rounded.DeleteOutline, "Delete saved audio", enabled = count > 0 && !w.busy, danger = true) {
                val clips = if (count == 1) "1 assistant recording" else "$count assistant recordings"
                w.confirm("Delete all saved audio?", "This removes $clips (${usage(w.audioBytes)}). " +
                    "Transcripts and attachments stay. Generating new speech contacts your server.", "Delete", w::deleteAudio)
            }
        }
        Field("Audio limit (MiB)", limit, keyboard = KeyboardType.Number,
            supporting = "0–8192 MiB. The oldest recordings are removed first. Set 0 to stop saving audio.") {
            if (it.length <= 4 && it.all(Char::isDigit)) limit = it
        }
        Primary("Apply limit", enabled = newLimit != null && dirty && !w.busy) {
            if (newLimit != null) {
                val expired = recordingsToRemove(w.recordings, newLimit * 1_048_576L)
                if (expired.isEmpty()) w.audioQuota(newLimit)
                else {
                    val clips = if (expired.size == 1) "the oldest recording" else "the ${expired.size} oldest recordings"
                    val size = usage(expired.sumOf { it.bytes })
                    w.confirm("Lower audio limit?", "This removes $clips ($size). Messages, transcripts and attachments stay.",
                        "Apply and remove") { w.audioQuota(newLimit) }
                }
            }
        }
        Caption("Original assistant speech plays offline. Regenerating missing speech sends the transcript to your selected service. Microphone audio isn’t saved.")
        Section("Local history")
        Panel {
            Toggle("Temporary by default", p.temporaryByDefault, "Skip device history for new conversations, including the shortcut. Your server may retain requests.") {
                w.preferences(p.copy(temporaryByDefault = it))
            }
            Rule()
            Toggle("Hide server addresses", p.hideHosts, "Use server names in chat and voice. Connection settings still show the addresses.") {
                if (it && w.profiles.distinctBy { server -> server.name.lowercase() }.size != w.profiles.size)
                    w.notify("Give each server a unique name before hiding addresses.")
                else w.preferences(p.copy(hideHosts = it))
            }
            if (android.os.Build.VERSION.SDK_INT >= 33) {
                Rule()
                Toggle("Hide recent app previews", p.hidePreviews, "Hide conversation content from Android Overview.") {
                    w.preferences(p.copy(hidePreviews = it))
                }
            }
        }
        Section("Network & access")
        LocalNetworkPermission()
        Panel {
            Line(Icons.Rounded.Shield, "Private device storage", "Chats, drafts and selected files stay in app storage. Android Keystore protects credentials. Device backup is off.")
            Rule(52)
            Line(Icons.Rounded.CloudOff, "No Nostos account or analytics", "Sending shares context with the configured server. Voice, web tools and MCP contact the services you allow.")
        }
        PermissionLink(w)
    }
    if (discard) Confirm("Discard the new limit?", "Your current limit will remain in place.", "Discard", { discard = false }, false, w::back)
}

@Composable
private fun About(w: Workspace) {
    val context = LocalContext.current
    fun open(path: String) {
        runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, "https://github.com/gadgethd/nostos$path".toUri())) }
            .onFailure { w.notify("Install a browser to open GitHub.") }
    }
    PageForm("About Nostos", w::back) {
        Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
            Mark(76.dp)
            Text("Nostos", style = fonts.headlineMedium, modifier = Modifier.padding(top = 12.dp))
            Caption("${BuildConfig.VERSION_NAME} · build ${BuildConfig.VERSION_CODE}")
        }
        Section("Help")
        Panel {
            Line(Icons.Rounded.Dns, "Connecting a server", "Enter your OpenAI-compatible API address. A bare host uses /v1. For HTTP, review the unencrypted LAN warning first.")
            Rule(52)
            Line(Icons.Rounded.GraphicEq, "Talking and dictating", "The keyboard mic fills a draft. Voice mode starts a conversation. Tap Beacon to interrupt a reply.")
            Rule(52)
            Line(Icons.Rounded.History, "Finding chats", "Open History to search offline, export a chat or start a temporary conversation.")
        }
        Section("Project")
        Panel {
            Line(Icons.Rounded.Code, "Source & documentation", "Open GitHub") { open("") }
            Rule(52)
            Line(Icons.Rounded.BugReport, "Report an issue", "Remove addresses, keys and private conversation details first.") { open("/issues") }
            Rule(52)
            Line(Icons.Rounded.Description, "GNU AGPL version 3", "AGPL-3.0-only · View license on GitHub") { open("/blob/main/LICENSE") }
        }
    }
}
