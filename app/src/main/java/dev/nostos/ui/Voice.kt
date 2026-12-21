package dev.nostos.ui

import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ShortText
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role as SemanticRole
import androidx.compose.ui.text.style.*
import androidx.compose.ui.unit.*
import dev.nostos.*
import dev.nostos.core.Message
import dev.nostos.core.Role

internal data class Exchange(val question: Message?, val answer: Message?) {
    val long get() = answer?.text?.let { it.length > 64 || '\n' in it || "```" in it } == true
    val hasNotes get() = !question?.note.isNullOrBlank() || !answer?.note.isNullOrBlank()
}

internal fun Workspace.exchange(): Exchange {
    val id = voice.turnId.ifBlank { messages.lastOrNull { it.voice }?.turnId.orEmpty() }
    fun message(role: Role) = messages.lastOrNull { it.voice && it.turnId == id && it.role == role }
    return Exchange(message(Role.User), message(Role.Assistant))
}

@Composable
internal fun Captions(latest: Exchange, captions: Boolean, compact: Boolean = false) {
    val text = latest.answer?.text.orEmpty()
    val question = latest.question?.text.orEmpty()
    if (captions && question.isNotBlank()) Text("You · $question", style = fonts.bodyMedium,
        color = colors.onSurfaceVariant, textAlign = TextAlign.Center)
    latest.question?.note?.takeIf(String::isNotBlank)?.let { Caption(it) }
    if (text.isNotBlank() && (latest.long || captions)) {
        if (text.length <= 200 && '\n' !in text && '*' !in text && '`' !in text) {
            Text(text, Modifier.fillMaxWidth(), style = if (compact) fonts.bodyLarge else fonts.titleMedium,
                textAlign = TextAlign.Center)
        } else Markdown(text, Modifier.fillMaxWidth())
    }
    latest.answer?.note?.takeIf(String::isNotBlank)?.let { Caption(it) }
}

// Read the animated values during layout. Moving Beacon between the centre
// and the header should not recompose the whole conversation on every frame.
private fun Modifier.beaconSize(diameter: () -> Dp) = layout { child, bounds ->
    val edge = diameter().roundToPx()
    val content = child.measure(bounds.constrain(Constraints.fixed(edge, edge)))
    layout(content.width, content.height) { content.place(0, 0) }
}

private fun Modifier.belowBeacon(inset: () -> Dp) = layout { child, bounds ->
    val top = inset().roundToPx().coerceIn(0, bounds.maxHeight)
    val content = child.measure(bounds.offset(vertical = -top))
    layout(content.width, top + content.height) { content.place(0, top) }
}

@Composable
fun VoiceScreen(w: Workspace) {
    val s = w.voice
    val start = rememberStartCall(w)
    val setup = { w.navigate(Page.VoiceSetup, w.profile) }
    var controls by remember { mutableStateOf(false) }
    val latest = remember(w.messages, s.turnId) { w.exchange() }
    val captions = w.voiceSettings.showTranscript
    val panel = w.chat?.panel
    val data = remember(panel?.card) { panel?.data }
    val complex = data != null && panel?.collapsed != true &&
        (data.markdown.length > 200 || data.bars.size > 2 || data.choices.size > 3)
    val missing = !w.voiceReady()
    val visibleText = captions && (latest.answer != null || latest.question != null) ||
        latest.long || latest.hasNotes || missing || s.needsMicrophonePermission
    val hint = callHint(w)
    BoxWithConstraints(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
        // On short, wide screens the status and one short hint fit between
        // the header buttons. Muting must not push the panel below the fold.
        val fontScale = LocalDensity.current.fontScale
        val statusWidth = 180.dp * fontScale
        val beside = maxHeight < 465.dp && maxWidth >= 292.dp + statusWidth && (panel != null || visibleText)
        val headerHint = if (beside && !missing && s.note.isBlank()) hint else ""
        val info = listOfNotNull("Temporary".takeIf { w.chat?.temporary == true },
            hint.takeIf { !missing && it.isNotEmpty() && headerHint.isEmpty() })
        Column(Modifier.readingWidth().fillMaxHeight(), horizontalAlignment = Alignment.CenterHorizontally) {
            BoxWithConstraints(Modifier.fillMaxWidth().weight(1f)) {
                val tight = maxHeight < 410.dp || maxHeight / fontScale < 305.dp
                // A large font makes reading space precious only while there's something to read.
                val header = beside || maxHeight < 245.dp || tight && (panel != null || visibleText) ||
                    panel?.expanded == true || complex
                val hero = minOf(maxWidth * .84f, maxHeight * .6f, (maxHeight - 146.dp).coerceAtLeast(64.dp), 376.dp)
                val diameter by animateDpAsState(when {
                    header -> 58.dp
                    panel != null -> minOf(maxWidth * .52f, maxHeight * .29f, 202.dp)
                    visibleText -> minOf(maxWidth * .65f, maxHeight * .4f, 255.dp)
                    else -> hero
                }, tween(320), label = "Beacon size")
                val top by animateDpAsState(when {
                    header -> 4.dp
                    panel != null -> 66.dp
                    visibleText -> maxOf(68.dp, maxHeight * .12f)
                    else -> maxOf(68.dp, (maxHeight - hero) / 2)
                }, tween(320), label = "Beacon position")
                Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp).height(66.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                    BubbleAction(Icons.AutoMirrored.Rounded.ShortText, "History") { w.navigate(Page.History) }
                    Row(Modifier.background(colors.surfaceContainer, CircleShape)) {
                        Glyph(Icons.Rounded.Tune, "Microphone controls") { controls = true }
                        Glyph(if (captions) Icons.Rounded.ClosedCaption else Icons.Rounded.ClosedCaptionOff,
                            if (captions) "Hide captions" else "Show captions", tint = if (captions) colors.primary else colors.onSurface) {
                            w.toggleCaptions()
                        }
                    }
                }
                Row(Modifier.align(Alignment.TopCenter).offset { IntOffset(0, top.roundToPx()) },
                    verticalAlignment = Alignment.CenterVertically) {
                    // Keep the press target in the same composition when the layout changes.
                    CallBeacon(w, Modifier.beaconSize { diameter }, start, setup)
                    if (beside) Column(Modifier.width(statusWidth).padding(start = 6.dp)) {
                        CallStatus(w, small = true)
                        if (headerHint.isNotEmpty()) Text(headerHint, style = fonts.bodySmall, color = colors.onSurfaceVariant)
                    }
                }
                val scroll = rememberScrollState()
                LaunchedEffect(panel?.card?.id, panel?.expanded, if (panel == null) s.turnId else null) { scroll.scrollTo(0) }
                val statusHeight = with(LocalDensity.current) {
                    fonts.titleSmall.lineHeight.toDp() + if (headerHint.isEmpty()) 0.dp else fonts.bodySmall.lineHeight.toDp()
                }
                Column(Modifier.belowBeacon {
                    val gap = if (beside) maxOf(diameter, statusHeight) + 4.dp else diameter
                    top + gap
                }.padding(horizontal = 16.dp).fillMaxWidth().verticalScroll(scroll).padding(bottom = 22.dp),
                    horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    if (!beside) CallStatus(w, small = header)
                    if (missing) {
                        Text(hint, textAlign = TextAlign.Center, color = colors.onSurfaceVariant)
                        Primary("Voice settings", Icons.Rounded.Tune, click = setup)
                    } else if (s.needsMicrophonePermission) {
                        Text(s.note, textAlign = TextAlign.Center, color = colors.onSurfaceVariant, style = fonts.bodyMedium)
                        PermissionLink(w)
                    }
                    // Keep the card reachable during long spoken follow-ups.
                    if (panel != null && (latest.long || panel.expanded)) ActivePanel(w)
                    Captions(latest, captions)
                    if (panel != null && !latest.long && !panel.expanded) ActivePanel(w)
                    if (!s.active && !missing && !s.needsMicrophonePermission) {
                        Caption(if (w.voiceSettings.handsFree) "Hands-free · Microphone off" else "Push to talk · Microphone off")
                    }
                }
            }
            VoiceFooter(w, info, start, setup) { controls = true }
        }
    }
    if (controls) CallControls(w, { controls = false }, setup)
    CallFailureSheet(w, start, w::checkFailure)
}

@Composable
private fun VoiceFooter(
    w: Workspace, info: List<String>, start: () -> Unit, setup: () -> Unit, controls: () -> Unit
) {
    val s = w.voice
    val missing = !w.voiceReady()
    Column(Modifier.fillMaxWidth().padding(horizontal = 15.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
        horizontalAlignment = Alignment.CenterHorizontally) {
        if (info.isNotEmpty()) Text(info.joinToString(" · "), style = fonts.bodySmall, color = colors.onSurfaceVariant,
            maxLines = 2, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center)
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(Modifier.weight(1f).background(colors.surfaceContainer, CircleShape),
                verticalAlignment = Alignment.CenterVertically) {
                PlusMenu(w, start, mic = controls)
                BoxWithConstraints(Modifier.weight(1f).clickable(role = SemanticRole.Button) { w.type() }
                    .heightIn(min = 52.dp).padding(start = 4.dp, end = 10.dp, top = 10.dp, bottom = 10.dp),
                    contentAlignment = Alignment.CenterStart) {
                    if (maxWidth / LocalDensity.current.fontScale < 93.dp) {
                        Icon(Icons.Rounded.Keyboard, "Type a message", Modifier.align(Alignment.Center),
                            tint = colors.onSurfaceVariant)
                    } else Text("Type a message", color = colors.onSurfaceVariant)
                }
            }
            if (s.active) BubbleAction(if (s.muted) Icons.Rounded.MicOff else Icons.Rounded.Mic,
                if (s.muted) "Unmute" else "Mute", selected = s.muted, action = w::mute)
            else BubbleAction(Icons.Rounded.Call, if (missing) "Configure voice" else "Start call",
                enabled = !w.busy, action = if (missing) setup else start)
            Box(Modifier.background(colors.onSurface, CircleShape)) {
                Glyph(Icons.Rounded.Close, if (s.active) "End call" else "Back to chat", tint = colors.surface) { w.type(false) }
            }
        }
    }
}
