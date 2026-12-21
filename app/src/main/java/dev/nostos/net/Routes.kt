package dev.nostos.net

import dev.nostos.core.*
import okhttp3.HttpUrl
import java.security.MessageDigest
import org.json.JSONArray

data class ResolvedRoute(val scope: Destination, val url: HttpUrl, val credential: String) {
    fun address(socket: Boolean) = if (socket) url.toString().replaceFirst("http", "ws") else url.toString()
}

fun Profile.resolve(service: Service): ResolvedRoute {
    val role = if (service == Service.ChatAudio) Service.Chat else service
    requireSafe(role in routes, "Unknown request type.")
    val override = settings.overrides[role]
    if (override == null) {
        val dest = Destination.parse(base, trusted)
        return ResolvedRoute(dest, dest.route(role.route), credential)
    }
    val input = override.url.trim()
    val address = when {
        input.startsWith("/") && !input.startsWith("//") ->
            Destination.parse(base, trusted).url.newBuilder().encodedPath("/").build().toString().dropLast(1) + input
        role == Service.Realtime && input.startsWith("wss://") -> "https://" + input.removePrefix("wss://")
        role == Service.Realtime && input.startsWith("ws://") -> "http://" + input.removePrefix("ws://")
        else -> input
    }
    val dest = Destination.parse(address, override.trusted)
    return ResolvedRoute(dest, dest.url, override.credential)
}

/** Change any aspect of the request and old evidence no longer describes it. */
fun Profile.binding(service: Service, voice: VoiceSettings = settings.voice): String {
    val route = resolve(service)
    val options = when (service) {
        Service.Chat, Service.Responses -> listOf(model, stream, usage, settings.templateOptions)
        Service.Transcription, Service.ChatAudio -> listOf(voice.sttModel, voice.chatAudio, voice.defaultStt)
        Service.Speech -> buildList<Any> {
            addAll(listOf(voice.ttsModel, voice.ttsVoice, voice.rawPcm, voice.streamSpeech, voice.defaultSpeech))
            if (splitsSpeech(voice)) add("split")
        }
        Service.Realtime -> buildList<Any> {
            addAll(listOf(voice.realtimeModel, voice.realtimeVoice, voice.transcription, acceptsMissingLimit(voice)))
            if (cancelsWithoutTrim(voice)) add("cancelOnly")
        }
        else -> listOf(gatewayCatalogs)
    }
    val bytes = JSONArray(listOf(id, service.name, route.url.toString(), route.credential, route.scope.plain,
        if (service == Service.Speech && voice.streamSpeech) base else "", JSONArray(options))).toString().toByteArray()
    return MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}

fun Profile.currentChecks(peers: List<Profile>): List<Check> = settings.checks.filter { check ->
    val v = settings.voice
    val p = provider(check.service, peers)
    p != null && runCatching { p.binding(check.service, v) == check.binding }.getOrDefault(false)
}

fun Profile.provider(service: Service, peers: List<Profile>): Profile? {
    val v = settings.voice
    val ref = when (service) {
        Service.Transcription, Service.ChatAudio -> v.stt
        Service.Speech -> v.tts
        Service.Realtime -> v.realtime
        else -> id
    }
    return if (ref == id) this else peers.firstOrNull { it.id == ref }
}

/** Same approved API prefix is one destination. Full overrides are independent trust boundaries. */
fun Profile.destinationId(service: Service): String {
    val route = resolve(service)
    val value = JSONArray(listOf(id, route.scope.base, route.credential)).toString()
    return MessageDigest.getInstance("SHA-256").digest(value.toByteArray()).joinToString("") { "%02x".format(it) }
}

/** An exception granted to one server cannot follow a model onto a new WebSocket route. */
fun Profile.realtimeScope(voice: VoiceSettings): String {
    if (voice.realtime != id || !voice.realtimeModel.trim().validId()) return ""
    val url = runCatching { resolve(Service.Realtime).url.toString() }.getOrNull() ?: return ""
    val value = JSONArray(listOf(id, url, voice.realtimeModel.trim())).toString()
    return MessageDigest.getInstance("SHA-256").digest(value.toByteArray()).joinToString("") { "%02x".format(it) }
}

fun Profile.acceptsMissingLimit(voice: VoiceSettings): Boolean =
    voice.unconfirmedLimitScope.isNotEmpty() && voice.unconfirmedLimitScope == realtimeScope(voice)

fun Profile.cancelsWithoutTrim(voice: VoiceSettings): Boolean =
    voice.cancelOnlyScope.isNotEmpty() && voice.cancelOnlyScope == realtimeScope(voice)

/** A different endpoint or speaker may have its own per-request charges. */
fun Profile.speechScope(voice: VoiceSettings): String {
    if (voice.tts != id || !voice.hasSpeechModel || voice.streamSpeech) return ""
    val route = runCatching { resolve(Service.Speech) }.getOrNull() ?: return ""
    val value = JSONArray(listOf(id, route.url.toString(), route.credential, voice.ttsModel.trim(),
        voice.ttsVoice.trim(), voice.defaultSpeech, voice.rawPcm)).toString()
    return MessageDigest.getInstance("SHA-256").digest(value.toByteArray()).joinToString("") { "%02x".format(it) }
}

fun Profile.splitsSpeech(voice: VoiceSettings): Boolean =
    voice.splitSpeechScope.isNotEmpty() && voice.splitSpeechScope == speechScope(voice)

fun VoiceSettings.validate() {
    requireSafe(listOf(sttModel, ttsModel, realtimeModel, transcription).all { it.isEmpty() || it.validId() },
        "Check each model ID and remove extra spaces.")
    requireSafe(listOf(ttsVoice, realtimeVoice).all { it.isEmpty() || it.validId(120) }, "Check the voice ID.")
    requireSafe(pauseMs in 200..2000 && vadThreshold in 80..8000, "Check the listening threshold and pause.")
}
