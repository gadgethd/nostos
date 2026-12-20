package dev.nostos.ui

import android.app.role.RoleManager
import android.content.Intent
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.tween
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.input.pointer.pointerInput
import dev.nostos.tools.ShowPanel
import dev.nostos.voice.Phase
import dev.nostos.voice.VoiceUi
import dev.nostos.core.Role as Author
import dev.nostos.core.VoiceMode
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.style.*
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import dev.nostos.*
import kotlinx.coroutines.withTimeoutOrNull

@Composable
fun AssistantSetup(w: Workspace) {
    val context = LocalContext.current
    val manager = context.getSystemService(RoleManager::class.java)
    val role = RoleManager.ROLE_ASSISTANT
    fun held() = manager?.isRoleHeld(role) == true
    var chosen by remember { mutableStateOf(held()) }
    LifecycleResumeEffect(Unit) {
        chosen = held()
        onPauseOrDispose {}
    }
    fun settings() {
        try { context.startActivity(Intent(Settings.ACTION_VOICE_INPUT_SETTINGS)) }
        catch (_: Exception) {
            runCatching { context.startActivity(Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS)) }
                .onFailure { w.notify("Open Android Settings and select Digital assistant app.") }
        }
    }
    PageForm("Default assistant", w::back) {
        Column(Modifier.fillMaxWidth().padding(vertical = 14.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Mark(60.dp)
            Spacer(Modifier.height(16.dp))
            Text(if (chosen) "Nostos is your assistant" else "A shortcut to your AI", style = fonts.headlineMedium,
                textAlign = TextAlign.Center)
        }
        Text("Use your phone’s assistant gesture or button to open a compact chat over another app. Each invocation starts fresh.",
            style = fonts.bodyLarge, color = colors.onSurfaceVariant)
        Panel {
            Line(Icons.Rounded.Dns, "New conversations", w.selected?.let { "${it.model} · ${it.display(w.prefs.hideHosts)}" } ?: "Choose a model in chat first.")
            if (w.prefs.voice.mode == VoiceMode.Realtime && w.voiceReady())
                Line(Icons.Rounded.GraphicEq, "Realtime calls", voiceDestination(w))
            if (w.prefs.voice.handsFree)
                Line(Icons.Rounded.Mic, "Hands-free shortcut", "The shortcut starts a configured call while unlocked. Closing the overlay stops the mic.")
            else Line(Icons.Rounded.MicOff, "Push to talk", "Tap the orb to start a call, then hold it to speak.")
            Line(Icons.Rounded.VisibilityOff, "No screen sharing", "Nostos ignores screen content and assistant context. You can turn off Android’s screen sharing options in the picker.")
        }
        Primary(if (chosen) "Manage default assistant" else "Set as default assistant", Icons.Rounded.AutoAwesome) {
            settings()
        }
        OutlinedButton({ context.startActivity(Intent(context, AssistantActivity::class.java)) },
            modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp)) { Text("Try the overlay") }
        Text("If prompted, select Nostos under Android Settings → Apps → Default apps → Digital assistant app. Gesture availability depends on your system settings.",
            style = fonts.bodySmall, color = colors.onSurfaceVariant)
    }
}

@Composable
fun AssistantOverlay(w: Workspace, onClose: () -> Unit, expand: (Boolean) -> Unit) {
    var options by remember { mutableStateOf(false) }
    var typing by remember { mutableStateOf(false) }
    var reveal by remember { mutableStateOf(false) }
    var route by remember { mutableStateOf(false) }
    val state = if (w.inAssistant) w.voice else VoiceUi()
    val start = rememberStartCall(w)
    val interactive = w.inAssistant && (w.chat != null || w.voiceReady()) && w.startupError.isEmpty()
    val recent = if (interactive) w.messages.lastOrNull { it.role == Author.Assistant } else null
    val panel = remember(recent?.cards) { recent?.cards?.asReversed()?.firstNotNullOfOrNull { ShowPanel.from(it) } }
    val keyboard = androidx.compose.ui.platform.LocalSoftwareKeyboardController.current
    var collapsed by remember(recent?.id) { mutableStateOf(false) }
    val paneState = key(recent?.id, panel) { rememberSaveableStateHolder() }
    val details = panel != null || !recent?.text.isNullOrBlank() || recent?.note?.isNotBlank() == true
    LaunchedEffect(panel) {
        if (panel != null) {
            collapsed = false
            keyboard?.hide()
            typing = false
            options = false
            reveal = false
        }
    }
    val live = state.active
    val setup = !w.voiceReady()
    val provider = w.profile
    val v = w.prefs.voice
    val textTarget = listOfNotNull(w.chat?.model, provider?.display(w.prefs.hideHosts)).joinToString(" · ")
    val dest = when {
        !interactive -> ""
        setup || typing -> textTarget
        v.mode == VoiceMode.Realtime && (live || recent == null || w.chat?.realtime == true) -> "Realtime · " + voiceDestination(w)
        v.mode == VoiceMode.Realtime -> textTarget + "\nVoice · " + voiceDestination(w)
        else -> textTarget + voiceServices(w, provider?.id)
    }
    fun orbClick() {
        options = false
        typing = false
        when {
            !interactive || setup -> reveal = !reveal
            live && state.canInterrupt -> w.interruption()
            live && state.handsFree -> w.mute()
            live && state.phase == Phase.Capturing -> w.release()
            live -> w.push()
            !w.busy -> start()
        }
    }

    val overlayColors = darkColorScheme(
        primary = Color(0xffbde5ff), onPrimary = Night, onSurface = Color.White,
        surface = Color.Black, onSurfaceVariant = Color(0xffc6c8ce),
        surfaceContainerLowest = Color(0xff1b1c21), surfaceContainer = Color(0xff17181b),
        surfaceContainerHigh = Color(0xff232428), outlineVariant = Color(0xff37383d),
        primaryContainer = Color(0xff213c51), onPrimaryContainer = Color.White
    )
    MaterialTheme(colorScheme = overlayColors, typography = fonts) {
        CompositionLocalProvider(LocalContentColor provides Color.White, LocalDark provides true) {
            BoxWithConstraints(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
                val compact = maxHeight < 550.dp
                val maxPanel = maxHeight * if (compact) .45f else .66f
                Box(Modifier.matchParentSize().clickable(interactionSource = remember { MutableInteractionSource() },
                    indication = null, onClickLabel = "Dismiss assistant", onClick = onClose))
                Box(Modifier.fillMaxSize().imePadding(), contentAlignment = Alignment.BottomCenter) {
                    Column(Modifier.fillMaxWidth().drawBehind {
                        val top = -148.dp.toPx()
                        drawRect(Brush.verticalGradient(0f to Color.Transparent, .46f to Color.Black.copy(.26f),
                            .79f to Color.Black.copy(.88f), 1f to Color.Black, startY = top, endY = 6.dp.toPx()),
                            topLeft = androidx.compose.ui.geometry.Offset(0f, top),
                            size = androidx.compose.ui.geometry.Size(size.width, size.height - top))
                    }.animateContentSize(tween(235), alignment = Alignment.BottomCenter)
                        .navigationBarsPadding(), horizontalAlignment = Alignment.CenterHorizontally) {
                        val contentSize = Modifier.widthIn(max = 680.dp).fillMaxWidth().padding(horizontal = 18.dp)
                        val menu = options || reveal
                        if (menu) {
                            Column(contentSize.weight(1f, fill = false).heightIn(max = maxPanel).verticalScroll(rememberScrollState()).padding(bottom = 10.dp)) {
                                if (!interactive) {
                                    Text(if (w.busy) "A conversation is in progress" else "Set up your assistant", style = fonts.titleLarge)
                                    Spacer(Modifier.height(8.dp))
                                    Text(if (w.busy) "Open Nostos to continue." else "Choose a text endpoint in Nostos to begin.", color = colors.onSurfaceVariant)
                                } else if (reveal && setup) {
                                    Text("Choose voice services", style = fonts.titleLarge)
                                    Text("Configure voice before starting a call.", color = colors.onSurfaceVariant)
                                }
                                if (interactive && details) Line(
                                    if (collapsed) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                                    if (collapsed) "Show details" else "Collapse details"
                                ) {
                                    collapsed = !collapsed
                                    typing = false
                                    reveal = false
                                    options = false
                                }
                                if (interactive && !w.sending && w.chat?.realtime == false) {
                                    Line(Icons.Rounded.Keyboard, "Type a message") {
                                        if (live) w.endVoice()
                                        typing = true; options = false; reveal = false
                                    }
                                    if (!w.busy) Line(Icons.Rounded.AttachFile, "Attach a file") {
                                        w.assistantFileRequest = true
                                        typing = true; options = false; reveal = false
                                    }
                                }
                                if (interactive && live) {
                                    Line(if (state.muted) Icons.Rounded.Mic else Icons.Rounded.MicOff,
                                        if (state.muted) "Unmute" else "Mute") { w.mute(); options = false }
                                    Line(Icons.Rounded.Speaker, "Audio route") { route = true; options = false }
                                    Line(Icons.Rounded.CallEnd, "End call") { w.endVoice(); options = false }
                                } else if (interactive) Line(Icons.Rounded.Tune, "Voice settings") { expand(true) }
                                Line(Icons.Rounded.OpenInFull, "Open Nostos") { expand(false) }
                            }
                        } else if (typing) {
                            if (w.messages.isNotEmpty()) Box(contentSize.weight(1f, fill = false).heightIn(max = maxPanel)) { Thread(w, compact = true) }
                            if (w.chat?.realtime == false) Box(contentSize) {
                                Composer(w, compact = true) { typing = false }
                            }
                        } else if (details && !collapsed) {
                            paneState.SaveableStateProvider("details") {
                                val scroll = rememberScrollState()
                                Column(contentSize.weight(1f, fill = false).heightIn(max = maxPanel).drawWithContent {
                                    drawContent()
                                    if (scroll.canScrollBackward) drawRect(Brush.verticalGradient(
                                        listOf(Color.Black, Color.Transparent), endY = 22.dp.toPx()))
                                    if (scroll.canScrollForward) drawRect(Brush.verticalGradient(
                                        listOf(Color.Transparent, Color.Black), startY = size.height - 40.dp.toPx(), endY = size.height))
                                }.verticalScroll(scroll).padding(vertical = 16.dp),
                                    verticalArrangement = Arrangement.spacedBy(15.dp)) {
                                    if (!recent?.text.isNullOrBlank()) Markdown(requireNotNull(recent).text)
                                    if (panel != null) PanelView(panel, overlay = true)
                                    if (!recent?.note.isNullOrBlank()) Text(requireNotNull(recent).note, color = colors.onSurfaceVariant)
                                }
                            }
                        }
                        if (!menu && !typing && collapsed && details) {
                            TextButton({ collapsed = false }) {
                                Icon(Icons.Rounded.ExpandLess, null)
                                Text("Show details")
                            }
                        }
                        if (!menu && state.note.isNotEmpty() && !(details && !collapsed && state.note == "Interrupted." &&
                                recent?.status == dev.nostos.core.Status.Interrupted)) {
                            Text(state.note, style = fonts.bodyMedium, textAlign = TextAlign.Center, modifier = contentSize.padding(vertical = 6.dp))
                        }
                        if (live) {
                            Text(when {
                                state.muted -> "Muted"
                                state.phase == Phase.Capturing && !state.handsFree -> "Release to send"
                                state.canInterrupt -> "${state.phase.label} · Tap to interrupt"
                                else -> state.phase.label
                            }, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }.padding(top = 4.dp),
                                style = fonts.titleSmall, color = Color.White)
                        }
                        if (live && state.prewarm.isNotEmpty()) {
                            Text(state.prewarm, style = fonts.bodySmall, color = colors.onSurfaceVariant,
                                textAlign = TextAlign.Center, modifier = contentSize.padding(top = 4.dp))
                        }
                        if (interactive && dest.isNotBlank()) {
                            Text(dest, style = fonts.bodySmall, color = Color(0xffc8cdd4), textAlign = TextAlign.Center,
                                maxLines = 3, overflow = TextOverflow.Ellipsis, modifier = contentSize.padding(top = 4.dp, bottom = 8.dp))
                        }
                        Row(Modifier.widthIn(max = 680.dp).fillMaxWidth().padding(start = 16.dp, end = 16.dp,
                            bottom = if (compact || typing) 5.dp else 16.dp, top = if (compact || typing) 0.dp else 6.dp),
                            horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                            OverlayAction(false, if (menu) "Hide options" else "Assistant options") {
                                if (menu) { options = false; reveal = false } else options = true
                            }
                            val hold = live && !state.handsFree && !state.muted && state.phase != Phase.Connecting &&
                                state.phase != Phase.Reviewing
                            val label = when {
                                !interactive || setup -> "Set up voice"
                                !live -> "Start voice call"
                                state.muted -> "Unmute"
                                state.canInterrupt -> "Interrupt response"
                                state.handsFree -> "Mute"
                                state.phase == Phase.Capturing -> "Finish speaking"
                                else -> "Hold to talk"
                            }
                            val gesture = if (hold) Modifier.pointerInput(w) {
                                detectTapGestures(onPress = {
                                    if (w.voice.canInterrupt) {
                                        w.interruption()
                                        // A tap only stops playback. Require a deliberate hold before opening the mic.
                                        if (withTimeoutOrNull(220) { tryAwaitRelease() } != null) return@detectTapGestures
                                    }
                                    w.push()
                                    var released = false
                                    try { released = tryAwaitRelease() }
                                    finally { if (released) w.release() else w.cancelPush() }
                                })
                            }.semantics { onClick(label) { orbClick(); true } }
                            else Modifier.clickable(interactionSource = remember { MutableInteractionSource() },
                                indication = null) { if (live && state.muted) w.mute() else orbClick() }
                            Box(Modifier.size(if (typing || compact) 54.dp else 76.dp).then(gesture).semantics {
                                contentDescription = label
                                role = androidx.compose.ui.semantics.Role.Button
                            }, contentAlignment = Alignment.Center) {
                                AssistantOrb(state, Modifier.fillMaxSize())
                                if (state.muted) Icon(Icons.Rounded.MicOff, null, tint = Color.White)
                            }
                            OverlayAction(true, if (live) "End call and dismiss" else "Close assistant", onClose)
                        }
                    }
                }
                if (route) Sheet("Audio route", { route = false }) {
                    if (state.routes.isEmpty()) Text("Android is routing this call. No additional devices are available.")
                    state.routes.forEach { r ->
                        Line(title = r.label, icon = if (state.selectedRoute == r.id) Icons.Rounded.CheckCircle else null) {
                            w.route(r.id); route = false
                        }
                    }
                }
                if (w.inAssistant) ApprovalDialog(w)
                NoticeHost(w, Modifier.align(Alignment.TopCenter).statusBarsPadding())
            }
        }
    }
}

@Composable
private fun OverlayAction(close: Boolean, label: String, invoke: () -> Unit) {
    IconButton(invoke, modifier = Modifier.size(54.dp).semantics { contentDescription = label }) {
        Canvas(Modifier.size(24.dp)) {
            val d = size.minDimension * if (close) .28f else .36f
            fun stroke(dx: Float, dy: Float) {
                val v = androidx.compose.ui.geometry.Offset(dx, dy)
                drawLine(Color.White, center - v, center + v, widthToPx(), cap = StrokeCap.Round)
            }
            if (close) { stroke(d, d); stroke(d, -d) } else { stroke(0f, d); stroke(d, 0f) }
        }
    }
}
private fun androidx.compose.ui.graphics.drawscope.DrawScope.widthToPx() = 2.1.dp.toPx()
