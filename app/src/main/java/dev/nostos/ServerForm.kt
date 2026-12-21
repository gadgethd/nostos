package dev.nostos

import androidx.compose.runtime.*
import dev.nostos.core.*
import dev.nostos.data.KeyEdits
import dev.nostos.net.*

enum class FormPage { Connect, Review, Routes, Service, Options, Address, Tests }

/** Kept in foreground memory across configuration changes. Never written to saved instance state. */
@Stable
class ServerForm(val original: Profile?, firstRole: Service?, name: String, split: Boolean) {
    private val initial = original ?: Profile(name = name, usage = false)
    var profile by mutableStateOf(initial)
    var keys by mutableStateOf(KeyEdits())
    private val splitInitially = original?.model?.isBlank() ?: split
    var separate by mutableStateOf(splitInitially)
    var screen by mutableStateOf(when {
        firstRole != null -> FormPage.Service
        original == null -> FormPage.Connect
        else -> FormPage.Review
    })
    var previous by mutableStateOf(if (original == null) FormPage.Connect else FormPage.Review)
    var service by mutableStateOf(firstRole ?: Service.Chat)
    var error by mutableStateOf("")
    var discovery by mutableStateOf("")
    var addressKey by mutableStateOf("")
    var clearKey by mutableStateOf(false)
    private val initialRoot = original != null && !original.gatewayCatalogs &&
        original.base.substringAfter("://").substringAfter('/', "").isBlank()
    var bareRoot by mutableStateOf(initialRoot)
        private set
    var routedFrom by mutableStateOf(FormPage.Review)
    val isNew get() = original == null
    val dirty get() = profile != initial || keys.dirty || addressKey.isNotEmpty() || clearKey ||
        separate != splitInitially || bareRoot != initialRoot
    val effectiveBase: String get() {
        val input = profile.resolvedApi(bareRoot).trim()
        val root = input.substringAfter("://").substringAfter('/', "").isEmpty()
        return if (root && input.isNotEmpty() && !bareRoot) input.trimEnd('/') + "/v1" else input
    }

    fun go(next: FormPage) {
        previous = screen
        screen = next
        error = ""
    }
    fun role(s: Service) {
        service = s
        go(FormPage.Service)
    }
    fun editAddress(text: String) {
        if (text == profile.base) return
        // Keep the old profile untouched. Do not carry secrets, model IDs or grants to a new server.
        addressKey = ""
        clearKey = false
        keys = KeyEdits()
        profile = original?.takeIf { it.base == text }?.copy(name = profile.name)
            ?: profile.withAddress(text).copy(usage = false)
        error = ""
        discovery = ""
    }
    fun editTrust(approved: Boolean) {
        // For an explicit HTTP URL this only changes consent. With a bare IP it
        // also changes HTTPS to HTTP, so an earlier key must not follow it.
        val before = effectiveBase
        profile = profile.copy(trusted = approved)
        if (before == effectiveBase) editedKey(addressKey, clearKey) else clearDestinationKeys()
    }
    fun useRoot(enabled: Boolean) {
        if (enabled == bareRoot || profile.gatewayCatalogs) return
        bareRoot = enabled
        clearDestinationKeys()
    }
    private fun clearDestinationKeys() {
        val hadKey = addressKey.isNotBlank() || keys.dirty
        keys = KeyEdits()
        editedKey("")
        if (hadKey) error = "The server address changed. Re-enter any keys for this address."
    }
    fun editedKey(value: String, remove: Boolean = false) {
        addressKey = value
        clearKey = remove
        keys = keys.without(null)
        profile = profile.clearObservations().copy(catalog = emptyList(), directory = Directory())
        error = ""
        discovery = ""
    }

    fun prepare(w: Workspace): Profile {
        val candidate = profile.copy(base = effectiveBase, name = profile.name.trim())
        if (keys.value(null) == null && (clearKey || addressKey.isNotBlank())) {
            keys = keys.change(candidate, null, if (clearKey) "" else addressKey)
        }
        return w.prepare(candidate, keys)
    }

    /** Re-discovery refreshes names. A manual choice, including Off, always wins. */
    fun discovered(result: Profile, suggest: Boolean) {
        var change = result
        if (suggest && !separate && result.model.isEmpty()) {
            val chat = result.suggestion(result.protocol.service)
            val responses = result.suggestion(Service.Responses)
            change = when {
                chat.isNotEmpty() -> result.copy(model = chat)
                result.protocol == Protocol.Chat && responses.isNotEmpty() &&
                    result.catalog.none { Service.Chat in it.services } -> result.copy(model = responses, protocol = Protocol.Responses)
                else -> result
            }
        }
        if (suggest) {
            val v = change.suggestedVoice()
            change = change.withVoice(v.copy(
                stt = v.stt.takeIf { v.hasTranscription }.orEmpty(),
                tts = v.tts.takeIf { v.hasSpeechModel }.orEmpty(),
                realtime = v.realtime.takeIf { v.realtimeModel.isNotEmpty() }.orEmpty()))
        }
        profile = change
        discovery = ""
    }
}

fun Profile.roleTitle(role: Service) = when (role) {
    Service.Chat, Service.Responses -> "Chat"
    Service.Speech -> "Speech"
    Service.ChatAudio -> "Transcription"
    else -> role.label
}

fun VoiceSettings.transcriptionRole() = if (chatAudio) Service.ChatAudio else Service.Transcription
fun Profile.selection(role: Service): String = with(settings.voice) {
    when (role) {
        Service.Chat, Service.Responses -> model
        Service.Transcription, Service.ChatAudio -> if (stt.isEmpty()) "" else sttModel.ifEmpty { if (defaultStt) "Server default" else "" }
        Service.Speech -> if (tts.isEmpty()) "" else ttsModel.ifEmpty { if (defaultSpeech) "Server default" else "" }
        Service.Realtime -> if (realtime.isEmpty()) "" else realtimeModel
        else -> ""
    }
}
fun Profile.mainRoles() = listOf(protocol.service, settings.voice.transcriptionRole(), Service.Speech, Service.Realtime)
fun Profile.checkRoles() = listOf(Service.Models) + mainRoles().filter { selection(it).isNotBlank() }

/** Staged voice edits survive rotation and a detour to add a separate provider. */
class VoiceForm(val owner: String, value: VoiceSettings, model: String, localTest: Boolean) {
    val settings = mutableStateOf(value)
    val chatModel = mutableStateOf(model)
    val service = mutableStateOf<Service?>(null)
    val listening = mutableStateOf(localTest)
}
