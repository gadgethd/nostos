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
import androidx.compose.ui.text.input.*
import androidx.compose.ui.text.style.*
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.*
import dev.nostos.*
import dev.nostos.core.*

/** Grant results are consumed once and only from the resumed activity which requested capture. */
@Composable
fun microphoneAction(denied: () -> Unit, action: () -> Unit): () -> Unit {
    val context = LocalContext.current
    val lifecycle by androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    var requested by remember { mutableStateOf(false) }
    val invoke by rememberUpdatedState(action)
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        if (it) requested = true else denied()
    }
    LaunchedEffect(requested, lifecycle) {
        if (requested && lifecycle == Lifecycle.State.RESUMED) {
            requested = false
            invoke()
        }
    }
    return {
        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            permission.launch(Manifest.permission.RECORD_AUDIO)
        } else if (lifecycle == Lifecycle.State.RESUMED) invoke()
    }
}

@Composable
fun PermissionLink(w: Workspace) {
    val context = LocalContext.current
    TextButton({
        runCatching {
            context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, "package:${context.packageName}".toUri()))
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
    var returnFocus by remember { mutableStateOf(false) }
    var denied by remember { mutableStateOf(false) }
    val dictation = w.dictation
    val start = microphoneAction({ denied = true }) { w.startDictation() }
    val ime = WindowInsets.isImeVisible
    var hadIme by remember { mutableStateOf(false) }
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
        if (w.wantKeyboard && !picker && !dictation.active) {
            withFrameNanos {}
            focus.requestFocus()
            keyboard?.show()
            w.wantKeyboard = false
        }
    }
    LaunchedEffect(ime) {
        if (!ime && hadIme && !picker && !quick && focused) manager.clearFocus()
        hadIme = ime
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
        Column(Modifier.fillMaxWidth().padding(horizontal = if (compact) 0.dp else 16.dp, vertical = if (small) 4.dp else 10.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)) {
            if (w.attachmentLoading) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (!quick && !dictation.active) c.attachment?.let { file ->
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
                Surface(Modifier.fillMaxWidth().then(gesture), shape = RoundedCornerShape(29.dp), color = colors.surfaceContainerHigh,
                    shadowElevation = if (LocalDark.current) 0.dp else 1.dp) {
                    Box(Modifier.fillMaxWidth().animateContentSize().padding(5.dp)) {
                        BasicTextField(c.draft, w::draft,
                            modifier = Modifier.fillMaxWidth().padding(horizontal = if (expanded) 14.dp else 49.dp)
                                .padding(bottom = if (expanded) 48.dp else 0.dp)
                                .heightIn(min = 48.dp).focusRequester(focus).onFocusChanged { focused = it.isFocused }
                                .onPreviewKeyEvent {
                                    if (w.prefs.enterToSend && it.key == Key.Enter && !it.isShiftPressed && it.type == KeyEventType.KeyDown) {
                                        send()
                                        true
                                    } else false
                                }.semantics {
                                    contentDescription = "Message"
                                    if (idle) customActions = listOf(CustomAccessibilityAction("New chat") { w.newChat(); true })
                                }.testTag("draft"),
                            textStyle = fonts.bodyLarge.copy(color = colors.onSurface), cursorBrush = SolidColor(colors.primary),
                            keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences,
                                imeAction = if (w.prefs.enterToSend) ImeAction.Send else ImeAction.Default),
                            keyboardActions = KeyboardActions(onSend = { send() }),
                            maxLines = when { small -> 2; compact -> 3; else -> 5 },
                            decorationBox = { field ->
                                Box(Modifier.padding(vertical = 11.dp), contentAlignment = Alignment.CenterStart) {
                                    if (c.draft.isEmpty()) Text("Ask Nostos", Modifier.fillMaxWidth(), color = colors.onSurfaceVariant,
                                        style = fonts.bodyLarge, textAlign = if (expanded) TextAlign.Start else TextAlign.Center)
                                    field()
                                }
                            })
                        Row(Modifier.fillMaxWidth().align(Alignment.BottomCenter), verticalAlignment = Alignment.CenterVertically) {
                            PlusMenu(w, voice, mic, expand)
                            if (expanded) {
                                Row(Modifier.weight(1f).clip(smallRound).clickable(enabled = !w.busy) {
                                    if (info.efforts.isEmpty() || small) browse() else quick = !quick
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
                if (quick) {
                    QuickModel(w, ::browse)
                    TextButton({ quick = false }, Modifier.align(Alignment.CenterHorizontally)) { Text("Done") }
                }
            }
        }
    }
}
