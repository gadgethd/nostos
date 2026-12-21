package dev.nostos.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import dev.nostos.Workspace
import dev.nostos.core.*
import dev.nostos.net.*
import dev.nostos.tools.ToolCatalog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

private val examples = listOf(
    "MuseumsAtlas" to "https://mcp.museumsatlas.com/mcp",
    "Bibooks · Language learning" to "https://bibooks.org/mcp",
    "Frankfurter · Exchange rates" to "https://mcp.frankfurter.dev/",
    "TransitRadar · UK trains & buses" to "https://transitradar.co.uk/mcp",
    "World Train Map" to "https://worldtrainmap.com/mcp",
    "Context7" to "https://mcp.context7.com/mcp",
    "Microsoft Learn" to "https://learn.microsoft.com/api/mcp",
    "DeepWiki" to "https://mcp.deepwiki.com/mcp"
)

@Composable
internal fun McpServers(w: Workspace, owner: Profile) {
    val policy = owner.settings.tools
    var adding by remember { mutableStateOf(false) }
    var edit by remember { mutableStateOf<McpConnection?>(null) }
    var disconnect by remember { mutableStateOf<McpConnection?>(null) }
    var expanded by remember { mutableStateOf<String?>(null) }
    val enabled = !w.busy && !w.pendingEditor
    Section("External MCP servers")
    Caption("Connect trusted Streamable HTTP servers. Each has its own key and reviewed tools. Descriptions go to your model. Keep secrets out of labels and URLs.")
    policy.connections.forEach { connection ->
        val open = expanded == connection.url
        val ids = connection.tools.map { it.identity }.toSet()
        val used = ids.count { it in policy.defaultRemote }
        Panel {
            Line(Icons.Rounded.Cable, connection.label.ifEmpty { connection.url },
                "$used of ${ids.size} on for new chats · ${connection.url}", end = {
                    Icon(if (open) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore, null)
                }) { expanded = if (open) null else connection.url }
            if (open) {
                connection.tools.forEach { tool ->
                    Rule()
                    val on = tool.identity in policy.defaultRemote
                    Toggle(tool.name, on, "New chats & shortcut · ${tool.description}", enabled) {
                        val grants = if (it) policy.defaultRemote + tool.identity else policy.defaultRemote - tool.identity
                        w.tools(owner, policy.copy(defaultRemote = grants))
                    }
                }
                Rule()
                Line(Icons.Rounded.Refresh, "Review server tools", "Check for new or changed definitions.", enabled) { edit = connection }
                Rule()
                Line(Icons.Rounded.LinkOff, "Disconnect server", enabled = enabled, danger = true) { disconnect = connection }
            }
        }
    }
    Primary("Add MCP server", Icons.Rounded.Add, enabled) { adding = true }
    if (adding || edit != null) McpEditor(w, owner, edit) { adding = false; edit = null }
    disconnect?.let { server ->
        Confirm("Disconnect MCP?", "Delete the key and tool approvals for ${server.url}? Other connections are unchanged.",
            "Disconnect", { disconnect = null }, true) { w.removeMcp(server) }
    }
}

@Composable
private fun McpEditor(w: Workspace, owner: Profile, existing: McpConnection?, close: () -> Unit) {
    val policy = owner.settings.tools
    val here = w.chat?.takeIf { it.profileId == owner.id }
    var url by remember { mutableStateOf(existing?.url.orEmpty()) }
    var label by remember { mutableStateOf(existing?.label.orEmpty()) }
    var lan by remember { mutableStateOf(existing?.trusted ?: false) }
    var key by remember { mutableStateOf("") }
    var error by remember { mutableStateOf("") }
    var working by remember { mutableStateOf(false) }
    var catalog by remember { mutableStateOf<ToolCatalog?>(null) }
    var confirmed by remember { mutableStateOf(setOf<String>()) }
    var forNew by remember { mutableStateOf(!policy.yolo && existing == null) }
    var forHere by remember { mutableStateOf(!policy.yolo && here != null && existing == null) }
    var discard by remember { mutableStateOf(false) }
    var showExamples by remember { mutableStateOf(false) }
    var search by remember { mutableStateOf("") }
    var details by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    fun reset(value: String) {
        url = value; lan = false; key = ""; catalog = null; confirmed = emptySet(); error = ""
    }
    fun leave() {
        if (key.isNotEmpty() || confirmed.isNotEmpty() || label != existing?.label.orEmpty() ||
            url != existing?.url.orEmpty()) discard = true else close()
    }

    Sheet(if (existing == null) "Add MCP server" else "Review MCP tools", ::leave) {
        if (existing == null) {
            Panel {
                Line(Icons.Rounded.Explore, "Example servers", "Choose an address, then review it before connecting.",
                    !working, end = { Icon(if (showExamples) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore, null) }) {
                    showExamples = !showExamples
                }
                if (showExamples) examples.forEach { (name, address) ->
                    Rule()
                    Line(title = name, detail = address, enabled = !working) {
                        reset(address)
                        label = name
                        showExamples = false
                    }
                }
            }
            Field("MCP URL", url, hint = "https://tools.example/mcp", keyboard = KeyboardType.Uri, enabled = !working, change = ::reset)
            if (url.trim().startsWith("http:", true)) Panel {
                Toggle("Trust this LAN server", lan, Destination.WARNING, !working) { lan = it; catalog = null }
            }
            Field("API key (optional)", key, secret = true, enabled = !working) { key = it; catalog = null }
        } else {
            Text(existing.url, style = fonts.titleMedium)
            Caption("Refreshing replaces the old approvals. Other chats will need to select tools again. To change the address or key, disconnect and add the server again.")
        }
        Field("Label for your model", label, hint = "Work calendar", enabled = !working) { label = it.take(40) }
        LocalNetworkPermission(url, lan)
        Hint("Review contacts this service to list tools. Providers may require an account or limit requests.")
        Primary("Connect & review tools", Icons.Rounded.Search, url.isNotBlank(), working) {
            scope.launch {
                working = true
                error = ""
                catalog = null
                confirmed = emptySet()
                search = ""
                try { catalog = w.inspectMcp(url, lan, key, existing) }
                catch (e: CancellationException) { throw e }
                catch (e: Exception) { error = failure(e) }
                finally { working = false }
            }
        }
        if (error.isNotEmpty()) Hint(error, error = true)
        catalog?.let { result ->
            if (result.unsupported != 0 || result.more) Caption(
                "${result.unsupported} unsupported definitions skipped." +
                    if (result.more) " Showing a limited catalogue from this server." else "")
            if (result.tools.isEmpty()) Hint("No supported tools were returned.")
            else {
                Section("Choose tools · ${confirmed.size} selected")
                if (result.tools.size > 5) Field("Filter tools", search) { search = it }
                result.tools.filter { it.name.contains(search, true) || it.description.contains(search, true) }.forEach { tool ->
                    Panel {
                        Toggle(tool.name, tool.identity in confirmed, tool.description, !working) {
                            confirmed = if (it) confirmed + tool.identity else confirmed - tool.identity
                        }
                        TextButton({ details = if (details == tool.identity) null else tool.identity }) {
                            Text(if (details == tool.identity) "Hide arguments" else "Review arguments")
                        }
                        if (details == tool.identity) Caption(org.json.JSONObject(tool.schema).toString(2))
                    }
                }
                Panel {
                    Toggle("New chats & shortcut", forNew, "Use selected tools in new conversations on ${owner.name}.", !working) { forNew = it }
                    if (here != null) {
                        Rule()
                        Toggle("Also enable in this chat", forHere, enabled = !working) { forHere = it }
                    }
                }
                if (policy.yolo) Hint("YOLO is on. Enabled tools can run without asking, including actions that change external data.", warning = true)
                else Caption("You will be asked before each action. Review the server and arguments carefully.")
                if (!forNew && !forHere) Caption("These tools will stay off until enabled in chat controls or server settings.")
                Primary("Approve selected tools", Icons.Rounded.Check, confirmed.isNotEmpty(), working) {
                    scope.launch {
                        working = true
                        try {
                            w.connectMcp(owner, url, lan, key, label, result.tools.filter { it.identity in confirmed },
                                forNew, forHere, existing)
                            close()
                        } catch (e: CancellationException) { throw e }
                        catch (e: Exception) { error = failure(e) }
                        finally { working = false }
                    }
                }
            }
        }
        Secondary("Cancel", !working, ::leave)
    }
    if (discard) Confirm("Discard MCP settings?", "The unsaved selection and any new key will be forgotten.",
        "Discard", { discard = false }, true, close)
}
