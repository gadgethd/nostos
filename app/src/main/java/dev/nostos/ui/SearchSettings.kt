package dev.nostos.ui

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.runtime.*
import dev.nostos.Workspace
import dev.nostos.core.*
import dev.nostos.net.failure
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
internal fun SearchSettings(w: Workspace, owner: Profile) {
    val policy = owner.settings.tools
    var open by remember(owner.id) { mutableStateOf(false) }
    Panel {
        Line(Icons.Rounded.TravelExplore, "Search provider", "${policy.searchProvider} · Chat, calls and shortcut",
            !w.busy && !w.pendingEditor) { open = true }
    }
    if (!open) return
    var selected by remember { mutableStateOf(policy.searchProvider) }
    var key by remember { mutableStateOf("") }
    var remove by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    var working by remember { mutableStateOf(false) }
    var discard by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val saved = policy.credentialFor(selected).isNotEmpty()
    val editingKey = key.isNotEmpty() || remove
    val changed = selected != policy.searchProvider || editingKey
    fun leave() {
        if (working) return
        if (changed) discard = true else open = false
    }
    Sheet("Search provider", ::leave) {
        Caption("Choose where Nostos sends approved web searches for ${owner.name}. This includes existing chats with search enabled. The app never switches services automatically.")
        Choices(SearchProvider.entries, selected, { it.name }) {
            if (!working && it != selected) {
                if (editingKey) error = "Save or clear your $selected key changes before switching providers."
                else { selected = it; error = "" }
            }
        }
        if (selected == SearchProvider.Parallel) {
            Hint("Parallel · mcp.parallel.ai\nThe phone calls only the web search tool. It sends your search terms and filters. No account needed. Usage limits apply. With your own key you may be charged.")
        } else {
            Hint("Firecrawl · api.firecrawl.dev\nThe keyless allowance is shared by IP address. For higher limits, you can use a dedicated Firecrawl key. Your account may be charged.")
        }
        Caption("The provider sees the query, filters and your IP address. Model keys and chat history are never sent as credentials or context.")
        if (policy.yolo) Hint("YOLO is on. Enabled searches run without asking.", warning = true)
        androidx.compose.runtime.key(selected) {
            Field(if (saved) "Replace $selected key" else "$selected key (optional)", key, secret = true,
                enabled = !working && !remove,
                supporting = if (saved) "Leave blank to keep your saved key." else "Stored with Android Keystore.") {
                key = it.take(8192)
                error = ""
            }
        }
        if (saved) Panel {
            Toggle("Remove saved $selected key", remove, enabled = !working) { remove = it; key = ""; error = "" }
        }
        if (error.isNotEmpty()) Hint(error, error = true)
        Primary("Save search settings", Icons.Rounded.Check, enabled = changed && !w.busy, working = working) {
            scope.launch {
                working = true
                try {
                    w.saveSearch(owner, selected, key, remove)
                    open = false
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) { error = failure(e) }
                finally { working = false }
            }
        }
        Secondary("Cancel", !working, ::leave)
    }
    if (discard) Confirm("Discard search settings?", "Unsaved changes and any new key will be lost.",
        "Discard", { discard = false }, true) { open = false; discard = false }
}
