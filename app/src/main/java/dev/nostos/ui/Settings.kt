package dev.nostos.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import dev.nostos.*
import dev.nostos.core.*
import dev.nostos.net.*
import kotlinx.coroutines.launch

@Composable
fun Settings(w: Workspace) {
    val p = w.prefs
    PageForm("Settings", w::back) {
        Section("Connections")
        Panel {
            Line(Icons.Rounded.Dns, "Endpoints", "${w.profiles.size} saved on this device") { w.navigate(Page.Endpoints) }
            Line(Icons.Rounded.GraphicEq, "Voice", p.voice.mode.label) { w.navigate(Page.VoiceSetup) }
            Line(Icons.Rounded.AutoAwesome, "Default assistant", "Open Nostos over another app") { w.navigate(Page.Assistant) }
            Line(Icons.Rounded.Build, "Tools & permissions", "On-device web tools, calculator, panels and MCP") { w.navigate(Page.Tools) }
        }
        Section("Appearance")
        Choices(Appearance.entries, p.appearance, { it.label }) { w.preferences(p.copy(appearance = it)) }
        Panel {
            Toggle("Dynamic colour", p.dynamic, "Use the Android system palette.") { w.preferences(p.copy(dynamic = it)) }
            Toggle("Send with Enter", p.enterToSend, "Use Shift + Enter for a new line on a keyboard.") {
                w.preferences(p.copy(enterToSend = it))
            }
        }
        Section("Privacy")
        LocalNetworkPermission()
        Panel {
            Toggle("Hide server addresses", p.hideHosts, "Show just endpoint names in chat, voice and the assistant. Details remain available in settings.") {
                if (it && w.profiles.distinctBy { server -> server.name.lowercase() }.size != w.profiles.size)
                    w.notify("Give each endpoint a unique name before hiding addresses.")
                else w.preferences(p.copy(hideHosts = it))
            }
            if (android.os.Build.VERSION.SDK_INT >= 33) Toggle("Hide recent app previews", p.hidePreviews,
                "Keep conversations out of the Android overview.") { w.preferences(p.copy(hidePreviews = it)) }
            Line(Icons.Rounded.Shield, "History lives here",
                "Chats, drafts and attachments stay in app storage. Your keys are protected by Android Keystore. Device backups are off.")
            Line(Icons.Rounded.CloudOff, "No Nostos account or analytics",
                "Sending shares this chat with its server. Voice uses the services you select. Each provider decides what it keeps.")
        }
        Text("Nostos   ·   ${dev.nostos.BuildConfig.VERSION_NAME}", style = fonts.labelLarge, color = colors.onSurfaceVariant,
            modifier = Modifier.align(Alignment.CenterHorizontally).padding(top = 20.dp))
    }
}

@Composable
fun ToolSettings(w: Workspace) {
    val p = w.prefs
    val current = p.mcp
    var form by remember { mutableStateOf(false) }
    var url by remember { mutableStateOf("") }
    var lan by remember { mutableStateOf(false) }
    var key by remember { mutableStateOf("") }
    var error by remember { mutableStateOf("") }
    var working by remember { mutableStateOf(false) }
    var tools by remember { mutableStateOf<List<ExternalTool>?>(null) }
    var confirmed by remember { mutableStateOf(setOf<String>()) }
    var remove by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    PageForm("Tools & permissions", w::back) {
        Hint("Nostos controls local functions and approved MCP calls. A remote agent can use its own tools independently.", icon = Icons.Rounded.VerifiedUser)
        Section("On-device MCP for new chats")
        DeviceToolsPanel(p.defaultDevice, compact = false) { w.preferences(p.copy(defaultDevice = it)) }
        Text("Nostos runs these tools on this phone. For existing conversations, use Chat controls.",
            style = fonts.bodySmall, color = colors.onSurfaceVariant)
        Section("Calculator for new chats")
        Choices(Permission.entries, p.defaultCalc, { it.label }) { w.preferences(p.copy(defaultCalc = it)) }
        Text("Runs basic arithmetic on this device. Change the permission for an existing chat in Chat controls.",
            style = fonts.bodyMedium, color = colors.onSurfaceVariant)
        Section("On-screen panels for new chats")
        Choices(Permission.entries, p.defaultPanel, { it.label }) { w.preferences(p.copy(defaultPanel = it)) }
        Text("Lets a model display Markdown, tables and interactive options. Selections stay on this device.",
            style = fonts.bodyMedium, color = colors.onSurfaceVariant)
        Section("External MCP connection")
        if (current != null) {
            Panel {
                Line(Icons.Rounded.Cable, "Approved server", current.url)
                current.tools.forEach { Line(title = it.name, detail = it.description) }
            }
            Text("Enable individual tools in Chat controls. Each external call needs approval.", style = fonts.bodyMedium)
            OutlinedButton({ remove = true }, enabled = !w.busy, modifier = Modifier.fillMaxWidth()) { Text("Disconnect server") }
        } else if (!form) {
            Text("Connect a trusted Streamable HTTP server. Only reviewed tools with simple arguments can be enabled.",
                style = fonts.bodyMedium, color = colors.onSurfaceVariant)
            Primary("Add MCP server", Icons.Rounded.Add, !w.busy) { form = true }
        } else {
            Field("MCP URL", url, hint = "https://tools.example/mcp", keyboard = KeyboardType.Uri, enabled = !working) {
                url = it; tools = null; key = ""; lan = false; confirmed = emptySet()
            }
            if (url.trim().startsWith("http:", true)) Panel {
                Toggle("Trust this LAN server", lan, Destination.WARNING, !working) { lan = it; tools = null }
            }
            LocalNetworkPermission(url, lan)
            Field("API key (optional)", key, secret = true, enabled = !working) { key = it; tools = null }
            Hint("Review contacts this server to list tools. It cannot install anything, read your phone or change settings.", warning = true)
            Primary("Connect & review tools", Icons.Rounded.Search, url.isNotBlank(), working) {
                scope.launch {
                    working = true
                    error = ""
                    confirmed = emptySet()
                    try { tools = w.inspectMcp(url, lan, key) } catch (e: Exception) { error = failure(e) }
                    finally { working = false }
                }
            }
            tools?.let { list ->
                if (list.isEmpty()) Hint("No supported tools were returned.")
                else {
                    list.forEach { t ->
                        Panel {
                            Toggle(t.name, t.identity in confirmed, t.description + "\n" + t.schema, !working) {
                                confirmed = if (it) confirmed + t.identity else confirmed - t.identity
                            }
                        }
                    }
                    Primary("Approve selected tools", Icons.Rounded.Check, confirmed.isNotEmpty(), working) {
                        scope.launch {
                            working = true
                            try {
                                w.connectMcp(url, lan, key, list.filter { it.identity in confirmed })
                                form = false; key = ""; tools = null
                            } catch (e: Exception) { error = failure(e) }
                            finally { working = false }
                        }
                    }
                }
            }
            if (error.isNotEmpty()) Hint(error, error = true)
        }
    }
    if (remove) Confirm("Disconnect MCP?", "The key and approvals for this connection will be deleted.",
        "Disconnect", { remove = false }, true, w::removeMcp)
}

@Composable
private fun DeviceToolsPanel(access: DeviceAccess, compact: Boolean, change: (DeviceAccess) -> Unit) {
    var expanded by remember { mutableStateOf(!compact) }
    Panel {
        if (compact) Line(Icons.Rounded.Public, "Web & device tools",
            if (access.count == 0) "Off for this chat" else "${access.count} enabled in this chat",
            end = { Icon(if (expanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore, null) }) {
            expanded = !expanded
        }
        if (expanded) {
            Line(Icons.Rounded.TravelExplore, "Web reader", "Approve each site before opening it. Page excerpts go back to your model.")
            Toggle("Read web pages", access.pages, "Read text and links from a public HTTPS address.") {
                change(access.copy(pages = it))
            }
            Toggle("Wikipedia", access.wikipedia, "Look up an article by title on English Wikipedia.") {
                change(access.copy(wikipedia = it))
            }
            HorizontalDivider(Modifier.padding(horizontal = 16.dp), color = colors.outlineVariant)
            Line(Icons.Rounded.PhoneAndroid, "On this phone", "These lookups run offline. Results go back to your model.")
            Toggle("Search this chat’s pages", access.search, "Find words in the 24 most recent web excerpts in this chat.") {
                change(access.copy(search = it))
            }
            Toggle("Local time", access.clock, "Share the date, time and UTC offset. No location access.") {
                change(access.copy(clock = it))
            }
        }
    }
}

@Composable
fun ControlsSheet(w: Workspace, close: () -> Unit) {
    val c = w.chat ?: return
    val p = w.profile ?: return
    var controls by remember { mutableStateOf(c.controls) }
    var temperature by remember { mutableStateOf(controls.temperature?.toString().orEmpty()) }
    var maximum by remember { mutableStateOf(controls.maxOutput?.toString().orEmpty()) }
    var error by remember { mutableStateOf("") }
    var advanced by remember { mutableStateOf(controls.schema.isNotBlank() || controls.thinking != null || controls.effort.isNotBlank() || controls.summary) }
    var info by remember { mutableStateOf(false) }
    Sheet("Chat controls", close) {
        Panel {
            Line(Icons.Rounded.Dns, c.model, p.display(w.prefs.hideHosts) + "\n" + p.protocol.label) { info = true }
        }
        Field("Instructions for this chat", controls.instructions, multi = true,
            hint = "How should the model respond?") { controls = controls.copy(instructions = it.take(8000)) }
        Section("On-device MCP")
        DeviceToolsPanel(controls.device, compact = true) { controls = controls.copy(device = it) }
        Section("Calculator")
        Choices(Permission.entries, controls.calculator, { it.label }) { controls = controls.copy(calculator = it) }
        Section("On-screen panels")
        Choices(Permission.entries, controls.panel, { it.label }) { controls = controls.copy(panel = it) }
        w.prefs.mcp?.let { server ->
            Section("MCP · ${server.url}")
            Panel {
                server.tools.forEach { t ->
                    Toggle(t.name, t.identity in controls.remoteTools, "Ask before each external action.") {
                        controls = controls.copy(remoteTools = if (it) controls.remoteTools + t.identity else controls.remoteTools - t.identity)
                    }
                }
            }
        }
        Text("Remote agents can still use their own tools. Nostos shows server activity when it’s reported.",
            style = fonts.bodySmall, color = colors.onSurfaceVariant)
        Section("Model controls")
        Text("Blank fields use server defaults. The server may reject or ignore optional fields. Nostos never retries with different settings.",
            style = fonts.bodyMedium, color = colors.onSurfaceVariant)
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Field("Temperature", temperature, Modifier.weight(1f), "0 to 2", KeyboardType.Decimal) { temperature = it }
            Field("Max tokens", maximum, Modifier.weight(1f), "Default", KeyboardType.Number) { maximum = it }
        }
        Panel {
            Line(Icons.Rounded.Tune, "Advanced options", end = {
                Icon(if (advanced) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore, null)
            }) { advanced = !advanced }
        }
        if (advanced) {
            Section("Reasoning effort")
            Choices(listOf("", "low", "medium", "high"), controls.effort, { it.ifEmpty { "Auto" }.replaceFirstChar(Char::uppercase) }) {
                controls = controls.copy(effort = it)
            }
            if (p.protocol == Protocol.Responses) Panel {
                Toggle("Request reasoning summary", controls.summary, "Only explicit provider summaries are saved.") {
                    controls = controls.copy(summary = it)
                }
            } else {
                Section("Template thinking · compatible servers only")
                Choices(listOf(null, true, false), controls.thinking, { when (it) { null -> "Omit"; true -> "On"; false -> "Off" } }) {
                    controls = controls.copy(thinking = it)
                }
                Text("Sends chat_template_kwargs.enable_thinking.", style = fonts.bodySmall, color = colors.onSurfaceVariant)
            }
            Field("Structured output · JSON schema", controls.schema, hint = """{"type":"object", "properties":{}}""",
                multi = true, supporting = "Optional. Sent with strict mode. Clear to request normal text.") {
                controls = controls.copy(schema = it.take(16_000))
            }
        }
        if (error.isNotBlank()) Hint(error, error = true)
        Primary("Apply to this chat", Icons.Rounded.Check) {
            error = when {
                temperature.isNotBlank() && temperature.toDoubleOrNull()?.let { it in 0.0..2.0 } != true -> "Choose a temperature between 0 and 2."
                maximum.isNotBlank() && maximum.toIntOrNull()?.let { it in 1..1_000_000 } != true -> "Check the output token limit."
                controls.schema.isNotBlank() && runCatching { parseObject(controls.schema).str("type") }.getOrNull() != "object" ->
                    "Enter a JSON object schema with type set to object."
                else -> ""
            }
            if (error.isEmpty()) {
                val final = controls.copy(temperature = temperature.toDoubleOrNull(), maxOutput = maximum.toIntOrNull())
                w.change(c.id) { it.copy(controls = final) }
                close()
            }
        }
    }
    if (info) ModelDetails(p.info(c.model)) { info = false }
}
