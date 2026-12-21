package dev.nostos.ui

import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.AltRoute
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.*
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.style.*
import androidx.compose.ui.unit.dp
import dev.nostos.*
import dev.nostos.core.*
import dev.nostos.core.Role

/** A non-interactive, inaccessible underlay. No duplicate composer, audio or animation behind History. */
@Composable
private fun SoftenedThread(w: Workspace) {
    Column(Modifier.fillMaxSize().blur(18.dp).clearAndSetSemantics {}.padding(18.dp),
        verticalArrangement = Arrangement.spacedBy(24.dp, Alignment.Bottom)) {
        w.messages.takeLast(5).forEach { m ->
            val mine = m.role == Role.User
            Text(m.text.takeLast(480), Modifier.align(if (mine) Alignment.End else Alignment.Start)
                .fillMaxWidth(if (mine) .72f else 1f)
                .background(if (mine) colors.primaryContainer else colors.surfaceContainerHighest, panelRound).padding(20.dp))
        }
        if (w.messages.isEmpty()) Beacon(Modifier.size(140.dp).align(Alignment.CenterHorizontally), live = false)
        Spacer(Modifier.fillMaxWidth().height(58.dp).background(colors.surfaceContainerHighest, CircleShape))
    }
}

/** Keep just the chosen ID across recreation, even if a different chat opens behind the picker. */
@Composable
internal fun rememberMarkdownExport(w: Workspace): (Chat) -> Unit {
    var pending by rememberSaveable { mutableStateOf<String?>(null) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/markdown")) { uri ->
        val id = pending
        pending = null
        if (uri != null) {
            if (id != null) w.export(uri, id)
            else w.notify("Export interrupted. Select the conversation again.")
        }
    }
    return { chat ->
        if (!chat.temporary && pending == null) {
            pending = chat.id
            try {
                picker.launch("Nostos.md")
            } catch (_: Exception) {
                pending = null
                w.notify("Couldn’t open a document picker. Check your file app.")
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun HistoryScreen(w: Workspace, export: (Chat) -> Unit) {
    var menu by remember { mutableStateOf<Chat?>(null) }
    var searching by remember { mutableStateOf(w.query.isNotEmpty()) }
    var newMenu by remember { mutableStateOf(false) }
    val focus = remember { FocusRequester() }
    fun stopSearch() { searching = false; w.search("") }
    BackHandler(searching || w.archived) { if (searching) stopSearch() else w.search("", false) }
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
        SoftenedThread(w)
        Box(Modifier.fillMaxSize().background(colors.surface.copy(alpha = if (LocalDark.current) .83f else .91f)))
        Column(Modifier.readingWidth().fillMaxHeight().padding(horizontal = 14.dp)) {
            if (searching) {
                LaunchedEffect(Unit) { focus.requestFocus() }
                Field("Search chats", w.query, Modifier.focusRequester(focus).padding(top = 8.dp),
                    trailing = { Glyph(Icons.Rounded.Close, "Close search") { stopSearch() } }) { w.search(it) }
            }
            val groups = if (w.archived) listOf("Archived" to w.chats) else listOf(
                "Pinned" to w.chats.filter { it.pinned }, "Recent" to w.chats.filterNot { it.pinned })
            LazyColumn(Modifier.weight(1f).fillMaxWidth(), contentPadding = PaddingValues(top = 12.dp, bottom = 32.dp)) {
                if (!searching) item {
                    HistoryLink(Icons.Rounded.Home, "Home") { w.back() }
                    HistoryLink(if (w.archived) Icons.Rounded.Forum else Icons.Rounded.Inventory2,
                        if (w.archived) "All chats" else "Archived chats") { w.search("", !w.archived) }
                }
                if (w.chats.isEmpty()) item {
                    Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 34.dp),
                        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Icon(if (w.archived) Icons.Rounded.Inventory2 else Icons.Rounded.Forum, null, Modifier.size(38.dp), tint = colors.primary)
                        Text(when {
                            w.query.isNotBlank() -> "No matching conversations"
                            w.archived -> "Your archive is empty"
                            else -> "Your chats will appear here"
                        }, textAlign = TextAlign.Center, style = fonts.titleMedium)
                        Caption(if (w.query.isNotBlank()) "Try a different title or part of a message." else "Saved on this device and available offline.")
                    }
                }
                groups.forEach { (label, chats) ->
                    if (chats.isEmpty()) return@forEach
                    item { Box(Modifier.padding(start = 8.dp, top = 6.dp, bottom = 8.dp)) { Section(label) } }
                    items(chats, key = { it.id }) { c ->
                        val current = w.chat?.id == c.id
                        val server = w.profiles.firstOrNull { it.id == c.profileId }
                        Row(Modifier.fillMaxWidth().clip(smallRound)
                            .background(if (current) colors.surfaceContainerHighest else Color.Transparent)
                            .combinedClickable(enabled = !w.busy, onClick = { w.open(c.id) }, onLongClick = { menu = c })
                            .semantics { selected = current }.padding(start = 12.dp),
                            verticalAlignment = Alignment.CenterVertically) {
                            if (c.parent.isNotEmpty()) {
                                Icon(Icons.AutoMirrored.Rounded.AltRoute, "Branch", Modifier.size(18.dp), tint = colors.primary)
                                Spacer(Modifier.width(8.dp))
                            }
                            Column(Modifier.weight(1f).padding(vertical = 10.dp)) {
                                Text(c.title, color = if (current) colors.primary else colors.onSurface,
                                    style = fonts.bodyLarge, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                if (c.draft.isNotBlank()) Text("Draft · ${c.draft}", color = colors.onSurfaceVariant,
                                    style = fonts.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                if (w.profiles.size > 1 || searching) Text("${server?.name.orEmpty()} · ${c.model}",
                                    maxLines = 1, overflow = TextOverflow.Ellipsis, style = fonts.bodySmall, color = colors.onSurfaceVariant)
                            }
                            Glyph(Icons.Rounded.MoreHoriz, "Actions for ${c.title}", !w.busy, colors.onSurfaceVariant) { menu = c }
                        }
                    }
                }
            }
            Row(Modifier.fillMaxWidth().padding(vertical = 12.dp), horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically) {
                Row(Modifier.weight(1f, fill = false).background(colors.primary, CircleShape), verticalAlignment = Alignment.CenterVertically) {
                    Row(Modifier.weight(1f, fill = false).clip(CircleShape)
                        .clickable(enabled = !w.busy) { w.newChat() }.heightIn(min = 52.dp).padding(start = 14.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        if (LocalDensity.current.fontScale < 1.4f) {
                            Icon(Icons.Rounded.Add, null, tint = colors.onPrimary)
                            Spacer(Modifier.width(6.dp))
                        }
                        Text("New chat", color = colors.onPrimary, style = fonts.titleSmall, textAlign = TextAlign.Center)
                    }
                    Box {
                        Glyph(Icons.Rounded.ExpandMore, "New chat options", !w.busy, colors.onPrimary) { newMenu = true }
                        DropdownMenu(newMenu, { newMenu = false }, shape = smallRound) {
                            DropdownMenuItem(text = { Text("Temporary chat") }, onClick = { newMenu = false; w.newChat(temporary = true) })
                            DropdownMenuItem(text = { Text("Saved chat") }, onClick = { newMenu = false; w.newChat(temporary = false) })
                        }
                    }
                }
                Row(Modifier.background(colors.surfaceContainerHigh, CircleShape).padding(horizontal = 4.dp)) {
                    Glyph(Icons.Rounded.Search, "Search chats", tint = if (searching) colors.primary else colors.onSurface) {
                        if (searching) stopSearch() else searching = true
                    }
                    Glyph(Icons.Rounded.Settings, "Settings") { w.navigate(Page.Settings) }
                }
            }
        }
    }
    menu?.let { c ->
        ChatActions(w, c, { menu = null }, export = { export(c) })
    }
}

@Composable
private fun HistoryLink(icon: androidx.compose.ui.graphics.vector.ImageVector, text: String, click: () -> Unit) {
    Row(Modifier.fillMaxWidth().clip(smallRound).clickable(onClick = click).heightIn(min = 56.dp)
        .padding(horizontal = 12.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(icon, null, Modifier.size(24.dp))
        Spacer(Modifier.width(14.dp))
        Text(text, style = fonts.titleMedium)
    }
}

@Composable
fun ChatActions(w: Workspace, c: Chat, close: () -> Unit, controls: (() -> Unit)? = null, export: (() -> Unit)? = null) {
    var rename by remember { mutableStateOf(false) }
    var remove by remember { mutableStateOf(false) }
    var title by remember { mutableStateOf(c.title) }
    val profile = w.profiles.find { it.id == c.profileId }
    when {
        remove -> Confirm("Delete conversation?", "“${c.title}” and its attachments and saved audio will be removed. Other branches stay intact.",
            "Delete", close, true) { w.remove(c.id) }
        rename -> AlertDialog(onDismissRequest = close, title = { Text("Rename conversation") },
            text = { Field("Title", title) { title = it.take(120) } }, confirmButton = {
                TextButton({ w.change(c.id) { it.copy(title = title.trim()) }; close() }, enabled = title.isNotBlank()) { Text("Save") }
            }, dismissButton = { TextButton(close) { Text("Cancel") } })
        else -> Sheet(c.title, close) {
            Text("${profile?.display(w.prefs.hideHosts).orEmpty()}\n${c.model}", style = fonts.bodyMedium, color = colors.onSurfaceVariant)
            Panel {
                if (controls != null && !c.realtime) Line(Icons.Rounded.Tune, "Chat controls", enabled = !w.busy) { close(); controls() }
                if (c.temporary) {
                    Line(Icons.Rounded.DeleteOutline, "End temporary chat", "Discards this session on the device. Servers may keep their own records.", enabled = !w.busy, danger = true) {
                        close(); w.leaveTemporary()
                    }
                } else {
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
                if (controls != null) Line(Icons.Rounded.Add, "New chat", enabled = !w.busy) { close(); w.newChat() }
            }
            Line(Icons.Rounded.Settings, "Settings") { close(); w.navigate(Page.Settings) }
        }
    }
}
