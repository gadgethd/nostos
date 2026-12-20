package dev.nostos.ui

import android.graphics.BitmapFactory
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.*
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.*
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.*
import androidx.compose.ui.input.key.*
import androidx.compose.ui.platform.*
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.*
import androidx.compose.ui.text.input.*
import androidx.compose.ui.text.style.*
import androidx.compose.ui.unit.*
import dev.nostos.*
import dev.nostos.core.*
import dev.nostos.core.Role
import dev.nostos.data.Attachments
import dev.nostos.net.parseObject
import dev.nostos.tools.DeviceMcp
import dev.nostos.tools.PageExcerpt
import dev.nostos.tools.PageMatches
import java.time.OffsetDateTime
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import kotlinx.coroutines.*
import java.util.Base64

@Composable
fun ChatScreen(w: Workspace) {
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val wide = maxWidth >= 820.dp
        Row {
            if (wide) {
                Box(Modifier.width(304.dp)) { HistoryScreen(w, rail = true) }
                VerticalDivider(color = colors.outlineVariant)
            }
            Box(Modifier.weight(1f), contentAlignment = Alignment.TopCenter) {
                ChatPane(w, wide)
            }
        }
    }
}

@Composable
private fun ChatPane(w: Workspace, wide: Boolean) {
    val c = w.chat
    val p = w.profile
    var actions by remember { mutableStateOf(false) }
    var controls by remember { mutableStateOf(false) }
    var models by remember { mutableStateOf(false) }
    val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/markdown")) { uri ->
        if (uri != null) w.export(uri)
    }
    Column(Modifier.readingWidth().fillMaxHeight(), horizontalAlignment = Alignment.CenterHorizontally) {
        Row(Modifier.fillMaxWidth().heightIn(min = 68.dp).padding(horizontal = 6.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically) {
            if (!wide) Glyph(Icons.Rounded.Menu, "Conversations") { w.navigate(Page.History) }
            if (p != null && c != null) {
                Column(Modifier.weight(1f).clip(smallRound).clickable(enabled = !w.busy, onClickLabel = "Choose model and endpoint") {
                    models = true
                }.heightIn(min = 50.dp).padding(horizontal = 6.dp),
                    verticalArrangement = Arrangement.Center) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(c.model, style = fonts.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false))
                        Icon(Icons.Rounded.ExpandMore, null, modifier = Modifier.size(19.dp))
                    }
                    Text(p.display(w.prefs.hideHosts), color = if (p.trusted) colors.tertiary else colors.onSurfaceVariant,
                        maxLines = 2, overflow = TextOverflow.Ellipsis, style = fonts.bodySmall)
                }
                if (!wide) Glyph(Icons.Rounded.AddComment, "New chat", !w.busy) { w.newChat() }
                Glyph(Icons.Rounded.MoreHoriz, "Chat options") { actions = true }
            } else {
                Box(Modifier.weight(1f), contentAlignment = Alignment.Center) { Wordmark() }
                Glyph(Icons.Rounded.Settings, "Settings") { w.navigate(Page.Settings) }
            }
        }
        if (w.switching) {
            Box(Modifier.weight(1f), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
        } else if (c == null) {
            Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 32.dp),
                verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
                Harbor(Modifier.width(184.dp))
                Spacer(Modifier.height(24.dp))
                Text("Your space is ready", style = fonts.headlineMedium, textAlign = TextAlign.Center)
                Spacer(Modifier.height(10.dp))
                Text("Connect a reachable server to start chatting. Saved conversations are always available offline.",
                    textAlign = TextAlign.Center, color = colors.onSurfaceVariant)
            }
            Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (w.voiceReady()) Primary("New voice session", Icons.Rounded.GraphicEq) { w.navigate(Page.Voice) }
                Primary(if (w.selected == null) "Connect an endpoint" else "New chat", Icons.Rounded.Add) {
                    if (w.selected == null) w.editProfile() else w.newChat()
                }
                if (w.profiles.isNotEmpty()) OutlinedButton({ models = true }, Modifier.fillMaxWidth()) { Text("Choose a model") }
            }
        } else {
            if (w.messages.isEmpty()) {
                Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(26.dp),
                    horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
                    Harbor(Modifier.width(150.dp))
                    Spacer(Modifier.height(20.dp))
                    Text("What’s on your mind?", style = fonts.headlineMedium, textAlign = TextAlign.Center)
                    Spacer(Modifier.height(10.dp))
                    Text("Messages go to ${p?.name} when you send.\nYour history stays on this device.",
                        textAlign = TextAlign.Center, style = fonts.bodyMedium, color = colors.onSurfaceVariant)
                }
            } else {
                key(c.id) { Box(Modifier.weight(1f)) { Thread(w) } }
            }
            when {
                c.archived -> Box(Modifier.padding(16.dp)) {
                    Primary("Restore to reply", Icons.Rounded.Unarchive) { w.change(c.id) { it.copy(archived = false) } }
                }
                c.realtime -> Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text("Realtime session history · new sessions start without previous audio or messages.",
                        style = fonts.bodyMedium, color = colors.onSurfaceVariant)
                    Primary("New voice session", Icons.Rounded.GraphicEq) { w.navigate(Page.Voice) }
                }
                else -> Composer(w, controls = { controls = true }) { w.navigate(Page.Voice) }
            }
        }
    }
    if (actions && c != null) ChatActions(w, c, { actions = false }, { controls = true }) { save.launch("Nostos.md") }
    if (controls && c != null) ControlsSheet(w) { controls = false }
    if (models) ModelPicker(w) { models = false }
}

@Composable
fun Thread(w: Workspace, compact: Boolean = false) {
    val messages = w.messages
    val list = rememberLazyListState(initialFirstVisibleItemIndex = messages.size)
    val scope = rememberCoroutineScope()
    var following by remember { mutableStateOf(true) }
    val last = messages.lastOrNull()
    LaunchedEffect(list) {
        snapshotFlow { list.isScrollInProgress to list.canScrollForward }.collect { (scrolling, ahead) ->
            if (scrolling || !ahead) following = !ahead
        }
    }
    LaunchedEffect(last?.id) { if (last != null) following = true }
    LaunchedEffect(last?.id, last?.text?.length, last?.status, last?.cards, following) {
        if (following && messages.isNotEmpty() && !list.isScrollInProgress) {
            // A thread can first compose within a measure pass (tablet, overlay or recreation).
            // Schedule a scroll on the next layout instead of forcing nested measurement.
            list.requestScrollToItem(messages.size)
        }
    }
    Box(Modifier.fillMaxSize()) {
        LazyColumn(Modifier.fillMaxSize(), state = list, contentPadding = PaddingValues(
            horizontal = if (compact) 12.dp else 19.dp, vertical = if (compact) 10.dp else 16.dp),
            verticalArrangement = Arrangement.spacedBy(if (compact) 10.dp else 19.dp)) {
            items(messages, key = { it.id }) { m ->
                MessageView(w, m, compact)
            }
            item { Spacer(Modifier.height(1.dp)) }
        }
        if (!following && list.canScrollForward) SmallFloatingActionButton({
            following = true
            scope.launch { list.animateScrollToItem(messages.size) }
        }, modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 6.dp), shape = CircleShape) {
            Icon(Icons.Rounded.ArrowDownward, "Jump to latest")
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun MessageView(w: Workspace, m: Message, compact: Boolean) {
    var menu by remember { mutableStateOf(false) }
    var retry by remember { mutableStateOf(false) }
    var summary by remember { mutableStateOf(false) }
    val context = LocalContext.current
    val mine = m.role == Role.User
    val editable = !w.busy && w.chat?.realtime == false && !compact
    if (mine) {
        Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.End) {
            Surface(Modifier.fillMaxWidth(.88f).wrapContentWidth(Alignment.End)
                .combinedClickable(onClickLabel = "Message actions", onLongClick = { menu = true }, onClick = { menu = true }),
                color = colors.primaryContainer, contentColor = colors.onPrimaryContainer,
                shape = RoundedCornerShape(22.dp, 22.dp, 6.dp, 22.dp)) {
                Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    m.file?.let { AttachmentRow(it) }
                    if (m.voice) Icon(Icons.Rounded.GraphicEq, "Voice", Modifier.size(18.dp))
                    if (m.text.isNotBlank()) Text(m.text, style = fonts.bodyLarge)
                }
            }
        }
    } else {
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(9.dp)) {
            if (!compact) Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Mark(26.dp)
                Text("Nostos", style = fonts.titleSmall)
                if (m.voice) Icon(Icons.Rounded.GraphicEq, "Voice", Modifier.size(18.dp), tint = colors.onSurfaceVariant)
                if (m.status == Status.Writing) {
                    CircularProgressIndicator(Modifier.size(15.dp), strokeWidth = 1.8.dp)
                    Text(w.activity.ifEmpty { "Waiting" }, color = colors.onSurfaceVariant, style = fonts.bodySmall)
                }
            } else if (m.status == Status.Writing && m.text.isEmpty()) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (m.summary.isNotEmpty()) {
                Panel {
                    Line(Icons.Rounded.Lightbulb, "Reasoning summary", end = {
                        Icon(if (summary) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore, null)
                    }) { summary = !summary }
                    if (summary) Text(m.summary, Modifier.padding(16.dp), style = fonts.bodyMedium)
                }
            }
            m.cards.forEach { ToolTile(it) }
            if (m.text.isNotEmpty()) Markdown(m.text)
            if (m.note.isNotBlank()) Hint(m.note, error = m.status == Status.Failed, warning = m.status == Status.Interrupted)
            if (m.status != Status.Writing && !compact) {
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                    if (m.text.isNotBlank()) Glyph(Icons.Rounded.ContentCopy, "Copy reply", tint = colors.onSurfaceVariant) { copyText(context, m.text) }
                    if (editable) Glyph(Icons.Rounded.Refresh, "Regenerate", tint = colors.onSurfaceVariant) { retry = true }
                    Glyph(Icons.Rounded.MoreHoriz, "Reply actions", tint = colors.onSurfaceVariant) { menu = true }
                    val usage = m.usage
                    val info = buildList {
                        usage.input?.let { add("$it in") }
                        usage.output?.let { add("$it out") }
                        usage.cached?.let { add("$it cached") }
                    }
                    if (info.isNotEmpty()) Text(info.joinToString(" · "), modifier = Modifier.weight(1f), style = fonts.bodySmall,
                        textAlign = TextAlign.End, color = colors.onSurfaceVariant)
                }
            }
        }
    }
    if (menu) Sheet(if (mine) "Your message" else "Reply details", { menu = false }) {
        if (!mine) {
            val info = buildList {
                m.firstTokenMs?.let { add("First text · $it ms") }
                m.usage.reasoning?.let { add("Reasoning tokens · $it") }
                m.usage.cached?.let { add("Cached input · $it tokens") }
            }
            if (info.isNotEmpty()) Text(info.joinToString("\n"), style = fonts.bodyMedium)
        }
        Panel {
            Line(Icons.Rounded.ContentCopy, "Copy message", enabled = m.text.isNotEmpty()) { copyText(context, m.text); menu = false }
            if (editable) {
                if (mine) Line(Icons.Rounded.Edit, "Edit in new branch") { menu = false; w.branch(m, edit = true) }
                if (!mine) Line(Icons.Rounded.Refresh, "Regenerate in new branch") { menu = false; retry = true }
                Line(Icons.AutoMirrored.Rounded.AltRoute, "Branch from here", "Keeps the original conversation intact.") { menu = false; w.branch(m) }
            }
        }
    }
    if (retry) Confirm("Regenerate in a branch?", "The previous request will be sent again to ${w.profile?.name} · ${w.chat?.model}. Remote actions may repeat. Your original chat stays intact.",
        "Regenerate", { retry = false }) { w.branch(m, retry = true) }
}

@Composable
fun ToolTile(card: ToolCard) {
    var expanded by remember { mutableStateOf(false) }
    val panel = remember(card) { dev.nostos.tools.ShowPanel.from(card) }
    if (panel != null) PanelView(panel, Modifier.padding(vertical = 6.dp))
    val page = remember(card) { PageExcerpt.restore(card) }
    val title = when {
        panel != null -> "On-screen panel"
        card.server -> "Server · ${card.name}"
        card.name == DeviceMcp.READ -> "Read web page"
        card.name == DeviceMcp.WIKI -> "Wikipedia"
        card.name == DeviceMcp.SEARCH -> "Search this chat’s pages"
        card.name == DeviceMcp.TIME -> "Local time"
        else -> card.name.replaceFirstChar { it.uppercase() }
    }
    val matches = remember(card) { PageMatches.restore(card) }
    val summary = remember(card) {
        when {
            card.server || card.stage != "Completed" -> card.stage
            page != null -> page.title
            matches != null -> when {
                matches.searched == 0 -> "No saved pages in this chat"
                matches.matches.isEmpty() -> "No matches in ${matches.searched} saved " +
                    if (matches.searched == 1) "page" else "pages"
                matches.matches.size == 1 -> "1 match · ${matches.matches.first().title}"
                else -> "${matches.matches.size} matches · ${matches.searched} pages searched"
            }
            card.name == DeviceMcp.TIME -> runCatching {
                val time = OffsetDateTime.parse(parseObject(card.result).getString("local_time"))
                val local = time.format(DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM, FormatStyle.SHORT))
                "$local · UTC" + time.offset.id.removePrefix("Z")
            }.getOrDefault(card.stage)
            card.name == "calculator" -> "Completed · ${card.result}"
            else -> card.stage
        }
    }
    Surface(modifier = Modifier.fillMaxWidth(), shape = smallRound, color = colors.surfaceContainer,
        onClick = { expanded = !expanded }) {
        Column(Modifier.padding(horizontal = 14.dp, vertical = 12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Icon(when (card.name) {
                    "calculator" -> Icons.Rounded.Calculate
                    DeviceMcp.TIME -> Icons.Rounded.Schedule
                    DeviceMcp.WIKI, DeviceMcp.READ -> Icons.Rounded.Public
                    DeviceMcp.SEARCH -> Icons.AutoMirrored.Rounded.ManageSearch
                    else -> Icons.Rounded.Build
                }, null, tint = colors.primary)
                Column(Modifier.weight(1f)) {
                    Text(title, style = fonts.titleSmall)
                    Text(summary, style = fonts.bodySmall, color = colors.onSurfaceVariant, maxLines = 2,
                        overflow = TextOverflow.Ellipsis)
                }
                Icon(if (expanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                    if (expanded) "Hide tool details" else "Inspect tool call")
            }
            if (expanded) {
                SelectionContainer {
                    Column(Modifier.padding(top = 10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("Call · " + card.id, style = fonts.bodySmall)
                        if (card.server) Text("Managed by the remote server.", style = fonts.bodyMedium)
                        else if (page != null) {
                            Text(page.url, style = fonts.bodySmall, color = colors.primary)
                            Text(page.text, style = fonts.bodyMedium)
                            Text("Tool request", style = fonts.labelLarge)
                            Text(card.arguments, fontFamily = FontFamily.Monospace, style = fonts.bodySmall)
                            if (page.links.isNotEmpty()) Text("Links on this page", style = fonts.labelLarge)
                            page.links.forEach { (label, link) -> Text("$label\n$link", style = fonts.bodySmall) }
                        } else if (matches != null) {
                            Text(card.arguments, fontFamily = FontFamily.Monospace, style = fonts.bodySmall)
                            matches.matches.forEach { match ->
                                HorizontalDivider(color = colors.outlineVariant)
                                Text(match.title, style = fonts.titleSmall)
                                Text(match.url, style = fonts.bodySmall, color = colors.primary)
                                Text(match.text, style = fonts.bodyMedium)
                            }
                        } else {
                            Text(card.arguments, fontFamily = FontFamily.Monospace, style = fonts.bodyMedium)
                            if (card.result.isNotEmpty()) Text("Result · " + card.result, style = fonts.bodyMedium)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun AttachmentRow(file: Attachment, remove: (() -> Unit)? = null) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(9.dp)) {
        if (file.kind == Kind.Image) {
            val bitmap by produceState<ImageBitmap?>(null, file) {
                value = withContext(Dispatchers.Default) {
                    val bytes = Base64.getDecoder().decode(file.data)
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size,
                        BitmapFactory.Options().apply { inSampleSize = 4 })?.asImageBitmap()
                }
            }
            bitmap?.let { Image(it, "Image attachment", Modifier.size(80.dp).clip(smallRound)) }
        } else Icon(Icons.Rounded.Description, "Document")
        Text(file.name, style = fonts.bodyMedium, modifier = Modifier.weight(1f, fill = false),
            maxLines = 2, overflow = TextOverflow.Ellipsis)
        if (remove != null) Glyph(Icons.Rounded.Close, "Remove attachment", click = remove)
    }
}

@Composable
fun Composer(w: Workspace, compact: Boolean = false, controls: (() -> Unit)? = null, voice: () -> Unit) {
    val c = w.chat ?: return
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        w.pickingAssistantFile = false
        uri?.let(w::attach)
    }
    if (compact && w.assistantFileRequest) LaunchedEffect(Unit) {
        w.assistantFileRequest = false
        w.pickingAssistantFile = true
        pick.launch(Attachments.types.filterNot { it == "application/pdf" && w.profile?.protocol != Protocol.Responses }.toTypedArray())
    }
    var attach by remember { mutableStateOf(false) }
    val services = w.prefs.voice
    val send = w.canSend
    val sending = w.sending
    val keyboard = LocalSoftwareKeyboardController.current
    LaunchedEffect(sending) { if (sending) keyboard?.hide() }
    Column(Modifier.fillMaxWidth().padding(horizontal = if (compact) 0.dp else 12.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (w.attachmentLoading) LinearProgressIndicator(Modifier.fillMaxWidth())
        c.attachment?.let { file ->
            Panel {
                Box(Modifier.padding(horizontal = 14.dp, vertical = 4.dp)) {
                    AttachmentRow(file) { w.change(c.id) { it.copy(attachment = null) } }
                }
            }
        }
        Surface(shape = RoundedCornerShape(29.dp), color = colors.surfaceContainerLowest, tonalElevation = 0.dp,
            border = BorderStroke(1.dp, colors.outlineVariant), shadowElevation = if (LocalDark.current) 0.dp else 2.dp) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 5.dp, vertical = 5.dp), verticalAlignment = Alignment.Bottom) {
                if (!compact) Glyph(Icons.Rounded.Add, "Attachments and controls", !w.busy, colors.primary) { attach = true }
                BasicTextField(c.draft, w::draft,
                    modifier = Modifier.weight(1f).heightIn(min = 48.dp).padding(horizontal = if (compact) 14.dp else 2.dp)
                        .onPreviewKeyEvent {
                            if (w.prefs.enterToSend && it.key == Key.Enter && !it.isShiftPressed && it.type == KeyEventType.KeyDown) {
                                if (send) w.send()
                                true
                            } else false
                        }.semantics { contentDescription = "Message" },
                    textStyle = fonts.bodyLarge.copy(color = colors.onSurface), cursorBrush = SolidColor(colors.primary),
                    keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences,
                        imeAction = if (w.prefs.enterToSend) ImeAction.Send else ImeAction.Default),
                    keyboardActions = KeyboardActions(onSend = { if (send) w.send() }),
                    maxLines = if (compact) 3 else 6,
                    decorationBox = { field ->
                        Box(Modifier.padding(vertical = 12.dp), contentAlignment = Alignment.CenterStart) {
                            if (c.draft.isEmpty()) Text(if (compact) "Ask Nostos" else "Message", color = colors.onSurfaceVariant)
                            field()
                        }
                    })
                if (!compact && !send && !sending && controls != null)
                    Glyph(Icons.Rounded.Tune, "Chat controls", !w.busy, colors.onSurfaceVariant, controls)
                FilledIconButton(onClick = { if (sending) w.stop() else if (send) w.send() else voice() },
                    enabled = sending || !w.busy, modifier = Modifier.size(48.dp)) {
                    Icon(when { sending -> Icons.Rounded.Stop; send -> Icons.Rounded.ArrowUpward; else -> Icons.Rounded.GraphicEq },
                        when { sending -> "Stop response"; send -> "Send message"; else -> "Voice" })
                }
            }
        }
    }
    if (attach) Sheet("Add to this chat", { attach = false }) {
        val image = w.profile?.info(c.model)?.image
        Hint(when (image) {
            true -> "This model reports vision support. Only the selected file will be attached."
            false -> "The current model reports no vision support. Text documents can still be sent."
            null -> "Image support is unverified. Text files are included as plain text."
        }, warning = image != true)
        Panel {
            Line(Icons.Rounded.AttachFile, "Choose a file", "Photos up to 12 MB, UTF-8 text up to 96 KB" +
                if (w.profile?.protocol == Protocol.Responses) " or PDF up to 600 KB." else ".") {
                attach = false
                pick.launch(Attachments.types.filterNot { it == "application/pdf" && w.profile?.protocol != Protocol.Responses }.toTypedArray())
            }
            if (controls != null) Line(Icons.Rounded.Tune, "Chat controls") { attach = false; controls() }
            Line(Icons.Rounded.GraphicEq, "Voice", services.mode.label) { attach = false; voice() }
        }
        Text("Selected files are copied into local history and sent with the conversation. Images are re-encoded as JPEG.",
            style = fonts.bodySmall, color = colors.onSurfaceVariant)
    }
}
