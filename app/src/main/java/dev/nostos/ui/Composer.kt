package dev.nostos.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.input.key.*
import androidx.compose.ui.platform.*
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.*
import androidx.compose.ui.text.style.*
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.*
import androidx.lifecycle.viewmodel.compose.viewModel
import dev.nostos.*
import dev.nostos.core.*
import java.lang.ref.WeakReference

/** Grant results are consumed once and only from the resumed activity which requested capture. */
@Composable
fun microphoneAction(denied: () -> Unit, restored: () -> Unit, action: () -> Unit): () -> Unit {
    val context = LocalContext.current
    val lifecycle by androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    var requested by remember { mutableStateOf(false) }
    val invoke by rememberUpdatedState(action)
    fun granted() = context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
    // Returning from Settings may clear a warning, but is never itself a request to capture.
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { if (granted()) restored() }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        if (it) requested = true else denied()
    }
    LaunchedEffect(requested, lifecycle) {
        if (requested && lifecycle == Lifecycle.State.RESUMED) {
            requested = false
            if (granted()) invoke() else denied()
        }
    }
    return {
        if (!granted()) {
            permission.launch(Manifest.permission.RECORD_AUDIO)
        } else if (lifecycle == Lifecycle.State.RESUMED) invoke()
    }
}

@Composable
fun PermissionLink(w: Workspace) {
    val context = LocalContext.current
    TextButton({
        runCatching {
            // Leaving Settings via Home must not leave it behind the next assistant invocation.
            context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, "package:${context.packageName}".toUri())
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }.onFailure { w.notify("Open Android app settings and check Nostos permissions.") }
    }) { Text("Android permissions") }
}

@Composable
private fun DictationRow(w: Workspace) {
    val d = w.dictation
    Surface(color = colors.surfaceContainerHigh, shape = CircleShape) {
        Row(Modifier.fillMaxWidth().padding(5.dp), verticalAlignment = Alignment.CenterVertically) {
            Glyph(Icons.Rounded.Close, "Cancel dictation") { d.cancel() }
            Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
                Text(d.label, style = fonts.titleSmall, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                val meter = colors.primary
                Canvas(Modifier.fillMaxWidth(.7f).height(18.dp).clearAndSetSemantics {}) {
                    val count = 23
                    for (i in 1..count) {
                        val x = size.width * i / (count + 1)
                        val h = 1.dp.toPx() + d.level * (size.height / 2 - 2.dp.toPx()) * (.4f + (i * 13 % 9) * .075f)
                        drawLine(meter, androidx.compose.ui.geometry.Offset(x, center.y - h),
                            androidx.compose.ui.geometry.Offset(x, center.y + h), 2.dp.toPx(), StrokeCap.Round)
                    }
                }
            }
            Glyph(Icons.Rounded.Check, "Use dictation", !d.label.startsWith("Transcribing"), colors.primary) { d.finish() }
        }
    }
}

// An activity may be recreated with an edit in progress. Save only the position in
// memory and check that the workspace still owns the very same draft. Neither a
// temporary message nor the keyboard's composing span belongs in saved state.
private class DraftCursor : ViewModel() {
    data class Position(val id: String, val draft: WeakReference<String>, val range: TextRange, val focused: Boolean)
    var paused: Position? = null
}

// Keep one editor and its input connection when the keyboard leaves room
// for fewer lines. The caret can stay at the same text position while its
// viewport shrinks, so selection changes alone are not enough to reveal it.
@Composable
private fun DraftViewport(layout: TextLayoutResult?, selection: TextRange, lines: Int, field: @Composable () -> Unit) {
    val scroll = remember { ScrollState(0) }
    var previous by remember { mutableStateOf(selection) }
    var followStart by remember { mutableStateOf(false) }
    val height = with(LocalDensity.current) { fonts.bodyLarge.lineHeight.toDp() * lines }
    val visible = scroll.viewportSize
    LaunchedEffect(layout, selection, visible) {
        // A drag can move either end. Keep following that handle across a resize.
        if (selection != previous) {
            followStart = selection.end == previous.end
            previous = selection
        }
        val cursor = if (followStart) selection.start else selection.end
        if (layout == null || visible == 0 || cursor !in 0..layout.layoutInput.text.length) return@LaunchedEffect
        val caret = layout.getCursorRect(cursor)
        val offset = scroll.value
        when {
            caret.top < offset -> scroll.scrollTo(caret.top.toInt())
            caret.bottom > offset + visible -> scroll.scrollTo(kotlin.math.ceil(caret.bottom).toInt() - visible)
        }
    }
    Box(Modifier.fillMaxWidth().heightIn(max = height).verticalScroll(scroll)) { field() }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun Composer(w: Workspace, compact: Boolean = false, controls: (() -> Unit)? = null,
             mic: (() -> Unit)? = null, expand: (() -> Unit)? = null, voice: () -> Unit) {
    val c = w.chat ?: return
    val p = w.profile ?: return
    val keyboard = LocalSoftwareKeyboardController.current
    val manager = LocalFocusManager.current
    val focus = remember { FocusRequester() }
    var focused by remember { mutableStateOf(false) }
    var quick by remember { mutableStateOf(false) }
    var picker by remember { mutableStateOf(false) }
    var inspectAttachment by remember { mutableStateOf(false) }
    var inspectPanel by remember { mutableStateOf(false) }
    var returnFocus by remember { mutableStateOf(false) }
    var denied by remember { mutableStateOf(false) }
    val dictation = w.dictation
    // An externally populated draft (for example, dictation or a restored
    // branch) starts with the cursor after the text. Preserve IME composition
    // and user selection while typing. Never put a draft in saved instance state.
    val cursor = viewModel { DraftCursor() }
    val previous = remember(c.id) { cursor.paused?.takeIf { it.id == c.id && it.draft.get() === c.draft } }
    var resumeFocus by remember(c.id) { mutableStateOf(previous?.focused == true) }
    var editing by remember(c.id) {
        mutableStateOf(TextFieldValue(c.draft, previous?.range ?: TextRange(c.draft.length)))
    }
    val input = if (editing.text == c.draft) editing else TextFieldValue(c.draft, TextRange(c.draft.length))
    if (input != editing) SideEffect { editing = input }
    val start = microphoneAction({ denied = true }, { denied = false }) { w.startDictation() }
    val ime = WindowInsets.isImeVisible
    var hadIme by remember(c.id, dictation.active) { mutableStateOf(false) }
    var keyboardDismissed by remember(c.id) { mutableStateOf(false) }
    LifecycleEventEffect(Lifecycle.Event.ON_PAUSE) {
        // A selection edit can be delivered just before pause, ahead of the next frame.
        val value = editing
        cursor.paused = w.chat?.takeIf { it.id == c.id && it.draft == value.text }?.let {
            DraftCursor.Position(it.id, WeakReference(it.draft), value.selection,
                focused && !keyboardDismissed && !picker && !dictation.active)
        }
    }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { cursor.paused = null }
    val content = c.draft.isNotEmpty() || c.attachment != null
    val expanded = focused || content || quick
    val info = p.info(c.model)
    val action = if (w.sending) "Stop response" else if (content) "Send message" else "Dictate message"
    fun browse() {
        returnFocus = focused
        quick = false
        picker = true
    }
    fun send() {
        if (!w.canSend) return
        quick = false
        manager.clearFocus()
        keyboard?.hide()
        w.send()
    }
    BackHandler(quick) { quick = false }
    LaunchedEffect(w.wantKeyboard, picker, dictation.active) {
        if ((w.wantKeyboard || resumeFocus) && !picker && !dictation.active) {
            withFrameNanos {}
            focus.requestFocus()
            keyboard?.show()
            resumeFocus = false
            w.wantKeyboard = false
        }
    }
    LaunchedEffect(ime, focused, dictation.active) {
        // Collapse an empty composer on Back. A delayed hide from entering
        // dictation must not clear a new selection in the populated editor.
        if (ime || !focused) keyboardDismissed = false
        else if (hadIme && !picker && !quick) {
            keyboardDismissed = true
            if (!content) manager.clearFocus()
        }
        hadIme = ime && focused && !dictation.active
    }
    if (picker) ModelPicker(w, expand) {
        picker = false
        if (returnFocus) w.wantKeyboard = true
    }
    if (denied || dictation.error.isNotEmpty()) {
        fun clear() { denied = false; dictation.dismissError() }
        Sheet("Dictation", ::clear) {
            Caption(if (denied) "Allow microphone access to dictate. You can still type." else dictation.error)
            if (denied) PermissionLink(w)
            if (!w.inAssistant) Secondary("Voice & dictation") { clear(); w.navigate(Page.VoiceSetup, p) }
            else if (expand != null) Secondary("Open Nostos", action = expand)
            Primary("Done", click = ::clear)
        }
    }
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val small = maxHeight < 300.dp
        val flat = maxHeight < 220.dp
        // A landscape IME can leave less than 100 dp. Keep the same editor in composition
        // (including selection and IME connection), putting actions on the same line.
        val singleRow = maxHeight < 146.dp || (c.attachment != null && flat)
        val temporaryMarker = c.temporary && ime && maxHeight < 405.dp
        val inlinePicker = !singleRow && quick && (maxHeight < 465.dp || LocalDensity.current.fontScale > 1.3f)
        val panel = c.panel?.takeIf { it.pending && maxWidth >= 390.dp }
        val leftSlots = 2 + (if (c.attachment != null) 1 else 0) + (if (panel != null) 1 else 0)
        LaunchedEffect(singleRow) { if (singleRow) quick = false }
        if (inspectAttachment && c.attachment != null) {
            Sheet("Attachment", { inspectAttachment = false }) {
                AttachmentRow(c.attachment) {
                    inspectAttachment = false
                    w.change(c.id) { it.copy(attachment = null) }
                }
                if (c.attachment.kind == Kind.Image && info.image != true) {
                    Caption(if (info.image == false) "Choose a model with image support or remove the photo."
                        else "Image support is unverified. The photo will be sent with your message.")
                }
                Primary("Done") { inspectAttachment = false }
            }
        }
        if (inspectPanel) Sheet("Conversation panel", { inspectPanel = false }) { ActivePanel(w, inline = true) }
        Column(Modifier.fillMaxWidth().padding(horizontal = if (compact) 0.dp else 16.dp, vertical = if (small) 4.dp else 10.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)) {
            if (w.attachmentLoading) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (!singleRow && !quick && !dictation.active) c.attachment?.let { file ->
                Surface(Modifier.fillMaxWidth(), color = colors.surfaceContainer, shape = smallRound) {
                    Column(Modifier.padding(start = 14.dp, end = 6.dp, top = 4.dp, bottom = 4.dp)) {
                        AttachmentRow(file) { w.change(c.id) { it.copy(attachment = null) } }
                        if (file.kind == Kind.Image && info.image != true && (!small || info.image == false)) {
                            Text(if (info.image == false) "Choose a model with image support or remove the photo."
                                else "Image support is unverified. The photo will be sent with your message.",
                                style = fonts.bodySmall, color = if (info.image == false) colors.error else colors.onSurfaceVariant)
                        }
                    }
                }
            }
            if (dictation.active) DictationRow(w)
            else {
                val idle = !compact && !expanded && !w.busy
                val gesture = if (idle) Modifier.newChatGesture(w) else Modifier
                val lines = when { inlinePicker || flat -> 1; small -> 2; compact -> 3; else -> 5 }
                var textLayout by remember(c.id) { mutableStateOf<TextLayoutResult?>(null) }
                Surface(Modifier.fillMaxWidth().then(gesture), shape = RoundedCornerShape(29.dp), color = colors.surfaceContainerHigh,
                    shadowElevation = if (LocalDark.current) 0.dp else 1.dp) {
                    Box(Modifier.fillMaxWidth().animateContentSize().padding(5.dp)) {
                        BasicTextField(input, onValueChange = { next ->
                            val current = w.chat
                            // A keyboard can finish composing at the last drawn
                            // caret after a selection moved, before the next frame.
                            // Ignore only that stale span update. Keep text edits
                            // and further movements within the same frame.
                            val staleSpan = editing.selection != input.selection && next.selection == input.selection &&
                                next.text == input.text && next.text == editing.text
                            // Focus loss can deliver a final selection change from the old
                            // editor after dictation or another action replaced the draft.
                            if (!staleSpan && current?.id == c.id && current.draft == editing.text) {
                                if (next.text != current.draft) w.draft(next.text)
                                if (next.text == w.chat?.draft) editing = next
                            }
                        },
                            modifier = Modifier.fillMaxWidth().then(
                                if (singleRow) Modifier.padding(start = (48 * leftSlots + 4).dp, end = 52.dp)
                                else Modifier.padding(horizontal = if (expanded) 14.dp else 49.dp)
                                    .padding(bottom = if (expanded && !inlinePicker) 48.dp else 0.dp))
                                .heightIn(min = 48.dp).focusRequester(focus).onFocusChanged { focused = it.isFocused }
                                .onPreviewKeyEvent {
                                    if (w.prefs.enterToSend && it.key == Key.Enter && !it.isShiftPressed && it.type == KeyEventType.KeyDown) {
                                        send()
                                        true
                                    } else false
                                }.semantics {
                                    contentDescription = "Message"
                                    if (c.temporary) stateDescription = "Temporary chat"
                                    if (idle) customActions = listOf(CustomAccessibilityAction("New chat") { w.newChat(); true })
                                }.testTag("draft"),
                            textStyle = fonts.bodyLarge.copy(color = colors.onSurface), cursorBrush = SolidColor(colors.primary),
                            keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences,
                                imeAction = if (w.prefs.enterToSend) ImeAction.Send else ImeAction.Default),
                            keyboardActions = KeyboardActions(onSend = { send() }),
                            onTextLayout = { textLayout = it },
                            decorationBox = { field ->
                                Row(Modifier.padding(vertical = if (singleRow) 2.dp else 11.dp),
                                    verticalAlignment = Alignment.CenterVertically) {
                                    if (temporaryMarker) Icon(Icons.Rounded.HistoryToggleOff, null,
                                        Modifier.padding(end = 8.dp).size(22.dp), tint = colors.primary)
                                    Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                                        if (c.draft.isEmpty()) Text(if (temporaryMarker) "Temporary chat" else "Ask Nostos",
                                            Modifier.fillMaxWidth(), color = colors.onSurfaceVariant, style = fonts.bodyLarge,
                                            textAlign = if (expanded) TextAlign.Start else TextAlign.Center,
                                            overflow = TextOverflow.Ellipsis, maxLines = 1)
                                        DraftViewport(textLayout, input.selection, lines, field)
                                    }
                                }
                            })
                        if (!inlinePicker) Row(Modifier.fillMaxWidth().align(if (singleRow) Alignment.Center else Alignment.BottomCenter),
                            verticalAlignment = Alignment.CenterVertically) {
                            PlusMenu(w, voice, mic, expand)
                            if (singleRow) {
                                Box(Modifier.semantics(mergeDescendants = true) { stateDescription = c.model }) {
                                    Glyph(Icons.Rounded.Tune, "Choose model", !w.busy, click = ::browse)
                                }
                                c.attachment?.let { file ->
                                    Glyph(Icons.Rounded.AttachFile, "Attachment, ${file.name}", tint =
                                        if (file.kind == Kind.Image && info.image == false) colors.error else colors.primary) {
                                        inspectAttachment = true
                                    }
                                }
                                if (panel != null) Glyph(Icons.Rounded.ViewAgenda, "Selected, ${panel.selected}", tint = colors.primary) {
                                    inspectPanel = true
                                }
                                Spacer(Modifier.weight(1f))
                            } else if (expanded) {
                                Row(Modifier.weight(1f).clip(smallRound).clickable(enabled = !w.busy) {
                                    if (info.efforts.isEmpty() || flat) browse() else quick = !quick
                                }.heightIn(min = 48.dp).padding(horizontal = 5.dp)
                                    .semantics { contentDescription = "Choose model" }, verticalAlignment = Alignment.CenterVertically) {
                                    Text(c.model.ifBlank { "Choose model" }, Modifier.weight(1f, fill = false),
                                        style = fonts.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    if (info.efforts.isNotEmpty()) {
                                        Text(c.controls.effort.ifBlank { "Auto" }.replaceFirstChar(Char::uppercase),
                                            Modifier.padding(start = 8.dp), color = colors.onSurfaceVariant, style = fonts.bodySmall)
                                    }
                                    Icon(Icons.Rounded.ExpandMore, null, Modifier.size(18.dp), tint = colors.onSurfaceVariant)
                                }
                                if (controls != null && c.model.isEmpty()) Glyph(Icons.Rounded.Tune, "Chat controls", !w.busy, click = controls)
                            } else Spacer(Modifier.weight(1f))
                            if (content || w.sending) {
                                val enabled = w.sending || w.canSend || c.model.isBlank() && !w.busy
                                Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
                                    Box(Modifier.size(40.dp).background(if (enabled) colors.primary else colors.surfaceContainerHighest, CircleShape))
                                    Glyph(if (w.sending) Icons.Rounded.Stop else Icons.Rounded.ArrowUpward, action,
                                        enabled, tint = if (enabled) colors.onPrimary else colors.onSurfaceVariant) {
                                        when {
                                            w.sending -> w.stop()
                                            c.model.isEmpty() -> browse()
                                            else -> send()
                                        }
                                    }
                                }
                            } else Glyph(Icons.Rounded.MicNone, action, !w.busy) {
                                quick = false
                                manager.clearFocus()
                                keyboard?.hide()
                                start()
                            }
                        }
                    }
                }
                if (quick && !singleRow) {
                    QuickModel(w, ::browse, Modifier.weight(1f, fill = false),
                        done = if (inlinePicker) ({ quick = false }) else null)
                    if (!inlinePicker) TextButton({ quick = false }, Modifier.align(Alignment.CenterHorizontally)) { Text("Done") }
                }
            }
        }
    }
}
