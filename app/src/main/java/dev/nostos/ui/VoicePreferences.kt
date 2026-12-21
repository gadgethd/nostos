package dev.nostos.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import dev.nostos.*
import dev.nostos.core.*
import dev.nostos.core.Role
import dev.nostos.net.*
import kotlinx.coroutines.*
import kotlin.math.roundToInt

@Composable
fun VoiceSetup(w: Workspace) {
    val owner = w.voiceDefault
    if (owner == null) {
        PageForm("Voice & dictation", w::back) {
            Caption("Add a server to choose your chat, transcription, speech or Realtime model.")
            Primary("Add server") { w.editProfile() }
        }
        return
    }
    val current = w.chat?.takeIf { it.profileId == owner.id && !it.archived }
    val starting = current?.model ?: owner.model
    val form = remember(owner.id) { w.voiceForm(owner, starting) }
    var model by form.chatModel
    var v by form.settings
    val realtime = v.mode == VoiceMode.Realtime
    val dirty = v != owner.settings.voice || model != starting
    var service by form.service
    var listening by form.listening
    var discard by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    val chat = current?.copy(model = model) ?: Chat(profileId = owner.id, model = model)
    fun back() {
        w.dictation.cancel()
        w.dictation.dismissError()
        when {
            service != null -> service = null
            listening -> listening = false
            dirty -> discard = true
            else -> w.back()
        }
    }
    fun save() {
        val next = v.copy(sttModel = v.sttModel.trim(), ttsModel = v.ttsModel.trim(), ttsVoice = v.ttsVoice.trim(),
            realtimeModel = v.realtimeModel.trim(), realtimeVoice = v.realtimeVoice.trim(), transcription = v.transcription.trim())
        try {
            next.validate()
            requireSafe(model.isEmpty() && starting.isEmpty() || model.trim().validId(), "Enter a valid model ID.")
            if (next.streamSpeech) {
                val server = w.profiles.find { it.id == next.tts } ?: throw Problem("Choose the speech server.")
                requireSafe(gatewayAddress(server.base) && Service.Speech !in server.settings.overrides, "Review the legacy socket and HTTP override.")
            }
            if (model != starting && current != null) w.choose(owner, model)
            w.saveVoice(owner, next, if (model != starting) model.trim() else owner.model)
            w.back()
        } catch (e: Exception) { error = failure(e) }
    }
    BackHandler(onBack = ::back)
    val role = service
    when {
        listening -> Listening(w, v, ::back) { v = it }
        role != null -> PageForm(owner.roleTitle(role), ::back) {
            if (role == Service.Chat || role == Service.Responses) {
                Caption(if (current != null) "Changing this model updates this conversation and new chats on ${owner.name}. Other conversations keep their models." else "The default for new chats on ${owner.name}.")
                CatalogField(w, owner, role, "Chat model", model) { model = it.take(384) }
            } else {
                ServiceFields(w, owner, v, role, true) { v = it }
                if (role == Service.Speech) SpeechPreview(w, v)
            }
            Primary("Done", click = ::back)
        }
        else -> PageForm("Voice & dictation", ::back, extra = {
            TextButton(::save, enabled = !w.busy) { Text("Save") }
        }) {
            Caption(owner.name)
            Choices(VoiceMode.entries, v.mode, VoiceMode::label) { v = v.copy(mode = it) }
            Caption(if (realtime) "Live audio in and out over a single WebSocket. No automatic fallback."
                else "Transcribe, send to chat, then speak the reply.")
            Section("Listening")
            Panel {
                Toggle("Hands-free", v.handsFree) { v = v.copy(handsFree = it) }
                Rule()
                Toggle("Interrupt by speaking", v.voiceInterruptions, enabled = v.handsFree) { v = v.copy(voiceInterruptions = it) }
                Rule()
                Setting("Pause & sensitivity", "${v.listeningPreset} · ${v.pauseMs} ms") { listening = true }
            }
            if (!v.handsFree) Caption("Hold Beacon to speak. Release to send, or slide off to cancel. After a spoken approval question, the mic listens briefly for yes or no.")
            else if (v.voiceInterruptions) Caption("The mic stays on during playback. A headset can help prevent speaker echo.")
            else Caption("Opening voice or the assistant shortcut starts a configured call. Listening pauses during replies.")
            Section("Models & services")
            val summary = owner.withVoice(v)
            fun option(s: Service): String {
                val provider = summary.provider(s, w.profiles)
                val providerName = if (provider == null || provider.id == owner.id) "" else "${provider.name} · "
                val voice = when (s) {
                    Service.Speech -> v.ttsVoice
                    Service.Realtime -> v.realtimeVoice
                    else -> ""
                }
                return providerName + summary.selection(s).ifBlank { "Off" } + if (voice.isNotBlank()) " · $voice" else ""
            }
            Panel {
                if (realtime) {
                    Setting("Realtime", option(Service.Realtime)) { service = Service.Realtime }
                    Rule()
                    Setting("Input transcript", v.transcription.ifBlank { "Server default" }) { service = Service.Realtime }
                } else {
                    Setting("Transcription", option(v.transcriptionRole())) { service = v.transcriptionRole() }
                    Rule()
                    Setting("Chat", model.ifBlank { "Off" }) { service = owner.protocol.service }
                    Rule()
                    Setting("Speech", option(Service.Speech)) { service = Service.Speech }
                    Rule()
                    val format = when {
                        v.streamSpeech -> "Legacy socket"
                        v.rawPcm -> "PCM · 24 kHz"
                        else -> "Streaming WAV"
                    }
                    val split = summary.provider(Service.Speech, w.profiles)?.splitsSpeech(v) == true
                    Setting("Speech output", if (split) "$format · Split" else format) { service = Service.Speech }
                }
            }
            if (realtime) {
                Caption("Spoken approvals use the configured speech and transcription services. Touch decisions are always available.")
                Panel {
                    Setting("Approval speech", option(Service.Speech)) { service = Service.Speech }
                    Rule()
                    Setting("Approval input", option(v.transcriptionRole())) { service = v.transcriptionRole() }
                }
            }
            Section("Conversation")
            Panel {
                Toggle("Brief spoken replies", v.briefReplies,
                    "Ask for short answers unless you need detail. Custom instructions and JSON formats take priority.") {
                    v = v.copy(briefReplies = it)
                }
                if (!realtime) {
                    Rule()
                    Toggle("Review before sending", v.reviewTranscript, "Edit or discard each transcript before chat.") {
                        v = v.copy(reviewTranscript = it)
                    }
                    Rule()
                    Toggle("Pre-warm chat model", v.prewarms(chat),
                        "Send one tiny, separate request when capture starts. No history, files or microphone input.", model.isNotEmpty()) {
                        v = v.withPrewarm(chat, it)
                    }
                }
            }
            Section("Message dictation")
            Panel {
                Toggle("Use transcription server", v.serverDictation, if (v.serverDictation)
                    "Send audio to the selected service. You can edit the draft before sending."
                    else "Use installed on-device recognition only. Review the draft before sending.") {
                    v = v.copy(serverDictation = it)
                }
                if (v.serverDictation) {
                    Rule()
                    Setting("Transcription", option(v.transcriptionRole())) { service = v.transcriptionRole() }
                }
            }
            if (v.serverDictation && !v.hasTranscription) Hint("Choose a transcription model to use server dictation.", warning = true)
            Caption("Voice and text share this conversation. Missing services can be added later.")
            Secondary("Add separate voice server") { w.editProfile() }
            if (error.isNotBlank()) RevealResult(error) { Hint(error, error = true) }
            Primary("Save voice settings", enabled = !w.busy, click = ::save)
        }
    }
    if (discard) Confirm("Discard voice changes?", "Your saved models and listening preferences will stay as they were.",
        "Discard", { discard = false }, true, w::back)
}

@Composable
private fun Listening(w: Workspace, v: VoiceSettings, back: () -> Unit, set: (VoiceSettings) -> Unit) {
    val mic = w.dictation
    var denied by remember { mutableStateOf(false) }
    val start = microphoneAction({ denied = true }, { denied = false }) { w.startDictation(v) }
    val presets = listOf(Triple("Quick", 440, "Short answers"), Triple("Balanced", 720, "Everyday conversation"),
        Triple("Relaxed", 1200, "Time to think mid-sentence"))
    val custom = v.listeningPreset == "Custom"
    val sensitivity = when {
        v.vadThreshold < 480 -> "High"
        v.vadThreshold < 1100 -> "Medium"
        else -> "Low"
    }
    PageForm("Listening", back, extra = { TextButton(back) { Text("Done") } }) {
        Caption("Hands-free voice")
        Text("How long should Nostos wait after you stop speaking?", style = fonts.titleMedium)
        Panel {
            for ((name, pause, hint) in presets) {
                val selected = v.listeningPreset == name
                Line(title = name, detail = hint, enabled = !mic.active, end = {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Caption("$pause ms")
                        if (selected) Icon(Icons.Rounded.Check, "Selected", Modifier.padding(start = 8.dp), tint = colors.primary)
                    }
                }) { set(v.copy(listeningPreset = name, pauseMs = pause, vadThreshold = 700)) }
                Rule()
            }
            Line(title = "Custom", detail = if (custom) "${v.pauseMs} ms · $sensitivity sensitivity" else "Set pause and sensitivity",
                enabled = !mic.active, end = { if (custom) Icon(Icons.Rounded.Check, "Selected", tint = colors.primary) }) {
                set(v.copy(listeningPreset = "Custom"))
            }
        }
        if (custom) {
            Panel {
                Column(Modifier.padding(16.dp)) {
                    Text("Pause before sending · ${v.pauseMs} ms", style = fonts.titleSmall)
                    Slider(v.pauseMs.toFloat(), { set(v.copy(pauseMs = (it / 20).roundToInt() * 20)) },
                        Modifier.semantics { contentDescription = "Pause before sending"; stateDescription = "${v.pauseMs} milliseconds" },
                        valueRange = 200f..2000f, enabled = !mic.active)
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Caption("Shorter"); Caption("Longer")
                    }
                    Spacer(Modifier.height(18.dp))
                    Text("Speech sensitivity · $sensitivity", style = fonts.titleSmall)
                    Slider(2400f - v.vadThreshold.coerceIn(120, 2400),
                        { set(v.copy(vadThreshold = 2400 - it.roundToInt())) },
                        Modifier.semantics { contentDescription = "Speech sensitivity"; stateDescription = sensitivity },
                        valueRange = 0f..2280f, enabled = !mic.active)
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Caption("Less sensitive"); Caption("More sensitive")
                    }
                }
            }
            TextButton({ set(v.copy(listeningPreset = "Balanced", pauseMs = 720, vadThreshold = 700)) },
                Modifier.align(Alignment.CenterHorizontally), enabled = !mic.active) { Text("Restore defaults") }
        }
        Text("Try a phrase with pauses. Test audio stays on this phone and is discarded.",
            Modifier.fillMaxWidth().padding(horizontal = 18.dp), textAlign = TextAlign.Center, color = colors.onSurfaceVariant,
            style = fonts.bodyMedium)
        if (denied) { Hint("Allow microphone access to test listening."); PermissionLink(w) }
        if (mic.error.isNotEmpty()) Hint(mic.error, error = true)
        if (mic.active) LinearProgressIndicator(progress = { mic.level }, modifier = Modifier.fillMaxWidth())
        if (mic.label.isNotEmpty()) Caption(mic.label, tint = colors.primary)
        Primary(if (mic.active) "Stop test" else "Test listening") { if (mic.active) mic.cancel() else start() }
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
