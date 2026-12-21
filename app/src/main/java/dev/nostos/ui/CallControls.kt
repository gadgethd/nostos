package dev.nostos.ui

import android.content.Intent
import android.provider.Settings
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import dev.nostos.*
import dev.nostos.core.Service
import dev.nostos.core.VoiceMode
import dev.nostos.voice.*
import kotlinx.coroutines.withTimeoutOrNull

@Composable
internal fun rememberStartCall(w: Workspace): () -> Unit {
    val current by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    val start = microphoneAction(w::voicePermissionDenied, w::clearMicrophoneWarning) {
        if (w.inAssistant || w.page == Page.Voice) {
            w.assistantTyping = false
            w.startVoice()
        }
    }
    LaunchedEffect(current, w.inAssistant) {
        if (current == Lifecycle.State.RESUMED && w.consumeVoiceEntry()) start()
    }
    return start
}

fun voiceDestination(w: Workspace): String {
    val v = w.voiceSettings
    val realtime = v.mode == VoiceMode.Realtime
    val p = if (realtime) w.profiles.find { it.id == v.realtime } else w.profile
    val model = if (realtime) v.realtimeModel else w.chat?.model.orEmpty()
    return listOf(model, p?.display(w.prefs.hideHosts).orEmpty()).filter(String::isNotBlank).joinToString(" · ")
}

internal fun callStatus(w: Workspace): String {
    val s = w.voice
    return when {
        !w.voiceReady() -> "Set up voice"
        s.needsMicrophonePermission -> "Microphone access is off"
        !s.active -> if (s.phase == Phase.Idle) "Start call" else "Call ended"
        s.muted && !s.canInterrupt -> "Microphone muted"
        s.phase == Phase.Capturing && !s.handsFree -> "Release to send"
        s.phase == Phase.Listening && !s.hasMic -> "Connecting"
        else -> s.phase.label
    }
}

internal fun callHint(w: Workspace): String {
    val s = w.voice
    return when {
        !w.voiceReady() -> "Choose " + w.missingVoice().joinToString(" and ") + " to use this mode."
        s.needsMicrophonePermission -> ""
        s.note.isNotBlank() && (s.active || s.phase == Phase.Ended) -> s.note
        !s.active -> "Tap Beacon to start"
        s.canInterrupt -> "Tap Beacon to interrupt"
        s.muted -> "Tap Beacon to unmute"
        s.phase == Phase.Connecting -> "Microphone off"
        !s.handsFree && s.hasMic -> "Slide away to cancel"
        !s.handsFree -> "Press and hold Beacon"
        else -> ""
    }
}

/** Pointer capture must survive phase changes. A cancelled drag never commits audio. */
@Composable
internal fun CallBeacon(
    w: Workspace, modifier: Modifier, start: () -> Unit, setup: () -> Unit,
    arrive: Boolean = true, artwork: Modifier = Modifier.fillMaxSize(),
) {
    val state = w.voice
    val label = when {
        !w.voiceReady() -> "Set up voice"
        !state.active -> "Start voice call"
        state.canInterrupt -> "Interrupt response"
        state.muted -> "Unmute"
        state.handsFree -> "Mute"
        state.hasMic -> "Finish speaking"
        else -> "Hold to talk"
    }
    fun click() {
        when {
            !w.voiceReady() -> setup()
            !w.voice.active -> start()
            w.voice.canInterrupt -> w.interruption()
            w.voice.muted || w.voice.handsFree -> w.mute()
            w.voice.hasMic -> w.release()
            else -> w.push()
        }
    }
    val hold = state.active && !state.handsFree && !state.muted &&
        state.phase != Phase.Connecting && state.phase != Phase.Reviewing
    val gesture = if (hold) Modifier.pointerInput(w) {
        detectTapGestures(onPress = {
            if (w.voice.canInterrupt) {
                w.interruption()
                // A tap is only an interruption. A sustained press starts a new utterance.
                if (withTimeoutOrNull(220) { tryAwaitRelease() } != null) return@detectTapGestures
            }
            w.push()
            var released = false
            try { released = tryAwaitRelease() }
            finally { if (released) w.release() else w.cancelPush() }
        })
    }.semantics { onClick(label) { click(); true } }
    else Modifier.clickable(interactionSource = remember { MutableInteractionSource() }, indication = null,
        enabled = state.phase != Phase.Connecting && state.phase != Phase.Reviewing, onClick = ::click)
    Box(modifier.then(gesture).semantics {
        contentDescription = label
        role = Role.Button
        stateDescription = callStatus(w)
    }, contentAlignment = Alignment.Center) {
        Beacon(artwork, state, arrive = arrive)
        if (state.muted) Icon(Icons.Rounded.MicOff, null, tint = colors.onSurface)
    }
}

@Composable
internal fun CallStatus(w: Workspace, modifier: Modifier = Modifier, small: Boolean = false) {
    Text(callStatus(w), modifier.semantics { liveRegion = LiveRegionMode.Polite },
        color = colors.primary, style = if (small) fonts.titleSmall else fonts.titleMedium,
        textAlign = TextAlign.Center)
}

@Composable
internal fun CallControls(w: Workspace, close: () -> Unit, setup: () -> Unit) {
    val s = w.voice
    val v = w.voiceSettings
    var transcript by remember { mutableStateOf(false) }
    val messages = w.messages.filter { it.voice }
    if (transcript) {
        Sheet("Voice transcript", { transcript = false }) {
            LazyColumn(Modifier.fillMaxWidth().heightIn(max = 495.dp), verticalArrangement = Arrangement.spacedBy(12.dp),
                state = rememberLazyListState(initialFirstVisibleItemIndex = messages.lastIndex.coerceAtLeast(0))) {
                items(messages, key = { it.id }) { MessageView(w, it, compact = true) }
            }
            Secondary("Back to call") { transcript = false }
        }
        return
    }
    Sheet("Microphone controls", close) {
        Caption(listOf(v.mode.label, voiceDestination(w)).filter { it.isNotBlank() }.joinToString(" · "))
        Panel {
            if (s.active) {
                Line(if (s.muted) Icons.Rounded.Mic else Icons.Rounded.MicOff, if (s.muted) "Unmute" else "Mute",
                    if (s.hasMic) "Microphone on" else "Microphone off") { w.mute(); close() }
                if (s.canInterrupt) {
                    Rule()
                    Line(Icons.Rounded.Stop, "Interrupt response") { w.interruption(); close() }
                }
                Rule()
            }
            Toggle("Hands-free", v.handsFree, if (s.active) "End this call to change how you speak."
                else "When off, hold Beacon to speak. For spoken approvals, the mic still listens briefly for yes or no.", !s.active && !w.busy) { w.toggleHands() }
            Rule()
            Toggle("Show captions", v.showTranscript) { w.toggleCaptions() }
            if (messages.isNotEmpty()) {
                Rule()
                Line(Icons.Rounded.Subtitles, "Voice transcript") { transcript = true }
            }
        }
        if (s.active) {
            Section("Audio route")
            if (s.routes.isEmpty()) Caption("Android is choosing the audio device.")
            else Panel {
                s.routes.forEach { device ->
                    Line(if (s.selectedRoute == device.id) Icons.Rounded.Check else Icons.Rounded.Speaker,
                        device.label) { w.route(device.id) }
                }
            }
        }
        if (v.mode == VoiceMode.Turns) {
            fun endpoint(id: String, model: String) = w.profiles.find { it.id == id }?.let {
                listOf(it.display(w.prefs.hideHosts), model).filter(String::isNotEmpty).joinToString(" · ")
            } ?: "Off"
            Panel {
                Line(title = "Transcription", detail = endpoint(v.stt, v.sttModel))
                Rule()
                Line(title = "Speech", detail = endpoint(v.tts, listOf(v.ttsModel, v.ttsVoice)
                    .filter(String::isNotEmpty).joinToString(" · ")))
            }
        }
        if (s.prewarm.isNotBlank()) Caption(s.prewarm)
        else if (w.chat?.let(v::prewarms) == true) Caption("Model pre-warm on · Once per call")
        s.firstAudioMs?.let { Caption("Time to first audio · $it ms") }
        Secondary(if (s.active) "End call and open voice settings" else "Voice settings") {
            close()
            w.endVoice()
            setup()
        }
        if (s.active) Primary("End call", Icons.Rounded.CallEnd) { w.endVoice(); close() }
    }
}

@Composable
internal fun CallFailureSheet(w: Workspace, retry: () -> Unit, settings: () -> Unit) {
    val issue = w.voice.failure ?: return
    var details by remember(issue) { mutableStateOf(false) }
    var review by remember(issue) { mutableStateOf(false) }
    val parts = issue.speechRetry
    if (parts != null && w.playing == parts.message) {
        Sheet("Playing reply in parts", w::stopPlayback) {
            Caption("The call is over. The microphone is off.")
            Primary("Stop playback", Icons.Rounded.Stop, click = w::stopPlayback)
        }
        return
    }
    Sheet(issue.title, w::dismissFailure) {
        issue.status?.let { Text("HTTP $it", style = fonts.titleMedium, color = colors.error) }
        Text(issue.guidance, style = fonts.bodyLarge)
        Caption("The call stopped. Your conversation is here and the microphone is off.")
        Panel {
            Line(if (details) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                "Technical details", end = {}) { details = !details }
            if (details) {
                Rule()
                val protocol = when (issue.service) {
                    Service.Realtime -> "WebSocket · Realtime"
                    Service.Speech -> if (w.voiceSettings.streamSpeech) "WebSocket · Speech output" else "HTTP · Speech output"
                    null -> w.voiceSettings.mode.label
                    else -> "HTTP · ${issue.service.label}"
                }
                Line(title = issue.stage, detail = listOfNotNull(protocol,
                    "No HTTP status reported".takeIf { issue.status == null && issue.stage != MIC_ACCESS },
                    if (w.voice.handsFree) "Hands-free" else "Push to talk").joinToString("\n"))
            }
        }
        if (issue.contextReview != null) {
            Primary("Review context limit", Icons.Rounded.Tune, !w.busy) { review = true }
            Secondary("Retry without allowing", !w.busy) { w.dismissFailure(); retry() }
        } else if (parts != null && w.retrySpeaker(issue) != null) {
            Primary("Hear reply in parts", Icons.Rounded.PlayArrow, !w.busy, click = w::offerSpeechRetry)
            Secondary("Restart call") { w.dismissFailure(); retry() }
        } else {
            Primary(if (issue.service == Service.Speech) "Restart call" else "Retry", Icons.Rounded.Refresh) {
                w.dismissFailure()
                retry()
            }
        }
        if (issue.stage == MIC_ACCESS) {
            val context = LocalContext.current
            Secondary("Android privacy settings") {
                runCatching {
                    context.startActivity(Intent(Settings.ACTION_PRIVACY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                }.onFailure { w.notify("Check microphone access in Android Quick Settings.") }
            }
        } else Secondary("Check settings") { settings() }
        TextButton(w::dismissFailure, Modifier.align(Alignment.CenterHorizontally)) { Text("Dismiss") }
    }
    if (review && issue.contextReview != null) Confirm("Allow unconfirmed context limit?",
        "${voiceDestination(w)}\n\n" +
            "This server may drop older messages without warning. Nostos will keep asking it to preserve the full context and block any explicit automatic trimming.\n\n" +
            "Remember this choice for this Realtime model and route in this profile, then restart the call. You can turn it off in Realtime settings.",
        "Allow & retry", { review = false }) {
        if (w.acceptContextLimit(issue)) retry() else w.notify("The call changed. Check Realtime settings.")
    }
}
