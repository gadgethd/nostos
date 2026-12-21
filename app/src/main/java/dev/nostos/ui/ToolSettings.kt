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
    val sameProfile = w.chat?.profileId == owner.id
    var yolo by remember { mutableStateOf(false) }
    var controls by remember { mutableStateOf(false) }
    var notebook by remember { mutableStateOf(false) }
    PageForm("Tools & MCP", w::back) {
        Text(owner.name, style = fonts.titleLarge)
        Caption("Profile permissions apply to chat, calls and the shortcut. A conversation can restrict them further.")
        Panel {
            Toggle("YOLO mode", policy.yolo, if (policy.yolo) "Enabled actions run without confirmation."
                else "Ask before every action, even repeat calls.", !w.busy) {
                if (it) yolo = true else w.tools(owner, policy.copy(yolo = false))
            }
        }
        if (sameProfile) Secondary("Tools in this chat", !w.busy) { controls = true }
        Section("Personal assistant")
        if (!policy.assistant.containsAll(Ability.starter)) EnableAssistant(w, owner)
        Caption(if (sameProfile) "Changes here apply to new chats, the shortcut and this chat. Other conversations keep their own choices."
            else "Choose the tools for new chats and the shortcut.")
        AbilityGroups(policy.assistant, enabled = !w.busy) {
            w.assistantTools(owner, it, applyHere = sameProfile)
        }
        Panel {
            listOf(Ability.Location, Ability.Agenda).forEach { ability ->
                key(owner.id, ability) {
                    AccessToggle(ability, ability in policy.assistant, !w.busy, policy.yolo, "Optional.") { enabled ->
                        val grants = if (enabled) policy.assistant + ability else policy.assistant - ability
                        w.assistantTools(owner, grants, applyHere = sameProfile)
                    }
                }
                Rule()
            }
            Line(Icons.Rounded.Bookmarks, "Open notebook", "Review notes and manage to-do items on this device.", !w.busy) { notebook = true }
        }
        Caption("Searching sends the query to Firecrawl. Place names and forecasts use Open-Meteo and GeoNames. These services can see your IP address. Notebook tools are off in temporary chats.")
        Section("Other tools")
        Panel {
            Toggle("Calculator", policy.calculator, "Basic arithmetic. Results go to your model.", !w.busy) {
                w.tools(owner, policy.copy(calculator = it))
            }
            Rule()
            DeviceToolsPanel(policy.device, enabled = !w.busy) { w.tools(owner, policy.copy(device = it)) }
        }
        Caption("Panels, tables and charts display locally without approval. A choice goes with your next message. Nostos cannot control tools run independently by your server.")
        McpServers(w, owner)
    }
    if (notebook) NotebookSheet(w, owner) { notebook = false }
    if (controls) ControlsSheet(w) { controls = false }
    if (yolo) Confirm("Enable YOLO for ${owner.name}?",
        "Nostos will run every enabled action without asking, including web requests and external tools that may change data. Disabled tools and Android permissions still apply.",
        "Enable YOLO", { yolo = false }, true) { w.tools(owner, policy.copy(yolo = true)) }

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
    Toggle("Search saved pages", access.search, info(limit?.search,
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
        Section("Assistant in this chat")
        if (policy.assistant.isNotEmpty() && !controls.assistant.containsAll(policy.assistant))
            Secondary("Use enabled assistant tools") { controls = controls.copy(assistant = policy.assistant) }
        AbilityGroups(controls.assistant, policy.assistant, temporary = c.temporary) {
            controls = controls.copy(assistant = it)
        }
        Panel {
            listOf(Ability.Location, Ability.Agenda).forEachIndexed { index, ability ->
                if (index > 0) Rule()
                key(c.id, ability) {
                    AccessToggle(ability, ability in controls.assistant, ability in policy.assistant, policy.yolo,
                        "Only in this conversation.") {
                        controls = controls.copy(assistant = if (it) controls.assistant + ability else controls.assistant - ability)
                    }
                }
            }
        }
        policy.connections.forEach { server ->
            Section("MCP · ${server.label.ifBlank { server.url }}")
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
