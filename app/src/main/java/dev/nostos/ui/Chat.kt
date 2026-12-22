package dev.nostos.ui

import android.graphics.BitmapFactory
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
import dev.nostos.tools.WebQuery
import dev.nostos.tools.SearchOutage
import dev.nostos.tools.DeviceMcp
import dev.nostos.tools.PageExcerpt
import dev.nostos.tools.PageMatches
import java.time.OffsetDateTime
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import kotlinx.coroutines.*
import java.util.Base64
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import kotlin.math.abs

/** Start at the empty Home surface or an idle composer. Message scrolling stays independent. */
internal fun Modifier.newChatGesture(w: Workspace): Modifier = pointerInput(w, w.chat?.id) {
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
        if (w.busy || w.inAssistant) return@awaitEachGesture
        var dragging = false
        while (true) {
            val touch = awaitPointerEvent(PointerEventPass.Initial).changes.singleOrNull()
                ?: return@awaitEachGesture
            if (touch.id != down.id || touch.isConsumed) return@awaitEachGesture
            val delta = touch.position - down.position
            if (!dragging && delta.getDistance() >= viewConfiguration.touchSlop) {
                if (delta.y >= -abs(delta.x)) return@awaitEachGesture
                dragging = true
            }
            if (dragging) touch.consume()
            if (!touch.pressed) {
                if (dragging && -delta.y >= 92.dp.toPx() && -delta.y > abs(delta.x) && !w.busy) w.newChat()
                break
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ChatScreen(w: Workspace, export: (Chat) -> Unit = rememberMarkdownExport(w)) {
    val c = w.chat
    val p = w.profile
    val home = w.messages.isEmpty()
    val intro = remember { home && !w.introPlayed }
    if (intro) SideEffect { w.introPlayed = true }
    var actions by remember { mutableStateOf(false) }
    var controls by remember { mutableStateOf(false) }
    var models by remember { mutableStateOf(false) }
    fun voice() {
        if (!w.busy) {
            if (p == null) w.editProfile() else w.navigate(Page.Voice)
        }
    }
    BoxWithConstraints(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
        val typingInSmallWindow = WindowInsets.isImeVisible && maxHeight < 405.dp
        val available = maxHeight
        Column(Modifier.readingWidth().fillMaxHeight(), horizontalAlignment = Alignment.CenterHorizontally) {
            if (!typingInSmallWindow || c == null) Row(Modifier.fillMaxWidth().padding(
                horizontal = 16.dp, vertical = if (available < 340.dp) 1.dp else 8.dp),
                verticalAlignment = Alignment.CenterVertically) {
                BubbleAction(Icons.AutoMirrored.Rounded.ShortText, "Conversations", !w.switching) { w.navigate(Page.History) }
                Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
                    val otherServer = p != null && p.id != w.prefs.selected
                    if (c != null && (c.temporary || !home || otherServer)) {
                        Column(Modifier.clip(smallRound).clickable(enabled = !w.busy,
                            role = androidx.compose.ui.semantics.Role.Button,
                            onClickLabel = if (c.temporary) "Chat options" else "Choose model") {
                            if (c.temporary) actions = true else models = true
                        }.heightIn(min = 48.dp).padding(horizontal = 8.dp), verticalArrangement = Arrangement.Center,
                            horizontalAlignment = Alignment.CenterHorizontally) {
                            Text(if (c.temporary) "Temporary" else c.model.ifBlank { "Choose model" },
                                maxLines = 1, overflow = TextOverflow.Ellipsis,
                                style = fonts.titleMedium, color = if (c.temporary) colors.primary else colors.onSurface)
                            if (p != null && (otherServer || !home && (w.profiles.size > 1 || c.temporary)))
                                Text(if (c.temporary && !otherServer) c.model else p.name, style = fonts.bodySmall,
                                    color = colors.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
                if (p != null) {
                    Row(Modifier.background(colors.surfaceContainerHigh, CircleShape), verticalAlignment = Alignment.CenterVertically) {
                        Glyph(Icons.Rounded.GraphicEq, "Voice mode", !w.busy && c?.archived != true, click = ::voice)
                        if (!home || c?.draft?.isNotBlank() == true) Glyph(Icons.Rounded.MoreVert, "Chat options") { actions = true }
                    }
                } else BubbleAction(Icons.Rounded.Settings, "Settings") { w.navigate(Page.Settings) }
            }
            Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                when {
                    w.switching -> CircularProgressIndicator()
                    home -> BoxWithConstraints(Modifier.fillMaxSize().newChatGesture(w),
                        contentAlignment = Alignment.Center) {
                        val homeDiameter = (maxWidth * .36f).coerceIn(150.dp, 220.dp)
                        val size = minOf(homeDiameter, maxHeight * .68f, maxWidth * .49f)
                        if (size >= 56.dp) Column(Modifier.clip(smallRound)
                            .clickable(enabled = !w.busy, interactionSource = remember { androidx.compose.foundation.interaction.MutableInteractionSource() },
                                indication = null, role = androidx.compose.ui.semantics.Role.Button,
                                onClickLabel = if (p == null) "Connect server" else "Start voice mode",
                                onClick = ::voice),
                            horizontalAlignment = Alignment.CenterHorizontally) {
                            Beacon(Modifier.size(size), launch = intro)
                            if (size >= 80.dp) Text(if (p == null) "Connect a server" else "Tap to talk",
                                style = fonts.bodyLarge, color = colors.onSurfaceVariant, textAlign = TextAlign.Center)
                        }
                    }
                    else -> key(c?.id) { Thread(w, belowStatusBar = typingInSmallWindow) }
                }
            }
            if (c == null || p == null) {
                Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 14.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Caption("Saved conversations are available offline in History.", Modifier.align(Alignment.CenterHorizontally))
                    Primary(if (w.selected == null) "Add server" else "New chat") {
                        if (w.selected == null) w.editProfile() else w.newChat()
                    }
                }
            } else if (c.archived) {
                Box(Modifier.padding(16.dp)) { Primary("Restore conversation") { w.change(c.id) { it.copy(archived = false) } } }
            } else {
                if (p.settings.tools.offerAssistant && available >= 390.dp && c.draft.isBlank() && !w.busy)
                    EnableAssistant(w, p, compact = true)
                if (available >= 236.dp) PanelShortcut(w, Modifier.padding(horizontal = 16.dp))
                key(c.id) { Box(Modifier.heightIn(max = available)) { Composer(w, controls = { controls = true }, voice = ::voice) } }
            }
        }
    }
    if (actions && c != null) ChatActions(w, c, { actions = false }, { controls = true }) { export(c) }
    if (controls && c != null) ControlsSheet(w) { controls = false }
    if (models) ModelPicker(w) { models = false }
}

@Composable
fun Thread(w: Workspace, compact: Boolean = false, belowStatusBar: Boolean = false) {
    val messages = w.messages
    val list = rememberLazyListState(initialFirstVisibleItemIndex = messages.size)
    val scope = rememberCoroutineScope()
    var following by remember { mutableStateOf(true) }
    val last = messages.lastOrNull()
    val newPanel = w.chat?.panel?.card?.let { it in last?.cards.orEmpty() } == true
    LaunchedEffect(list) {
        snapshotFlow { list.isScrollInProgress to list.canScrollForward }.collect { (scrolling, ahead) ->
            if (scrolling || !ahead) following = !ahead
        }
    }
    LaunchedEffect(last?.id) { if (last != null) following = true }
    LaunchedEffect(list, following, newPanel) {
        if (following) {
            // IME and composer size changes can otherwise leave the last reply below the viewport.
            snapshotFlow { list.layoutInfo.viewportSize.height }.collect {
                if (!list.isScrollInProgress && following) {
                    val count = w.messages.size
                    if (count > 0) list.requestScrollToItem(if (newPanel) count - 1 else count)
                }
            }
        }
    }
    LaunchedEffect(last?.id, last?.text?.length, last?.status, last?.cards, newPanel, following) {
        if (following && messages.isNotEmpty() && !list.isScrollInProgress) {
            // A thread can first compose within a measure pass (tablet, overlay or recreation).
            // Schedule a scroll on the next layout instead of forcing nested measurement.
            list.requestScrollToItem(if (newPanel) messages.lastIndex else messages.size)
        }
    }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        // A landscape keyboard can leave a strip shorter than a line of text.
        // Keep the scroll state above this boundary so dismissing it restores the thread.
        val inset = if (compact) 10.dp else 16.dp
        val line = with(LocalDensity.current) { fonts.bodyLarge.lineHeight.toDp() }
        val minimum = inset * 2 + maxOf(48.dp, line)
        if (maxHeight < minimum) return@BoxWithConstraints
        // Without a header the scrolled text can touch the clock. Keep a
        // fixed gap outside the list, using only space above its minimum.
        val gap = if (belowStatusBar) minOf(8.dp, maxHeight - minimum) else 0.dp
        LazyColumn(Modifier.fillMaxSize().padding(top = gap), state = list, contentPadding = PaddingValues(
            horizontal = if (compact) 12.dp else 19.dp, vertical = inset),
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

@OptIn(ExperimentalFoundationApi::class, ExperimentalLayoutApi::class)
@Composable
fun MessageView(w: Workspace, m: Message, compact: Boolean) {
    var menu by remember { mutableStateOf(false) }
    var retry by remember { mutableStateOf(false) }
    var summary by remember { mutableStateOf(false) }
    val context = LocalContext.current
    val mine = m.role == Role.User
    val editable = !w.busy && !compact
    val recording = w.recordings.find { it.message == m.id }
    val playing = w.playing == m.id
    if (mine) {
        Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.End) {
            Surface(Modifier.fillMaxWidth(.86f).wrapContentWidth(Alignment.End)
                .combinedClickable(onClickLabel = "Message actions", onLongClick = { menu = true }, onClick = { menu = true }),
                color = colors.primaryContainer, contentColor = colors.onPrimaryContainer,
                shape = RoundedCornerShape(22.dp, 22.dp, 8.dp, 22.dp)) {
                Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    m.file?.let { AttachmentRow(it) }
                    if (m.voice) Icon(Icons.Rounded.GraphicEq, "Voice", Modifier.size(18.dp))
                    if (m.text.isNotBlank()) Text(m.text, style = fonts.bodyLarge)
                    if (m.note.isNotBlank()) Text(m.note, style = fonts.bodySmall)
                }
            }
        }
    } else {
        Column(Modifier.fillMaxWidth()) {
            Surface(Modifier.fillMaxWidth(), shape = RoundedCornerShape(24.dp), color = colors.surfaceContainerLowest) {
                Column(Modifier.padding(17.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Beacon(Modifier.size(34.dp), live = false)
                        Text(m.model.ifBlank { w.chat?.model.orEmpty().ifBlank { "Nostos" } },
                            style = fonts.titleMedium, modifier = Modifier.weight(1f), maxLines = 3, overflow = TextOverflow.Ellipsis)
                        if (m.voice) Icon(Icons.Rounded.GraphicEq, "Voice", Modifier.size(18.dp), tint = colors.onSurfaceVariant)
                    }
                    if (m.status == Status.Writing) Row(verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(Modifier.size(15.dp), strokeWidth = 1.8.dp)
                        Spacer(Modifier.width(9.dp))
                        Caption(w.activity.ifEmpty { "Waiting" })
                    }
                    if (m.summary.isNotEmpty()) {
                        Panel(color = colors.surfaceContainerHigh) {
                            Line(Icons.Rounded.Lightbulb, "Reasoning summary", end = {
                                Icon(if (summary) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore, null)
                            }) { summary = !summary }
                            if (summary) Text(m.summary, Modifier.padding(16.dp), style = fonts.bodyMedium)
                        }
                    }
                    AssistantAnswer(w, m) {
                        m.cards.forEach { ToolTile(w, it, active = w.chat?.panel?.card == it) }
                    }
                    if (m.note.isNotBlank()) Hint(m.note, error = m.status == Status.Failed, warning = m.status == Status.Interrupted)
                    if (recording != null && recording.partial) Caption("Partial recording · ${recording.durationMs / 1000} s")
                    if (m.status == Status.Failed && editable) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            TextButton({ retry = true }) { Text("Retry") }
                            TextButton({ w.editProfile(w.profile, w.profile?.protocol?.service) }) { Text("Check server") }
                        }
                    }
                }
            }
            if (m.status != Status.Writing && !compact) {
                FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
                    itemVerticalAlignment = Alignment.CenterVertically) {
                    Row {
                        if (m.text.isNotBlank()) Glyph(Icons.Rounded.ContentCopy, "Copy reply", tint = colors.onSurfaceVariant) { copyText(context, m.text) }
                        if (m.text.isNotBlank() || recording != null) Glyph(
                            if (playing) Icons.Rounded.Stop else Icons.AutoMirrored.Rounded.VolumeUp,
                            when {
                                playing -> "Stop playback"
                                recording != null -> "Replay original audio"
                                m.voice -> "Regenerate speech"
                                else -> "Read aloud"
                            }, !w.busy || playing, if (playing) colors.primary else colors.onSurfaceVariant) { w.play(m) }
                        Glyph(Icons.Rounded.Refresh, "Regenerate", editable, colors.onSurfaceVariant) { retry = true }
                        Glyph(Icons.Rounded.MoreHoriz, "Reply actions", tint = colors.onSurfaceVariant) { menu = true }
                    }
                    // Keep each count with its label. Wrap the whole summary below the
                    // actions if a large font or a long number leaves too little room.
                    val usage = m.usage
                    val info = listOfNotNull(usage.input?.let { "$it\u00a0in" }, usage.output?.let { "$it\u00a0out" })
                    if (info.isNotEmpty()) {
                        val description = listOfNotNull(usage.input?.let { "Input tokens, $it" },
                            usage.output?.let { "Output tokens, $it" }).joinToString(". ")
                        Text(info.joinToString(" · "), style = fonts.bodySmall, color = colors.onSurfaceVariant,
                            modifier = Modifier.clearAndSetSemantics { contentDescription = description })
                    }
                }
            }
            if ((!compact || w.assistantTyping) && w.chat?.panel?.card?.let { it in m.cards } == true) ActivePanel(w, inline = true)
        }
    }
    if (menu) Sheet(if (mine) "Your message" else "Reply details", { menu = false }) {
        if (!mine) {
            val info = buildList {
                m.firstTokenMs?.let { add("First text · $it ms") }
                m.usage.input?.let { add("Input tokens · $it") }
                m.usage.output?.let { add("Output tokens · $it") }
                m.usage.reasoning?.let { add("Reasoning tokens · $it") }
                m.usage.cached?.let { add("Cached input · ${tokenCount(it)}") }
                recording?.let { add("Saved audio · ${it.durationMs} ms · ${it.format.rate} Hz · ${it.format.channels} ch") }
            }
            if (info.isNotEmpty()) Text(info.joinToString("\n"), style = fonts.bodyMedium)
        }
        Panel {
            Line(Icons.Rounded.ContentCopy, "Copy message", enabled = m.text.isNotEmpty()) { copyText(context, m.text); menu = false }
            if (!mine && m.voice && (recording != null || m.text.isNotBlank())) {
                Line(Icons.Rounded.GraphicEq, if (recording != null) "Replay original audio" else "Regenerate speech",
                    if (recording != null) "Plays from this device" else "Sends the text to the selected speech service.",
                    !w.busy) { menu = false; w.play(m) }
            }
            if (editable) {
                if (mine && (!m.voice || m.note.isBlank())) Line(Icons.Rounded.Edit, "Edit in new branch") { menu = false; w.branch(m, edit = true) }
                if (!mine) Line(Icons.Rounded.Refresh, "Regenerate in new branch") { menu = false; retry = true }
                Line(Icons.AutoMirrored.Rounded.AltRoute, "Branch from here",
                    if (w.chat?.temporary == true) "Replaces this temporary conversation." else "Keeps the original conversation intact.") {
                    menu = false
                    w.branch(m)
                }
            }
        }
    }
    if (retry) Confirm("Regenerate in a branch?", "The previous request will be sent again to ${w.profile?.name} · ${w.chat?.model}. Remote actions may repeat." +
        if (w.chat?.temporary == true) " This replaces this temporary session." else " Your original chat stays intact.",
        "Regenerate", { retry = false }) { w.branch(m, retry = true) }
}
@Composable
private fun ToolTile(w: Workspace, card: ToolCard, active: Boolean) {
    val retry = remember(card) {
        if (!card.server && card.name == Ability.Web.tool && card.stage in setOf(SearchOutage.LIMITED, SearchOutage.UNAVAILABLE, "Blocked"))
            runCatching { WebQuery.parse(parseObject(card.arguments)) }.getOrNull() else null
    }
    var search by remember(card.id) { mutableStateOf(false) }
    if (search && retry != null) WebOptions(w, previous = retry) { search = false }
    var expanded by remember(card.id) { mutableStateOf(false) }
    val panel = remember(card) { dev.nostos.tools.ShowPanel.from(card) }
    val page = remember(card) { PageExcerpt.restore(card) }
    val ability = Ability.named(card.name)
    val live = remember(card) {
        if (!card.server && card.stage == "Completed" && ability in setOf(Ability.Weather, Ability.Web, Ability.Places))
            runCatching { parseObject(card.result) }.getOrNull() else null
    }
    val title = when {
        panel != null -> "Displayed " + panel.title
        card.server -> "Server · ${card.name}"
        ability != null -> ability.title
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
            live != null && ability != null -> liveSummary(ability, live)
            ability?.group == ToolGroup.Phone -> "Opened in another app · Check there to finish"
            ability == Ability.Location -> "Shared an approximate position for this request"
            ability == Ability.Agenda -> "Shared calendar details for this request"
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
    Surface(modifier = Modifier.fillMaxWidth(), shape = smallRound, color = colors.surfaceContainerHigh,
        onClick = { expanded = !expanded }) {
        Column(Modifier.padding(horizontal = 14.dp, vertical = 12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Icon(when (card.name) {
                    "calculator" -> Icons.Rounded.Calculate
                    Ability.Web.tool, Ability.Places.tool -> Icons.Rounded.Public
                    Ability.Weather.tool -> Icons.Rounded.WbSunny
                    Ability.Location.tool -> Icons.Rounded.LocationOn
                    Ability.Agenda.tool -> Icons.Rounded.CalendarToday
                    Ability.Reminder.tool -> Icons.Rounded.Notifications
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
            if (retry != null && (expanded || card.stage != "Blocked")) {
                TextButton({ search = true }, enabled = !w.busy) { Text("Review search & provider") }
            }
            if (expanded) {
                // A dismissed or superseded card is still readable offline. Only the
                // current conversation panel can attach a choice to an outgoing turn.
                if (panel != null && !active) {
                    PanelView(panel, Modifier.padding(top = 12.dp), title = false)
                    HorizontalDivider(Modifier.padding(top = 12.dp), color = colors.outlineVariant)
                }
                if (live != null && ability != null) {
                    Spacer(Modifier.height(12.dp))
                    LiveResults(ability, live)
                }
                SelectionContainer {
                    Column(Modifier.padding(top = 10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("Call · " + card.id, style = fonts.bodySmall)
                        if (card.server) Text("Managed by the remote server.", style = fonts.bodyMedium)
                        else if (live != null) Text(card.arguments, fontFamily = FontFamily.Monospace, style = fonts.bodySmall)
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
fun AttachmentRow(file: Attachment, remove: (() -> Unit)? = null) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(9.dp)) {
        if (file.kind == Kind.Image) {
            val bitmap by produceState<ImageBitmap?>(null, file) {
                value = withContext(Dispatchers.Default) {
                    val bytes = Base64.getDecoder().decode(file.data)
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size,
                        BitmapFactory.Options().apply { inSampleSize = 4 })?.asImageBitmap()
                }
            }
            bitmap?.let { Image(it, "Image attachment", Modifier.size(60.dp).clip(smallRound)) }
        } else Icon(Icons.Rounded.Description, "Document")
        Text(file.name, style = fonts.bodyMedium, modifier = Modifier.weight(1f, fill = false),
            maxLines = 2, overflow = TextOverflow.Ellipsis)
        if (remove != null) Glyph(Icons.Rounded.Close, "Remove attachment", click = remove)
    }
}
