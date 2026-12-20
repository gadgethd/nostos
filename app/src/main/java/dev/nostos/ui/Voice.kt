package dev.nostos.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import androidx.core.net.toUri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.*
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import kotlinx.coroutines.*
import androidx.lifecycle.compose.LifecycleResumeEffect
import dev.nostos.net.failure
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.*
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.nostos.*
import androidx.lifecycle.compose.currentStateAsState
import dev.nostos.core.*
import dev.nostos.voice.*
import dev.nostos.voice.speakable
import kotlin.math.*

@Composable
private fun ServicePicker(label: String, providers: List<Profile>, selected: String, hideHost: Boolean, change: (String) -> Unit) {
    var open by remember { mutableStateOf(false) }
    val chosen = providers.find { it.id == selected }
    Panel {
        Line(Icons.Rounded.Dns, label, chosen?.let { if (hideHost) it.name else "${it.name} · ${it.base}" } ?: "Choose an endpoint") { open = true }
    }
    if (open) Sheet(label, { open = false }) {
        Panel {
            providers.forEach { p ->
                Line(if (p.id == selected) Icons.Rounded.RadioButtonChecked else Icons.Rounded.RadioButtonUnchecked,
                    p.name, if (hideHost) "" else p.base, end = {}) { change(p.id); open = false }
            }
        }
    }
}

@Composable
fun VoiceSetup(w: Workspace) {
    var v by remember { mutableStateOf(w.initialVoiceForm()) }
    val profiles = w.profiles
    val rt = v.mode == VoiceMode.Realtime
    val primary = w.voiceDefault
    val realtime = profiles.find { it.id == v.realtime }
    val transcription = profiles.find { it.id == v.stt }
    val speech = profiles.find { it.id == v.tts }
    val input = if (v.chatAudio) Service.ChatAudio else Service.Transcription
    val hideHost = w.prefs.hideHosts
    val valid = if (rt) profiles.any { it.id == v.realtime } && v.realtimeModel.isNotBlank()
        else v.hasSpeechModel && profiles.any { it.id == v.stt } && profiles.any { it.id == v.tts } && (!v.chatAudio || v.sttModel.isNotBlank())
    fun save() {
        w.preferences(w.prefs.copy(voice = v.copy(realtimeModel = v.realtimeModel.trim(), sttModel = v.sttModel.trim(),
            ttsModel = v.ttsModel.trim(), ttsVoice = v.ttsVoice.trim(), realtimeVoice = v.realtimeVoice.trim(),
            transcription = v.transcription.trim())))
        w.back()
    }
    PageForm("Voice setup", w::back, extra = { TextButton({ save() }, enabled = valid) { Text("Save") } }) {
        Choices(VoiceMode.entries, v.mode, { it.label }) { v = v.copy(mode = it) }
        Hint(if (rt) "A compatible Realtime WebSocket server handles the whole call. Each session starts fresh. The mic opens only after the server confirms PCM audio."
            else "Audio goes to transcription. Text goes to your selected chat model and its enabled tools. The reply goes to speech synthesis.",
            icon = Icons.Rounded.GraphicEq)
        if (primary != null && (if (rt) v.realtime != primary.id else v.stt != primary.id || v.tts != primary.id)) {
            Panel {
                Line(Icons.Rounded.Dns, "Use chat server", primary.display(hideHost)) {
                    v = v.suggest(primary, replace = true)
                }
            }
        }
        if (profiles.isEmpty()) {
            Text("Add a server before setting up voice.")
        } else if (rt) {
            ServicePicker("Realtime server", profiles, v.realtime, hideHost) { id ->
                if (v.realtime != id) v = v.selectRealtime(id).copy(realtimeModel = profiles.first { it.id == id }.suggestion(Service.Realtime))
            }
            CatalogField(w, realtime, Service.Realtime, "Realtime model ID", v.realtimeModel) {
                if (it != v.realtimeModel) v = v.copy(realtimeModel = it.take(384), realtimeVoice = "")
            }
            CatalogField(w, realtime, Service.Realtime, "Voice (optional)", v.realtimeVoice, voiceFor = v.realtimeModel) {
                v = v.copy(realtimeVoice = it.take(120))
            }
            CatalogField(w, realtime, Service.Transcription, "Input transcription model (optional)", v.transcription,
                supporting = "Leave blank to skip requesting input transcripts.") {
                v = v.copy(transcription = it.take(384))
            }
            Text("Uses the server’s /realtime route over WSS, or WS for an approved LAN endpoint. Requires 24 kHz mono PCM16.",
                color = colors.onSurfaceVariant, style = fonts.bodyMedium)
        } else {
            Section("1   Transcribe your voice")
            ServicePicker("Transcription server", profiles, v.stt, hideHost) { id ->
                if (v.stt != id) v = v.selectTranscription(id).copy(sttModel = profiles.first { it.id == id }.suggestion(input))
            }
            Choices(listOf(false, true), v.chatAudio, { if (it) "Chat audio" else "Transcriptions" }) {
                if (v.chatAudio != it) v = v.copy(chatAudio = it, reviewTranscript = it,
                    sttModel = transcription?.suggestion(if (it) Service.ChatAudio else Service.Transcription).orEmpty())
            }
            if (v.chatAudio) Hint("Sends a WAV to an audio-capable Chat Completions model for transcription. Its text goes to your chat as a user message. Check important requests before approving tools.")
            CatalogField(w, transcription, input, "Transcription model", v.sttModel,
                hint = if (v.chatAudio) "Audio model ID" else "Server default",
                supporting = if (v.chatAudio) "Required. Use a model verified with input_audio." else "Optional if your server supplies a default.") {
                v = v.copy(sttModel = it.take(384))
            }
            Panel {
                Toggle("Review before sending", v.reviewTranscript,
                    "Check or edit each transcript before it goes to chat. Recording pauses during review.") {
                    v = v.copy(reviewTranscript = it)
                }
            }
            Section("2   Send to the current chat")
            Panel {
                val target = w.chat?.takeUnless { it.realtime }
                Line(Icons.Rounded.Forum, target?.model ?: "Select a text chat before calling",
                    w.profile?.let { if (hideHost) it.name else it.base }.orEmpty())
                if (target != null) {
                    HorizontalDivider(Modifier.padding(horizontal = 16.dp), color = colors.outlineVariant)
                    Toggle("Pre-warm chat model", v.prewarms(target),
                        "Sends “Hi” once per call so this model can load while you speak. The reply limit is one token. Charges may apply.") {
                        v = v.withPrewarm(target, it)
                    }
                }
            }
            Section("3   Speak the reply")
            ServicePicker("Speech server", profiles, v.tts, hideHost) { id ->
                if (v.tts != id) v = v.selectSpeech(id).copy(ttsModel = profiles.first { it.id == id }.suggestion(Service.Speech))
            }
            CatalogField(w, speech, Service.Speech, "Speech model", v.ttsModel, hint = "Synthesis model ID") {
                if (v.ttsModel != it) v = v.copy(ttsModel = it.take(384), ttsVoice = "", defaultSpeech = false)
            }
            if (v.ttsModel.isBlank()) Panel {
                Toggle("Use server default", v.defaultSpeech, "The server will choose the speech model.") {
                    v = v.copy(defaultSpeech = it)
                }
            }
            CatalogField(w, speech, Service.Speech, "Voice (optional)", v.ttsVoice, hint = "Server default",
                voiceFor = v.ttsModel) { v = v.copy(ttsVoice = it.take(120)) }
            if (speech != null) Panel {
                Toggle("Stream speech over WebSocket", v.streamSpeech,
                    "Send reply text to /api/tts/stream on this server without an API key. Requires a compatible speech model.") {
                    v = v.copy(streamSpeech = it)
                }
            }
            if (!v.streamSpeech) Choices(listOf(false, true), v.rawPcm, { if (it) "PCM · 24 kHz" else "WAV" }) { v = v.copy(rawPcm = it) }
            SpeechPreview(w, v)
        }
        OutlinedButton({ w.rememberVoiceForm(v); w.editProfile() }, Modifier.fillMaxWidth().heightIn(min = 50.dp)) {
            Icon(Icons.Rounded.Add, null); Spacer(Modifier.width(8.dp)); Text("Add another endpoint")
        }
        Section("Listening")
        Panel {
            Toggle("Hands-free", v.handsFree, "Start listening when you open Voice or use the assistant shortcut. Resume after each reply.") {
                v = v.copy(handsFree = it)
            }
            if (v.handsFree) Toggle("Interrupt by speaking", v.voiceInterruptions,
                "Keep the mic open during replies. Headphones help prevent speaker audio from interrupting the call.") {
                v = v.copy(voiceInterruptions = it)
            }
            Column(Modifier.padding(horizontal = 18.dp, vertical = 10.dp)) {
                Text("Noise threshold", style = fonts.titleSmall)
                Slider(v.vadThreshold.toFloat(), { v = v.copy(vadThreshold = it.toInt()) },
                    valueRange = 200f..3200f, steps = 29, modifier = Modifier.semantics { contentDescription = "Noise threshold" })
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text("Quiet room", style = fonts.bodySmall)
                    Text("Noisy room", style = fonts.bodySmall)
                }
            }
        }
        Hint("No background listening. No audio files are saved. Transcripts stay in history. These services may retain requests.", icon = Icons.Rounded.Shield)
        Primary("Save voice settings", Icons.Rounded.Check, valid) { save() }
    }
}

@Composable
private fun SpeechPreview(w: Workspace, settings: VoiceSettings) {
    val scope = rememberCoroutineScope()
    var preview by remember { mutableStateOf<Job?>(null) }
    var message by remember(settings) { mutableStateOf("") }
    LifecycleResumeEffect(settings) { onPauseOrDispose { preview?.cancel() } }
    val selected = w.profiles.firstOrNull { it.id == settings.tts }
    OutlinedButton({
        if (preview != null) preview?.cancel()
        else {
            preview = scope.launch(start = CoroutineStart.LAZY) {
                message = ""
                try {
                    w.previewVoice(settings)
                    message = "Sample played."
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) { message = failure(e) }
                finally { preview = null }
            }
            preview?.start()
        }
    }, enabled = selected != null && settings.hasSpeechModel, modifier = Modifier.fillMaxWidth().heightIn(min = 50.dp)) {
        Icon(if (preview == null) Icons.AutoMirrored.Rounded.VolumeUp else Icons.Rounded.Stop, null)
        Spacer(Modifier.width(8.dp))
        Text(if (preview == null) "Preview speech" else "Stop preview")
    }
    RevealResult(message) {
        Text(message.ifEmpty { "Preview sends “Your voice is ready.” to the speech server. The microphone stays off." },
            color = colors.onSurfaceVariant, style = fonts.bodySmall)
    }
}

@Composable
fun rememberStartCall(w: Workspace): () -> Unit {
    val context = LocalContext.current
    val owner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    var authorized by remember { mutableStateOf(false) }
    val current by owner.lifecycle.currentStateAsState()
    LaunchedEffect(authorized, current) {
        if (authorized && current == androidx.lifecycle.Lifecycle.State.RESUMED) {
            authorized = false
            w.startVoice()
        }
    }
    val request = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) authorized = true else w.voicePermissionDenied()
    }
    val start: () -> Unit = {
        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED)
            request.launch(Manifest.permission.RECORD_AUDIO)
        else if (current == androidx.lifecycle.Lifecycle.State.RESUMED) w.startVoice()
    }
    LaunchedEffect(current, w.inAssistant) {
        if (current == androidx.lifecycle.Lifecycle.State.RESUMED && w.consumeVoiceEntry()) start()
    }
    return start
}

/** Keep split services visible on the assistant surface before the mic opens. */
fun voiceServices(w: Workspace, current: String?): String {
    val v = w.prefs.voice
    val split = v.stt != current || v.tts != current
    if (!split) return ""
    fun endpoint(id: String) = w.profiles.firstOrNull { it.id == id }?.display(w.prefs.hideHosts) ?: "Choose service"
    return "\nMic · ${endpoint(v.stt)}\nSpeech · ${endpoint(v.tts)}"
}

fun voiceDestination(w: Workspace): String {
    val v = w.prefs.voice
    fun name(id: String) = w.profiles.find { it.id == id }?.let { it.display(w.prefs.hideHosts) } ?: "Not selected"
    return if (v.mode == VoiceMode.Realtime) "${v.realtimeModel} · ${name(v.realtime)}"
        else "${w.chat?.model.orEmpty()} · ${w.profile?.display(w.prefs.hideHosts).orEmpty()}"
}

@Composable
fun VoiceScreen(w: Workspace) {
    val v = w.prefs.voice
    val s = w.voice
    val context = LocalContext.current
    val start = rememberStartCall(w)
    val configured = w.voiceReady()
    var transcript by remember { mutableStateOf(false) }
    val callMessages = w.messages.filter { it.voice }
    val current = callMessages.filter { it.turnId == s.turnId }
    val spoken = current.lastOrNull { it.role == dev.nostos.core.Role.User && it.note.isEmpty() }
    val recent = current.lastOrNull { it.role == dev.nostos.core.Role.Assistant }
    val panel = remember(recent?.cards) { recent?.cards?.asReversed()?.firstNotNullOfOrNull { dev.nostos.tools.ShowPanel.from(it) } }
    val dark = LocalDark.current
    val gradient = if (dark) listOf(colors.surface, Color(0xff142e43), colors.surface)
        else listOf(colors.surface, Color(0xffe7eef0), colors.surface)
    Column(Modifier.fillMaxSize().background(Brush.verticalGradient(gradient)), horizontalAlignment = Alignment.CenterHorizontally) {
        Top("Voice", w::back) {
            Glyph(Icons.Rounded.Subtitles, "Transcript", callMessages.isNotEmpty()) { transcript = true }
            Glyph(Icons.Rounded.Tune, "Voice settings", !s.active) { w.navigate(Page.VoiceSetup) }
        }
        BoxWithConstraints(Modifier.weight(1f).readingWidth()) {
            val available = maxHeight
            val orb = (maxHeight * .44f).coerceIn(126.dp, 308.dp)
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).heightIn(min = available)
                .padding(horizontal = 22.dp, vertical = 6.dp), horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.SpaceEvenly) {
                Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(7.dp)) {
                    Surface(color = colors.primaryContainer, shape = CircleShape) {
                        Text(if (v.mode == VoiceMode.Turns) "Turn-based voice" else "Realtime · WebSocket",
                            Modifier.padding(horizontal = 14.dp, vertical = 7.dp), style = fonts.labelLarge, color = colors.onPrimaryContainer)
                    }
                    if (configured || s.active) Text(voiceDestination(w), style = fonts.titleSmall,
                        color = colors.onSurface, textAlign = TextAlign.Center)
                }
                VoiceOrb(s, Modifier.size(if (panel != null && s.active) 98.dp else orb))
                Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(when {
                        s.active && s.muted && !s.canInterrupt -> "Microphone muted"
                        !configured -> "Set up voice"
                        else -> s.phase.label
                    }, style = fonts.headlineMedium, textAlign = TextAlign.Center,
                        modifier = Modifier.semantics { heading(); liveRegion = LiveRegionMode.Polite })
                    if (s.prewarm.isNotEmpty()) {
                        Text(s.prewarm, style = fonts.bodySmall, textAlign = TextAlign.Center, color = colors.onSurfaceVariant)
                    }
                    if (s.note.isNotBlank()) {
                        Text(s.note, style = fonts.bodyMedium, textAlign = TextAlign.Center,
                            color = if (s.phase == Phase.Disconnected) colors.error else colors.onSurfaceVariant)
                        if (s.needsMicrophonePermission) TextButton({
                            context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, "package:${context.packageName}".toUri()))
                        }) { Text("Open Android settings") }
                    }
                    if (s.active && spoken != null) {
                        Text("You · ${spoken.text}", maxLines = 2, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center,
                            style = fonts.bodyMedium, color = colors.onSurfaceVariant,
                            modifier = Modifier.clip(smallRound).clickable { transcript = true }.padding(6.dp))
                    }
                    if (s.active && recent != null) {
                        val text = recent.text.ifBlank { recent.cards.lastOrNull()?.name.orEmpty() }
                        if (text.isNotEmpty()) Text(speakable(text), maxLines = 4, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center,
                            style = fonts.bodyLarge, modifier = Modifier.clip(smallRound).clickable { transcript = true }.padding(8.dp))
                    } else if (!configured) {
                        Text(if (w.chat?.realtime == true && v.mode == VoiceMode.Turns) "Open a text conversation to use turn-based voice."
                            else "Choose your speech services or a compatible Realtime server. Nothing is sent until you start.",
                            style = fonts.bodyMedium, textAlign = TextAlign.Center, color = colors.onSurfaceVariant)
                    } else if (!s.active && v.mode == VoiceMode.Turns) {
                        if (w.chat?.let(v::prewarms) == true) {
                            Text("Model pre-warm on · Once per call", style = fonts.bodySmall, color = colors.primary)
                        }
                        listOf(
                            Triple(if (v.chatAudio) "Chat audio" else "Transcription", v.stt, v.sttModel),
                            Triple("Speech", v.tts, v.ttsModel)
                        ).forEach { (label, id, model) ->
                            val server = w.profiles.find { it.id == id }
                            Text("$label · ${model.ifBlank { "Server default" }} · ${server?.display(w.prefs.hideHosts).orEmpty()}", style = fonts.bodySmall,
                                textAlign = TextAlign.Center, color = colors.onSurfaceVariant)
                        }
                    }
                    if (panel != null && s.active) PanelView(panel)
                    if (s.firstAudioMs != null) Text("Time to audio · ${s.firstAudioMs} ms",
                        style = fonts.bodySmall, color = colors.onSurfaceVariant)
                }
            }
        }
        Column(Modifier.readingWidth().padding(horizontal = 20.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            if (!s.active) {
                if (configured) Choices(listOf(false, true), v.handsFree, { if (it) "Hands-free" else "Push to talk" }) {
                    if (it != v.handsFree) w.toggleHands()
                }
                if (configured) Primary(if (s.phase == Phase.Disconnected) "Start a new call" else "Start call",
                    Icons.Rounded.Call, !w.busy) { start() }
                else Primary("Voice settings", Icons.Rounded.Tune) { w.navigate(Page.VoiceSetup) }
                Text("Microphone off · no saved audio", style = fonts.bodySmall, color = colors.onSurfaceVariant)
            } else LiveControls(w)
        }
    }
    if (transcript) Sheet("Voice transcript", { transcript = false }) {
        LazyColumn(Modifier.fillMaxWidth().heightIn(max = 495.dp), verticalArrangement = Arrangement.spacedBy(12.dp),
            state = rememberLazyListState(initialFirstVisibleItemIndex = (callMessages.size - 1).coerceAtLeast(0))) {
            items(callMessages.size) { MessageView(w, callMessages[it], compact = true) }
        }
    }
}

@Composable
fun LiveControls(w: Workspace, compact: Boolean = false) {
    val state = w.voice
    var routing by remember { mutableStateOf(false) }
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(10.dp)) {
        if (!state.handsFree && !state.muted && state.phase != Phase.Connecting) {
            val recording = state.phase == Phase.Capturing
            val pressLabel = if (recording) "Release to send" else if (state.canInterrupt) "Hold to interrupt & talk" else "Hold to talk"
            Surface(Modifier.fillMaxWidth().heightIn(min = if (compact) 54.dp else 62.dp).clip(CircleShape)
                .pointerInput(w) {
                    detectTapGestures(onPress = {
                        w.push()
                        var released = false
                        try { released = tryAwaitRelease() }
                        finally { if (released) w.release() else w.cancelPush() }
                    })
                }.semantics(mergeDescendants = true) {
                    role = androidx.compose.ui.semantics.Role.Button
                    onClick(if (recording) "Finish speaking" else "Start speaking") {
                        if (recording) w.release() else w.push()
                        true
                    }
                }, shape = CircleShape, color = if (recording) colors.tertiary else colors.primary,
                contentColor = if (recording) colors.onTertiary else colors.onPrimary) {
                Row(Modifier.padding(12.dp), horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Rounded.Mic, null); Spacer(Modifier.width(10.dp)); Text(pressLabel, style = fonts.titleSmall)
                }
            }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly,
            verticalAlignment = Alignment.CenterVertically) {
            FilledTonalIconButton(w::mute, Modifier.size(52.dp)) {
                Icon(if (state.muted) Icons.Rounded.MicOff else Icons.Rounded.Mic, if (state.muted) "Unmute" else "Mute")
            }
            val route = state.routes.find { it.id == state.selectedRoute }?.label
            FilledTonalIconButton({ routing = true }, Modifier.size(52.dp)) {
                Icon(when (route) {
                    "Bluetooth" -> Icons.Rounded.BluetoothAudio
                    "Earpiece" -> Icons.Rounded.PhoneAndroid
                    "Headset" -> Icons.Rounded.Headphones
                    else -> Icons.AutoMirrored.Rounded.VolumeUp
                }, "Audio route · ${route ?: "System"}")
            }
            if (state.canInterrupt) FilledTonalIconButton(w::interruption, Modifier.size(52.dp)) {
                Icon(Icons.Rounded.FrontHand, "Interrupt")
            }
            FilledIconButton(w::endVoice, Modifier.size(56.dp), colors = IconButtonDefaults.filledIconButtonColors(
                containerColor = Color(0xffbe3c3e), contentColor = Color.White)) {
                Icon(Icons.Rounded.CallEnd, "End call")
            }
        }
        if (!compact) Text(if (state.muted) "Muted" else if (state.hasMic) "Microphone on · ${if (state.handsFree) "Hands-free" else "Push to talk"}"
            else "Microphone off", color = colors.onSurfaceVariant, style = fonts.bodySmall)
    }
    if (routing) Sheet("Audio route", { routing = false }) {
        if (state.routes.isEmpty()) Text("No selectable audio devices. Android is routing the call.")
        Panel {
            state.routes.forEach { route ->
                Line(if (route.id == state.selectedRoute) Icons.Rounded.CheckCircle else Icons.Rounded.RadioButtonUnchecked,
                    route.label, end = {}) { w.route(route.id); routing = false }
            }
        }
        Text("Paired Bluetooth headsets appear here when Android makes them available for calls.", style = fonts.bodySmall)
    }
}

@Composable
fun VoiceOrb(state: VoiceUi, modifier: Modifier) {
    val dark = LocalDark.current
    val level by animateFloatAsState(if (state.muted) 0f else state.level, tween(110), label = "Input level")
    val looping = state.active && !state.muted
    val phase = if (looping) {
        val transition = rememberInfiniteTransition(label = "Voice")
        transition.animateFloat(0f, (2 * PI).toFloat(), infiniteRepeatable(tween(3600, easing = LinearEasing)), label = "Water").value
    } else .86f
    Canvas(modifier) {
        val r = size.minDimension * .38f
        val c = center
        val heat = level + if (state.phase == Phase.Speaking) .36f else 0f
        val pale = if (dark) Color(0xff89c6f3) else Color(0xff467aa2)
        drawCircle(Brush.radialGradient(listOf(pale.copy(.26f), Color.Transparent), center, r * 1.32f), r * 1.32f)
        repeat(3) { i ->
            drawCircle(pale.copy(.32f - .08f * i), r * (1.05f + i * .09f + .02f * sin(phase + i) + heat * .05f),
                style = Stroke(width = .85.dp.toPx()))
        }
        val path = Path().apply { addOval(Rect(center, r)) }
        clipPath(path) {
            drawRect(Brush.verticalGradient(listOf(Color(0xff204764), Color(0xff76a8bf), Color(0xffffcd9a)), c.y-r, c.y+.2f*r))
            val sun = c - Offset(0f, (.14f + sin(phase) * .035f) * r)
            drawCircle(Color(0xffffebc7).copy(.2f), r*.44f + heat * r * .05f, sun)
            drawCircle(Brush.verticalGradient(listOf(Color(0xffffe9af), Sun), sun.y-r*.35f, sun.y+r*.35f), r*.33f, sun)
            repeat(7) { i ->
                val wave = Path()
                val y = c.y + r * (.01f + i*.145f)
                wave.moveTo(c.x-r, c.y+r)
                for (step in 0..100) {
                    val f = step / 50f - 1
                    val amplitude = .09f + heat*.13f
                    val offset = (sin(f*4f + phase + i*.72f) * amplitude +
                        sin(f*7f - phase - i*.34f) * .035f + f*.055f) * r
                    wave.lineTo(c.x+f*r, y+offset)
                }
                wave.lineTo(c.x+r,c.y+r)
                wave.close()
                val tint = lerp(Color(0xffebf1e6), Color(0xff0e2c49), .27f+i*.12f)
                drawPath(wave, tint)
                drawPath(wave, Foam.copy(.45f), style = Stroke(.72.dp.toPx()))
            }
        }
    }
}
