package dev.nostos.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.nostos.*
import dev.nostos.core.*
import dev.nostos.net.*

@Composable
fun ServiceFields(
    w: Workspace, owner: Profile, v: VoiceSettings, role: Service, refresh: Boolean,
    change: (VoiceSettings) -> Unit
) {
    val recognition = role == Service.ChatAudio || role == Service.Transcription
    val realtime = role == Service.Realtime
    val providers = listOf(owner) + w.profiles.filterNot { it.id == owner.id }
    val id = if (realtime) v.realtime else if (recognition) v.stt else v.tts
    val configured = providers.find { it.id == id }
    val server = configured ?: owner
    val name = owner.roleTitle(role)
    var choosing by remember { mutableStateOf(false) }
    fun provider(id: String) = when {
        realtime -> v.selectRealtime(id)
        recognition -> v.selectTranscription(id)
        else -> v.selectSpeech(id)
    }

    Panel {
        Setting("Server", configured?.name ?: "Off") { choosing = true }
    }
    if (choosing) Sheet("$name server", { choosing = false }) {
        Panel {
            providers.forEach { p ->
                Line(if (p.id == id) Icons.Rounded.Check else null, p.name,
                    if (w.prefs.hideHosts) "" else p.base) {
                    choosing = false
                    change(provider(p.id))
                }
            }
            Rule()
            Line(if (id.isBlank()) Icons.Rounded.Check else null, "Off") {
                choosing = false
                change(provider(""))
            }
        }
    }
    if (configured == null) Caption("Choose a server or enter a model ID to use ${owner.name}.")
    if (recognition) {
        Choices(listOf(false, true), v.chatAudio, { if (it) "Chat audio" else "Transcription" }) {
            if (it != v.chatAudio) change(v.copy(chatAudio = it, sttModel = "", defaultStt = false))
        }
        Caption(if (v.chatAudio) "Sends microphone audio as input to a compatible chat model."
            else "Sends a WAV file to the transcription service.")
        CatalogField(w, server, v.transcriptionRole(), "Transcription model", v.sttModel, refresh = refresh) {
            change(provider(server.id).copy(sttModel = it.take(384), defaultStt = false))
        }
        if (!v.chatAudio) Panel {
            Toggle("Use server default", v.defaultStt, "Omit the transcription model ID.") {
                change(provider(server.id).copy(defaultStt = it, sttModel = ""))
            }
        }
    } else if (realtime) {
        Caption("A two-way voice conversation over one WebSocket. Choose a conversational audio model.")
        CatalogField(w, server, role, "Realtime model", v.realtimeModel, refresh = refresh) {
            if (it != v.realtimeModel) change(provider(server.id).copy(realtimeModel = it.take(384),
                realtimeVoice = "", unconfirmedLimitScope = "", cancelOnlyScope = ""))
        }
        CatalogField(w, server, role, "Realtime voice", v.realtimeVoice, "Server default",
            voiceFor = v.realtimeModel, refresh = refresh) { change(provider(server.id).copy(realtimeVoice = it.take(120))) }
        Field("Input transcription model (optional)", v.transcription,
            supporting = "Only if this Realtime service supports input transcripts.") {
            change(provider(server.id).copy(transcription = it.take(384)))
        }
        val scope = remember(server, v.realtime, v.realtimeModel) { server.realtimeScope(v) }
        Panel {
            Toggle("Allow unconfirmed context limit", scope.isNotEmpty() && v.unconfirmedLimitScope == scope,
                "Applies only to this model and route. The server may shorten context without warning. Explicit automatic trimming is still blocked.",
                enabled = scope.isNotEmpty()) {
                change(v.copy(unconfirmedLimitScope = if (it) scope else ""))
            }
            Rule()
            Toggle("Cancel without trimming", scope.isNotEmpty() && v.cancelOnlyScope == scope,
                "For servers that can stop a reply but can’t trim it. This model may remember words you didn’t hear. Applies only to this route.",
                enabled = scope.isNotEmpty()) {
                change(v.copy(cancelOnlyScope = if (it) scope else ""))
            }
        }
    } else {
        CatalogField(w, server, role, "Speech model", v.ttsModel, refresh = refresh) {
            if (it != v.ttsModel) change(provider(server.id).copy(ttsModel = it.take(384), ttsVoice = "", defaultSpeech = false))
        }
        CatalogField(w, server, role, "Voice ID", v.ttsVoice, "Server default", voiceFor = v.ttsModel,
            refresh = refresh) { change(provider(server.id).copy(ttsVoice = it.take(120))) }
        Panel {
            if (!v.streamSpeech) {
                Toggle("Use server default", v.defaultSpeech, "Omit the speech model ID.") {
                    change(provider(server.id).copy(defaultSpeech = it, ttsModel = "", ttsVoice = ""))
                }
                Rule()
            }
            Toggle("Legacy speech socket", v.streamSpeech,
                "Only for compatible gateways. Sends finished reply text to /api/tts/stream on this server, without an API key. Independent of Realtime.",
                enabled = v.streamSpeech || gatewayAddress(server.base) && Service.Speech !in server.settings.overrides) {
                change(provider(server.id).copy(streamSpeech = it, defaultSpeech = false, rawPcm = false, splitSpeechScope = ""))
            }
        }
        if (v.streamSpeech) {
            Hint("The speech socket returns mono PCM at its declared rate and bypasses HTTP speech.", warning = true)
        } else {
            Section("Speech output")
            Choices(listOf(false, true), v.rawPcm, { if (it) "Raw PCM" else "Streaming WAV" }) {
                change(v.copy(rawPcm = it))
            }
            Caption(if (v.rawPcm) "PCM16 little-endian, mono, 24 kHz only."
                else "Playback starts as audio arrives and follows the rate in the WAV header.")
            val scope = remember(server, v) { server.speechScope(v) }
            Panel {
                Toggle("Split long replies", scope.isNotEmpty() && v.splitSpeechScope == scope,
                    "For speech servers that struggle with long replies or lists. Sends up to 8 requests per reply. This can cost more.",
                    enabled = scope.isNotEmpty()) {
                    change(v.copy(splitSpeechScope = if (it) scope else ""))
                }
            }
        }
    }
}

@Composable
fun ChatFields(w: Workspace, f: ServerForm) {
    val p = f.profile
    Choices(Protocol.entries, p.protocol, { it.label }) { protocol ->
        if (protocol != p.protocol) {
            f.profile = p.copy(protocol = protocol, credential = "", settings = p.settings.copy(checks = emptyList()))
            f.service = protocol.service
            if (f.original != null) f.editedKey("")
        }
    }
    if (f.original != null && p.protocol != f.original.protocol) {
        Hint("Changing protocol saves a separate profile. Rename it and enter a key for the new profile if needed.", warning = true)
    }
    CatalogField(w, p, p.protocol.service, "Chat model", p.model, refresh = false) {
        f.profile = p.copy(model = it.take(384))
        if (it.isNotBlank()) f.separate = false
    }
    Panel {
        Toggle("Stream replies", p.stream, "Show text as it arrives.") { f.profile = p.copy(stream = it) }
        if (p.protocol == Protocol.Chat && p.stream) {
            Rule()
            Toggle("Request token usage", p.usage, "Ask for usage on streamed Chat Completions.") { f.profile = p.copy(usage = it) }
        }
        if (p.protocol == Protocol.Chat) {
            Rule()
            Toggle("Chat template options", p.settings.templateOptions,
                "Enable the optional thinking override for servers that accept chat_template_kwargs.") {
                f.profile = p.copy(settings = p.settings.copy(templateOptions = it))
            }
        }
    }
    p.catalog.find { it.id == p.model }?.let { model ->
        var show by remember { mutableStateOf(false) }
        Panel { Line(Icons.Rounded.Info, "Model details", model.id) { show = true } }
        if (show) ModelDetails(model) { show = false }
    }
}
