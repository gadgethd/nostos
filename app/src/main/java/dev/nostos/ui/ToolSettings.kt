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

import androidx.activity.compose.BackHandler
import kotlinx.coroutines.CancellationException

@Composable
fun ToolSettings(w: Workspace) {
    val owner = w.target
    if (owner == null) {
        PageForm("Tools & MCP", w::back) {
            Caption("Connect a server to set its tool permissions.")
            Primary("Add server") { w.editProfile() }
        }
        return
    }
    val policy = owner.settings.tools
    val current = policy.mcp
    var yolo by remember { mutableStateOf(false) }
    var discard by remember { mutableStateOf(false) }
    var controls by remember { mutableStateOf(false) }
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
    fun back() {
        if (form && (url.isNotEmpty() || key.isNotEmpty())) discard = true
        else w.back()
    }
    BackHandler(form, ::back)
    PageForm("Tools & MCP", ::back) {
        Text(owner.name, style = fonts.titleLarge)
        Caption("Profile permissions apply to chat, calls and the shortcut. A conversation can restrict them further.")
        Panel {
            Toggle("YOLO mode", policy.yolo, if (policy.yolo) "Enabled actions run without confirmation."
                else "Ask before every action, even repeat calls.", !w.busy) {
                if (it) yolo = true else w.tools(owner, policy.copy(yolo = false))
            }
        }
        Section("On this phone")
        Panel {
            Toggle("Calculator", policy.calculator, "Basic arithmetic. Results go to your model.", !w.busy) {
                w.tools(owner, policy.copy(calculator = it))
            }
            Rule()
            DeviceToolsPanel(policy.device, enabled = !w.busy) { w.tools(owner, policy.copy(device = it)) }
        }
        if (w.chat?.profileId == owner.id) {
            Secondary("Tools in this chat", !w.busy) { controls = true }
        }
        Caption("Panels, tables and charts display locally without approval. A choice goes with your next message. Nostos cannot control tools run independently by your server.")
        Section("External MCP connection")
        if (current != null) {
            Panel {
                Line(Icons.Rounded.Cable, "Approved server", current.url)
                current.tools.forEach { Line(title = it.name, detail = it.description) }
            }
            Text("Enable individual tools in Chat controls. This profile’s YOLO setting also applies to them.", style = fonts.bodyMedium)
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
                    try { tools = w.inspectMcp(url, lan, key) } catch (e: CancellationException) { throw e } catch (e: Exception) { error = failure(e) }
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
    if (controls) ControlsSheet(w) { controls = false }
    if (yolo) Confirm("Enable YOLO for ${owner.name}?",
        "Nostos will run every enabled action without asking, including web requests and external tools that may change data. Disabled tools and Android permissions still apply.",
        "Enable YOLO", { yolo = false }, true) { w.tools(owner, policy.copy(yolo = true)) }
    if (discard) Confirm("Discard MCP settings?", "The unsaved connection and key will be forgotten.", "Discard", { discard = false }, true, w::back)
    if (remove) Confirm("Disconnect MCP?", "The key and approvals for this connection will be deleted.",
        "Disconnect", { remove = false }, true, w::removeMcp)
}

@Composable
private fun DeviceToolsPanel(access: DeviceAccess, limit: DeviceAccess? = null, enabled: Boolean = true,
                             change: (DeviceAccess) -> Unit) {
    fun info(allowed: Boolean?, detail: String) = if (allowed == false) "Off in this profile." else detail
    Toggle("Local time", access.clock, info(limit?.clock, "Share the date, time and UTC offset. No location."), enabled && limit?.clock != false) {
        change(access.copy(clock = it))
    }
    Rule()
    Toggle("Read web pages", access.pages, info(limit?.pages,
        "Public HTTPS only. The site sees your IP and the full URL. Text and links go back to the model."), enabled && limit?.pages != false) {
        change(access.copy(pages = it))
    }
    Rule()
    Toggle("Wikipedia", access.wikipedia, info(limit?.wikipedia,
        "Send the article title to English Wikipedia and return an excerpt to the model."), enabled && limit?.wikipedia != false) {
        change(access.copy(wikipedia = it))
    }
    Rule()
    Toggle("Web search", access.search, info(limit?.search,
        "Search this chat’s 24 most recent page excerpts locally. Send matching passages to the model."), enabled && limit?.search != false) {
        change(access.copy(search = it))
    }
}

@Composable
fun ControlsSheet(w: Workspace, close: () -> Unit) {
    val c = w.chat ?: return
    val p = w.profile ?: return
    val policy = p.settings.tools
    val initial = policy.restrict(c.controls)
    var controls by remember { mutableStateOf(initial) }
    var discard by remember { mutableStateOf(false) }
    var temperature by remember { mutableStateOf(controls.temperature?.toString().orEmpty()) }
    var maximum by remember { mutableStateOf(controls.maxOutput?.toString().orEmpty()) }
    var error by remember { mutableStateOf("") }
    var advanced by remember { mutableStateOf(controls.schema.isNotBlank() || controls.thinking != null || controls.effort.isNotBlank() || controls.summary) }
    var info by remember { mutableStateOf(false) }
    fun leave() {
        if (initial != controls || temperature != initial.temperature?.toString().orEmpty() ||
            maximum != initial.maxOutput?.toString().orEmpty()) discard = true
        else close()
    }
    Sheet("Chat controls", ::leave) {
        Panel {
            Line(Icons.Rounded.Dns, c.model, p.display(w.prefs.hideHosts) + "\n" + p.protocol.label) { info = true }
        }
        Field("Instructions for this chat", controls.instructions, multi = true,
            hint = "How should the model respond?") { controls = controls.copy(instructions = it.take(8000)) }
        Section("Tools in this conversation")
        Caption(if (policy.yolo) "YOLO is on. Enabled tools run automatically." else "Actions require approval. Displaying a panel is local.")
        if (p.info(c.model).tools == false) Hint("This model reports no tool support. Your choices will apply to compatible models.", warning = true)
        Panel {
            Toggle("Interactive panels", controls.panel != Permission.Off, "Display charts and choices on this device.") {
                controls = controls.copy(panel = if (it) Permission.Allow else Permission.Off)
            }
            Rule()
            Toggle("Calculator", controls.calculator != Permission.Off,
                if (policy.calculator) "" else "Off in this profile.", policy.calculator) {
                controls = controls.copy(calculator = if (it) Permission.Ask else Permission.Off)
            }
            Rule()
            DeviceToolsPanel(controls.device, policy.device) { controls = controls.copy(device = it) }
        }
        policy.mcp?.let { server ->
            Section("MCP · ${server.url}")
            Panel {
                server.tools.forEach { t ->
                    Toggle(t.name, t.identity in controls.remoteTools, if (policy.yolo) "Runs automatically." else "Ask before each external action.") {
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
            EffortControl(p.info(c.model).efforts, controls.effort) { controls = controls.copy(effort = it) }
            if (p.protocol == Protocol.Responses) Panel {
                Toggle("Request reasoning summary", controls.summary, "Only explicit provider summaries are saved.") {
                    controls = controls.copy(summary = it)
                }
            } else if (p.settings.templateOptions) {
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
    if (discard) Confirm("Discard changes?", "Chat controls will stay as they were.", "Discard", { discard = false }, true, close)
    if (info) ModelDetails(p.info(c.model)) { info = false }
}
