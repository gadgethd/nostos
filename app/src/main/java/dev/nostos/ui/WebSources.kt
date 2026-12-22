package dev.nostos.ui

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Article
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.nostos.Workspace
import dev.nostos.core.*
import dev.nostos.net.*
import dev.nostos.tools.*
import kotlinx.coroutines.*

private val researchTools = setOf(Ability.Web.tool, DeviceMcp.READ, DeviceMcp.WIKI, DeviceMcp.SEARCH)
private fun ToolCard.completedResearch() = !server && stage == "Completed" && name in researchTools

@Composable
internal fun AssistantAnswer(w: Workspace, message: Message, activity: @Composable () -> Unit) {
    val hasResearch = message.status != Status.Writing && message.cards.any { it.completedResearch() }
    val evidence = if (hasResearch) key(message.id, message.cards, message.text) {
        produceState<WebEvidence?>(null) {
            value = withContext(Dispatchers.Default) { WebEvidence.collect(message) }
        }.value
    } else null
    // Group successful research with its sources. Always keep failures, pending approvals,
    // other actions and empty searches visible in the conversation.
    val group = hasResearch && message.status == Status.Complete && message.text.isNotBlank() &&
        message.cards.all { it.completedResearch() } && evidence?.sources?.isEmpty() != true
    if (!group) activity()
    var selected by remember(message.id) { mutableStateOf<Source?>(null) }
    if (message.text.isNotEmpty()) {
        Markdown(message.text, review = evidence?.let { proof ->
            { address -> proof.reviewed(address)?.let { item -> { selected = item } } }
        })
    }
    if (evidence == null || evidence.sources.isEmpty()) return
    val n = evidence.sources.size
    var show by remember(message.id) { mutableStateOf(false) }
    val hosts = evidence.sources.map { it.address.host.removePrefix("www.") }.distinct()
    val count = if (n == 1) "1 source" else "$n sources"
    Surface(onClick = { show = true }, color = colors.surfaceContainerHigh, shape = smallRound) {
        Row(Modifier.padding(horizontal = 14.dp, vertical = 10.dp).heightIn(min = 32.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Rounded.Language, null, Modifier.size(21.dp), tint = colors.primary)
            Column(Modifier.weight(1f)) {
                Text(if (evidence.read == 0) count else "$count · ${evidence.read} read", style = fonts.titleSmall)
                Text(hosts.joinToString(" · "), style = fonts.bodySmall, color = colors.onSurfaceVariant,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            Icon(Icons.Rounded.ExpandMore, "Review sources", tint = colors.primary)
        }
    }
    if (evidence.unmatchedLinks) Caption("Some links in the reply weren’t returned by these lookups. Check Sources before relying on them.")
    if (show && selected == null) Sheet("Sources", { show = false }) {
        Caption("These came from the phone’s tools. Search snippets can be incomplete or out of date.")
        Panel {
            evidence.sources.forEachIndexed { index, source ->
                if (index != 0) Rule()
                Line(if (source.excerpt != null) Icons.AutoMirrored.Rounded.Article else Icons.Rounded.Search,
                    source.title.ifBlank { source.address.host },
                    (if (source.excerpt == null) "Search result" else "Page excerpt") + " · " + source.address.host) {
                    selected = source
                }
            }
        }
        if (group) {
            Section("Search activity")
            activity()
        }
        Primary("Done") { show = false }
    }
    selected?.let { source ->
        SourceReader(w, source, if (show) "Back to sources" else "Back to chat") { selected = null }
    }
}

/** Explicit, local reading. Navigation, subresources and model requests never run automatically. */
@Composable
internal fun SourceReader(w: Workspace, start: Source, backLabel: String, close: () -> Unit) {
    val context = LocalContext.current
    val io = rememberCoroutineScope()
    var trail by remember(start) { mutableStateOf(listOf(start)) }
    val current = trail.last()
    val address = current.address.toString()
    var focus by remember(current) { mutableStateOf("") }
    var error by remember(current) { mutableStateOf("") }
    var loading by remember(current) { mutableStateOf(false) }
    var reading by remember(current) { mutableStateOf(current.excerpt) }
    var open by remember { mutableStateOf(false) }
    var search by remember { mutableStateOf(false) }
    val grants = w.chat?.let { w.policy.restrict(it.controls) } ?: return
    if (search) {
        WebOptions(w, initialSite = current.address.host.removePrefix("www.")) { search = false }
        return
    }
    fun back() { if (trail.size > 1) trail = trail.dropLast(1) else close() }
    Sheet("Read a source", ::back) {
        Text(reading?.title ?: current.title, style = fonts.titleMedium)
        SelectionContainer { Text(address, style = fonts.bodySmall, color = colors.primary) }
        if (current.dated.isNotBlank()) Caption(current.dated)
        if (reading == null && current.snippet.isNotBlank()) {
            Caption("Search snippet")
            Text(current.snippet, style = fonts.bodyMedium)
        }
        val canUse = !w.busy && !loading
        if (grants.device.pages) {
            Caption("Reading here sends the URL and your IP address to the site. Nothing you open here is added to the chat.")
            Field("Find passages about (optional)", focus, enabled = canUse) { focus = it.take(160) }
            Primary(if (reading == null) "Read on phone" else "Read again", Icons.AutoMirrored.Rounded.Article, canUse, loading) {
                io.launch {
                    loading = true
                    error = ""
                    try {
                        val page = w.readSource(address, focus)
                        reading = page
                        trail = trail.dropLast(1) + current.copy(address = PublicWeb.address(page.url), title = page.title, excerpt = page)
                    } catch (e: CancellationException) { throw e }
                    catch (e: Exception) { error = failure(e) }
                    finally { loading = false }
                }
            }
        } else Caption("To read here, enable Read web pages for this profile and chat.")
        if (error.isNotBlank()) Hint(error, error = true)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (Ability.Web in grants.assistant) TextButton({ search = true }, enabled = canUse) { Text("Search this site") }
            TextButton({ open = true }, enabled = canUse) {
                Icon(Icons.AutoMirrored.Rounded.OpenInNew, null, Modifier.size(17.dp))
                Spacer(Modifier.width(6.dp))
                Text("Open in browser")
            }
        }
        reading?.let { page ->
            Section(if (page.partial) "Selected passages" else "Page text")
            SelectionContainer { Text(page.text, style = fonts.bodyLarge) }
            if (page.links.isNotEmpty() && trail.size < 8) {
                Section("Links on this page")
                Panel {
                    page.links.forEachIndexed { index, (title, url) ->
                        val link = runCatching { PublicWeb.address(url) }.getOrNull() ?: return@forEachIndexed
                        if (index > 0) Rule()
                        Line(Icons.Rounded.Link, title, link.host, canUse) { trail = trail + Source(link, title) }
                    }
                }
            }
        }
        Secondary(if (trail.size > 1) "Previous source" else backLabel, action = ::back)
    }
    if (open) Confirm("Open this source?", "The website and your browser will see this address.\n\n$address",
        "Open", { open = false }) {
        runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(address))) }
            .onFailure { error = "No browser available." }
    }
}
