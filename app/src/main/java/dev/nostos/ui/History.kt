package dev.nostos.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.AltRoute
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.nostos.*
import dev.nostos.core.Chat
import java.time.*
import java.time.format.DateTimeFormatter

@Composable
fun HistoryScreen(w: Workspace, rail: Boolean = false) {
    var menu by remember { mutableStateOf<Chat?>(null) }
    val today = LocalDate.now()
    val groups = remember(w.chats) { w.chats.groupBy { c ->
        val date = Instant.ofEpochMilli(c.updated).atZone(ZoneId.systemDefault()).toLocalDate()
        when {
            c.pinned -> "Pinned"
            date == today -> "Today"
            date == today.minusDays(1) -> "Yesterday"
            date.isAfter(today.minusDays(7)) -> "Previous 7 days"
            else -> date.format(DateTimeFormatter.ofPattern("MMMM yyyy"))
        }
    } }
    LaunchedEffect(Unit) { w.refresh() }
    Column(Modifier.fillMaxSize().background(if (rail) colors.surfaceContainerLow else colors.surface)) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp).heightIn(min = 64.dp),
            verticalAlignment = Alignment.CenterVertically) {
            if (rail) Box(Modifier.padding(horizontal = 10.dp)) { Mark(32.dp) }
            else Glyph(Icons.AutoMirrored.Rounded.ArrowBack, "Back", click = w::back)
            Text(if (rail) "Nostos" else "Conversations", style = if (rail) fonts.headlineMedium else fonts.titleLarge,
                modifier = Modifier.weight(1f).padding(horizontal = 4.dp).semantics { heading() })
            Glyph(Icons.Rounded.Settings, "Settings") { w.navigate(Page.Settings) }
        }
        Box(Modifier.padding(horizontal = 16.dp, vertical = 6.dp)) {
            OutlinedTextField(w.query, { w.search(it) }, label = { Text("Search chats") },
                leadingIcon = { Icon(Icons.Rounded.Search, null) },
                trailingIcon = if (w.query.isNotEmpty()) ({ Glyph(Icons.Rounded.Close, "Clear search") { w.search("") } }) else null,
                singleLine = true, shape = panelRound, modifier = Modifier.fillMaxWidth())
        }
        Row(Modifier.padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            FilterChip(!w.archived, { w.search(w.query, false) }, { Text("Recent") }, shape = CircleShape)
            FilterChip(w.archived, { w.search(w.query, true) }, { Text("Archived") }, shape = CircleShape)
        }
        if (groups.isEmpty()) {
            Column(Modifier.weight(1f).fillMaxWidth().padding(24.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
                Icon(if (w.archived) Icons.Rounded.Inventory2 else Icons.Rounded.Forum, null, Modifier.size(44.dp), tint = colors.secondary)
                Spacer(Modifier.height(15.dp))
                Text(when {
                    w.query.isNotBlank() -> "No matching conversations"
                    w.archived -> "Your archive is empty"
                    else -> "Your chats will appear here"
                }, textAlign = TextAlign.Center, style = fonts.titleMedium)
                Spacer(Modifier.height(6.dp))
                Text("Saved on this device and available offline.", textAlign = TextAlign.Center,
                    color = colors.onSurfaceVariant, style = fonts.bodyMedium)
            }
        } else LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)) {
            groups.forEach { (label, chats) ->
                item { Box(Modifier.padding(start = 8.dp, bottom = 6.dp)) { Section(label) } }
                items(chats, key = { it.id }) { c ->
                    val selected = w.chat?.id == c.id
                    val server = w.profiles.firstOrNull { it.id == c.profileId }
                    Row(Modifier.fillMaxWidth().clip(smallRound)
                        .background(if (selected) colors.primaryContainer else androidx.compose.ui.graphics.Color.Transparent)
                        .clickable(enabled = !w.busy) { w.open(c.id) }
                        .padding(start = 12.dp, end = 2.dp, top = 12.dp, bottom = 12.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        if (c.pinned || c.realtime || c.parent.isNotEmpty()) {
                            Icon(when { c.pinned -> Icons.Rounded.PushPin; c.realtime -> Icons.Rounded.GraphicEq; else -> Icons.AutoMirrored.Rounded.AltRoute },
                                if (c.pinned) "Pinned" else if (c.realtime) "Realtime" else "Branch",
                                modifier = Modifier.size(19.dp), tint = colors.primary)
                            Spacer(Modifier.width(10.dp))
                        }
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                            Text(c.title, maxLines = 2, overflow = TextOverflow.Ellipsis, fontWeight = FontWeight.Medium, style = fonts.bodyLarge)
                            if (c.draft.isNotBlank()) Text("Draft · ${c.draft}", color = colors.tertiary, style = fonts.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text("${server?.name.orEmpty()} · ${c.model}", maxLines = 1, color = colors.onSurfaceVariant,
                                overflow = TextOverflow.Ellipsis, style = fonts.bodySmall)
                        }
                        Glyph(Icons.Rounded.MoreHoriz, "Actions for ${c.title}", !w.busy) { menu = c }
                    }
                }
            }
        }
        Surface(color = if (rail) colors.surfaceContainerLow else colors.surface) {
            Box(Modifier.padding(16.dp)) {
                Primary("New chat", Icons.Rounded.AddComment, !w.busy) { w.newChat() }
            }
        }
    }
    menu?.let { c -> ChatActions(w, c, { menu = null }) }
}

@Composable
fun ChatActions(w: Workspace, c: Chat, close: () -> Unit, controls: (() -> Unit)? = null, export: (() -> Unit)? = null) {
    var rename by remember { mutableStateOf(false) }
    var remove by remember { mutableStateOf(false) }
    var title by remember { mutableStateOf(c.title) }
    val profile = w.profiles.find { it.id == c.profileId }
    when {
        remove -> Confirm("Delete conversation?", "“${c.title}” and its local attachments will be removed. Other branches stay intact.",
            "Delete", close, true) { w.remove(c.id) }
        rename -> AlertDialog(onDismissRequest = close, title = { Text("Rename conversation") },
            text = { Field("Title", title) { title = it.take(120) } }, confirmButton = {
                TextButton({ w.change(c.id) { it.copy(title = title.trim()) }; close() }, enabled = title.isNotBlank()) { Text("Save") }
            }, dismissButton = { TextButton(close) { Text("Cancel") } })
        else -> Sheet(c.title, close) {
            Text("${profile?.base.orEmpty()}\n${c.model}", style = fonts.bodyMedium, color = colors.onSurfaceVariant)
            Panel {
                if (controls != null && !c.realtime) Line(Icons.Rounded.Tune, "Chat controls", enabled = !w.busy) { close(); controls() }
                Line(Icons.Rounded.Edit, "Rename", enabled = !w.busy) { rename = true }
                Line(Icons.Rounded.PushPin, if (c.pinned) "Unpin" else "Pin", enabled = !w.busy) {
                    w.change(c.id) { it.copy(pinned = !it.pinned) }; close()
                }
                if (export != null) Line(Icons.Rounded.IosShare, "Export Markdown", "Messages only. Choose a local destination.") { close(); export() }
                Line(Icons.Rounded.Archive, if (c.archived) "Restore" else "Archive", enabled = !w.busy) {
                    w.change(c.id) { it.copy(archived = !it.archived) }; close()
                }
                Line(Icons.Rounded.DeleteOutline, "Delete", enabled = !w.busy, danger = true) { remove = true }
            }
            Line(Icons.Rounded.Settings, "Settings") { close(); w.navigate(Page.Settings) }
        }
    }
}
