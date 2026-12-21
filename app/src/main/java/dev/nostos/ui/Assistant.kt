package dev.nostos.ui

import android.Manifest
import android.app.role.RoleManager
import android.content.Intent
import android.content.pm.PackageManager
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import dev.nostos.*
import kotlinx.coroutines.flow.first

@Composable
fun AssistantSetup(w: Workspace) {
    val context = LocalContext.current
    val manager = context.getSystemService(RoleManager::class.java)
    val role = RoleManager.ROLE_ASSISTANT
    fun held() = manager?.isRoleHeld(role) == true
    var chosen by remember { mutableStateOf(held()) }
    var selecting by rememberSaveable { mutableStateOf(false) }
    val offer = w.setupOffer
    val permissions = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        if (!it) w.notify("Microphone off. Text chat is ready.")
        if (offer) w.back()
    }
    fun afterSelection(askForMic: Boolean) {
        chosen = held()
        if (chosen && askForMic && context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            permissions.launch(Manifest.permission.RECORD_AUDIO)
        } else if (offer) w.back()
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        afterSelection(selecting)
        selecting = false
    }
    LifecycleResumeEffect(Unit) {
        chosen = held()
        onPauseOrDispose {}
    }
    fun settings(defaultApps: Boolean = false) {
        // Android can advertise the assistant role but reject a role-request
        // intent without displaying a picker. Open the system chooser directly.
        selecting = !held()
        val options = buildList {
            if (!defaultApps) add(Intent(Settings.ACTION_VOICE_INPUT_SETTINGS))
            add(Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS))
        }
        for (intent in options) {
            try { picker.launch(intent); return } catch (_: Exception) { /* Try the next Android picker. */ }
        }
        selecting = false
        w.notify("Choose Digital assistant app in Android’s default app settings.")
    }

    PageForm("Default assistant", w::back, extra = {
        if (offer) TextButton(w::back) { Text("Skip") }
    }) {
        Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
            if (!shortWindow()) Beacon(Modifier.size(154.dp), arrive = true)
            Text(if (chosen) "Nostos is your assistant" else "One gesture away", style = fonts.headlineMedium,
                textAlign = TextAlign.Center)
            Spacer(Modifier.height(10.dp))
            Text("Use your phone’s assistant gesture or button to start a fresh conversation over another app.",
                textAlign = TextAlign.Center, color = colors.onSurfaceVariant)
        }
        if (!chosen) Caption("In Android settings, open Default digital assistant app, select Nostos and return here.")
        if (offer && chosen) Primary("Continue") { afterSelection(true) }
        else Primary(if (chosen) "Manage default assistant" else "Set as default assistant") { settings() }
        Panel {
            val p = w.selected
            Line(Icons.Rounded.Dns, "New conversations", p?.display(w.prefs.hideHosts) ?: "Add a server in Nostos to get started.")
            Rule()
            if (p?.settings?.voice?.handsFree == true)
                Line(Icons.Rounded.Mic, "Hands-free", "The shortcut starts a configured call while unlocked. Dismissing it stops the microphone.")
            else Line(Icons.Rounded.MicOff, "Push to talk", "Tap Beacon to start a call, then hold it to speak.")
            Rule()
            Line(Icons.Rounded.VisibilityOff, "No screen sharing", "Nostos ignores the app behind it and anything Android shares about that screen.")
        }
        Caption("Android may ask for microphone access after you choose Nostos. Granting access alone never starts a recording.")
        if (!offer) {
            Secondary("Try the overlay") { context.startActivity(Intent(context, AssistantActivity::class.java)) }
        }
        TextButton({ settings(defaultApps = true) }) { Text("Open Android default apps") }
        Caption("Choose Digital assistant app in Android’s default apps. Shortcuts vary by device.")
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun AssistantOverlay(
    w: Workspace, onClose: () -> Unit, expand: (Boolean) -> Unit, opening: Boolean = false, closing: Boolean = false
) {
    var controls by remember { mutableStateOf(false) }
    val start = rememberStartCall(w)
    val interactive = !opening && w.inAssistant && w.chat != null && w.startupError.isEmpty()
    val s = w.voice
    // Two independent clocks: the dock arrives once, then the copper centre opens when
    // the shortcut is ready. The microphone and network never wait on the animation.
    val moving = motionAllowed()
    val entrance = remember { Animatable(if (moving) 0f else 1f) }
    val bloom = remember { Animatable(if (moving) 0f else 1f) }
    val waiting = opening || interactive && (w.voiceEntryPending ||
        s.phase == dev.nostos.voice.Phase.Connecting ||
        s.phase == dev.nostos.voice.Phase.Listening && !s.hasMic)
    var revealed by remember { mutableStateOf(false) }
    LaunchedEffect(moving) {
        if (moving) entrance.animateTo(1f, tween(205, easing = LinearOutSlowInEasing))
        else entrance.snapTo(1f)
    }
    LaunchedEffect(waiting) { if (!waiting) revealed = true }
    LaunchedEffect(revealed, moving) {
        if (!moving) bloom.snapTo(1f)
        else if (revealed) {
            snapshotFlow { entrance.value }.first { it >= .8f }
            bloom.animateTo(1f, tween(285, easing = FastOutSlowInEasing))
        }
    }
    val typing = interactive && w.assistantTyping
    val content = remember(w.messages, s.turnId) { w.exchange() }
    val captions = w.voiceSettings.showTranscript
    val card = w.chat?.panel
    val details = card != null || content.long || content.hasNotes ||
        captions && (content.question != null || content.answer != null)
    val surface = colors.surface
    val open = { expand(false) }
    val setup = { expand(true) }
    fun showVoice() {
        if (w.voiceReady()) start() else setup()
    }

    val status = WindowInsets.statusBars
    Box(Modifier.fillMaxSize().drawWithContent {
        drawContent()
        // The shortcut can sit over a white page or a dark photo. Keep white
        // status icons legible without reading the app behind the overlay.
        val inset = status.getTop(this).toFloat()
        if (inset > 0f) {
            val shade = Color.Black.copy(alpha = .54f * entrance.value)
            val edge = inset + 28.dp.toPx()
            drawRect(Brush.verticalGradient(0f to shade, inset * .68f / edge to shade, 1f to Color.Transparent,
                endY = edge), size = Size(size.width, edge))
        }
    }, contentAlignment = Alignment.BottomCenter) {
        // A full-screen clickable took initial TalkBack focus with an unnamed
        // dismiss action. Touches outside still dismiss. Keyboard and TalkBack
        // users have the labelled close button and Android Back.
        val dismiss by rememberUpdatedState(onClose)
        Box(Modifier.matchParentSize().pointerInput(Unit) { detectTapGestures { dismiss() } })
        BoxWithConstraints(Modifier.fillMaxSize().windowInsetsPadding(
            WindowInsets.safeDrawing.union(WindowInsets.navigationBarsIgnoringVisibility)
        ).imePadding(), contentAlignment = Alignment.BottomCenter) {
            val shortcutSize = (maxWidth * .23f).coerceIn(84.dp, 100.dp)
            val short = maxHeight < 450.dp
            val oneRow = typing && maxHeight < 180.dp
            val showShortcut = maxHeight > 280.dp
            val maxPanel = maxHeight * if (short) .54f else .64f
            val expandedPanel = maxHeight * .79f
            val body = Modifier.widthIn(max = 680.dp).fillMaxWidth().padding(horizontal = 16.dp)
            Column(Modifier.fillMaxWidth().drawBehind {
                // Paint over a busy host without sampling or retaining any of its content.
                val progress = entrance.value
                val drop = (1f - progress) * 52.dp.toPx()
                val top = drop - minOf(132.dp.toPx(), size.width * .33f)
                val extra = 120.dp.toPx()
                drawRect(Brush.verticalGradient(0f to surface.copy(alpha = 0f),
                    .22f to surface.copy(alpha = .07f), .52f to surface.copy(alpha = .43f),
                    .81f to surface.copy(alpha = .9f), 1f to surface, startY = top, endY = drop),
                    topLeft = Offset(-extra, top), size = Size(size.width + 2 * extra, size.height - top + extra),
                    alpha = progress)
            }.graphicsLayer {
                alpha = entrance.value
                translationY = (1f - entrance.value) * 18.dp.toPx()
            }.animateContentSize(tween(if (moving) 280 else 0), alignment = Alignment.BottomCenter)
                .padding(bottom = if (oneRow) 0.dp else if (short || typing) 4.dp else 9.dp, top = if (oneRow) 0.dp else 8.dp),
                horizontalAlignment = Alignment.CenterHorizontally) {
                if (opening) {
                    // No setup CTA, previous conversation, or temporary full-height panel
                    // while the database is recovering. Keep the dock at its final position.
                } else if (!interactive) {
                    val loading = !w.ready || w.switching
                    val configured = w.selected != null || w.profiles.isNotEmpty()
                    Column(body.weight(1f, fill = false).verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text(when {
                            loading -> "Opening Nostos"
                            w.startupError.isNotBlank() -> "History unavailable"
                            w.busy -> "A conversation is in progress"
                            configured -> "Continue in Nostos"
                            else -> "Set up Nostos"
                        }, style = fonts.titleLarge)
                        if (!loading) {
                            Caption(w.startupError.ifBlank {
                                when {
                                    w.busy -> "Open Nostos to continue."
                                    w.selected != null -> "Open the app to continue your conversation or start a new one."
                                    else -> "Choose a server before starting a conversation."
                                }
                            })
                            Primary("Open Nostos", click = open)
                        }
                    }
                } else if (typing) {
                    if (w.messages.isNotEmpty() || card != null) {
                        Box(body.weight(1f, fill = false).heightIn(max = maxPanel)) { Thread(w, compact = true) }
                    }
                } else if (details || !w.voiceReady() || s.needsMicrophonePermission) {
                    val scroll = rememberScrollState()
                    LaunchedEffect(card?.card?.id, card?.expanded, if (card == null) s.turnId else null) { scroll.scrollTo(0) }
                    Column(body.weight(1f, fill = false)
                        .heightIn(max = if (card?.expanded == true) expandedPanel else maxPanel)
                        .verticalScroll(scroll).padding(vertical = 10.dp),
                        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        if (!w.voiceReady()) {
                            Text(callHint(w), textAlign = TextAlign.Center)
                            Primary("Voice settings", click = setup)
                            Secondary("Use keyboard") { w.type() }
                        } else if (s.needsMicrophonePermission) {
                            Caption(s.note)
                            PermissionLink(w)
                        }
                        if (card != null) ActivePanel(w)
                        Captions(content, captions, compact = true)
                    }
                }
                if (!oneRow && interactive && w.chat?.temporary == true) Caption("Temporary")
                if (typing) {
                    if (showShortcut) PanelShortcut(w, body)
                    Row(body, verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.weight(1f)) {
                            Composer(w, compact = true, mic = { controls = true }, expand = open, voice = ::showVoice)
                        }
                        if (oneRow) Glyph(Icons.Rounded.Close, "Close assistant", click = onClose)
                    }
                } else if (opening || interactive && w.voiceReady()) {
                    Text(when {
                        opening -> "Opening Nostos"
                        w.voiceEntryPending -> "Connecting"
                        else -> callStatus(w)
                    }, Modifier.semantics { liveRegion = LiveRegionMode.Polite }.graphicsLayer {
                        alpha = if (closing) 0f else ((entrance.value - .65f) / .35f).coerceIn(0f, 1f)
                    }, color = colors.primary, style = fonts.labelMedium, textAlign = TextAlign.Center)
                    if (!opening && s.note.isNotBlank() && (s.active || s.phase == dev.nostos.voice.Phase.Ended)) Caption(s.note)
                }
                if (!oneRow) Row(body.testTag("assistant-dock"), horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically) {
                    if (interactive && !typing) PlusMenu(w, ::showVoice, { controls = true }, open)
                    else if (opening) Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
                        Icon(Icons.Rounded.Add, null, Modifier.size(23.dp), tint = colors.onSurface)
                    }
                    else if (typing) Glyph(Icons.Rounded.OpenInFull, "Open Nostos", click = open)
                    else Spacer(Modifier.size(48.dp))
                    val size = when {
                        typing || short -> 56.dp
                        interactive && card?.expanded == true -> 72.dp
                        else -> shortcutSize
                    }
                    if (typing) Glyph(Icons.Rounded.GraphicEq, "Voice mode", !w.busy, click = ::showVoice)
                    else Box(Modifier.size(size).testTag("assistant-beacon"), contentAlignment = Alignment.Center) {
                        // Scale only the artwork, never a touch target or the dock itself.
                        val symbol = Modifier.fillMaxSize().graphicsLayer {
                            val progress = bloom.value
                            alpha = (progress * 3f).coerceIn(0f, 1f)
                            scaleX = .16f + .84f * progress
                            scaleY = scaleX
                        }
                        if (interactive) CallBeacon(w, Modifier.fillMaxSize(), start, setup, arrive = false, artwork = symbol)
                        else Beacon(symbol, live = false)
                        Canvas(Modifier.fillMaxSize()) {
                            val progress = bloom.value
                            if (progress < .48f) drawCircle(Color(0xFFFFA257),
                                radius = this.size.minDimension * (.063f + progress * .09f),
                                alpha = (1f - progress / .48f).coerceIn(0f, 1f))
                        }
                    }
                    Glyph(Icons.Rounded.Close, if (interactive && s.active) "End call and dismiss" else "Close assistant", click = onClose)
                }
            }
        }
        if (!opening && w.inAssistant) {
            AttachmentLauncher(w)
            if (controls) CallControls(w, { controls = false }, setup)
            CallFailureSheet(w, start, setup)
            ApprovalDialog(w)
        }
        NoticeHost(w, Modifier.align(Alignment.TopCenter).statusBarsPadding())
    }
}
