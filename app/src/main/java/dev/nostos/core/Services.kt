package dev.nostos.core

import org.json.JSONArray
import org.json.JSONObject

/** Routes relative to a single, user-approved API prefix. Never follow URLs in a catalog. */
enum class Service(val label: String, val route: String) {
    Models("Model discovery", "models"),
    Chat("Chat Completions", "chat/completions"),
    Responses("Responses", "responses"),
    Transcription("Transcription", "audio/transcriptions"),
    Speech("Speech", "audio/speech"),
    Realtime("Realtime", "realtime"),
    ChatAudio("Chat audio", "chat/completions"),
    Other("Other", "");

    companion object {
        fun fromToken(raw: String): Service? = when (raw.lowercase().trim().trim('/')
            .removePrefix("v1/").replace('-', '_').replace(' ', '_')) {
            "chat", "chat/completions", "chat_completion", "chat_completions", "text_generation", "llm", "chat_model" -> Chat
            "responses", "response", "text_generation_responses" -> Responses
            "audio/transcriptions", "transcription", "transcriptions", "transcribe", "asr", "stt",
            "audio_transcription", "transcription_model", "speech_to_text", "automatic_speech_recognition" -> Transcription
            "audio/speech", "speech", "tts", "audio_speech", "text_to_speech", "speech_synthesis", "speech_model" -> Speech
            "realtime", "real_time", "speech_to_speech" -> Realtime
            "input_audio", "chat_audio" -> ChatAudio
            "embedding", "embeddings", "rerank", "reranker", "images/generations", "image_generation",
            "text_to_image", "moderation", "moderations" -> Other
            else -> null
        }

        fun advertised(model: JSONObject): Set<Service> = buildSet {
            for (field in listOf("task", "type", "mode", "pipeline_tag", "model_type", "endpoint", "service",
                "endpoints", "supported_endpoints", "tasks", "capabilities", "services", "supported_tasks")) {
                when (val value = model.opt(field)) {
                    is String -> fromToken(value)?.let(::add)
                    is JSONArray -> value.strings().mapNotNullTo(this) { fromToken(it) }
                    is JSONObject -> value.keys().asSequence().filter { value.flag(it) == true }
                        .mapNotNullTo(this) { fromToken(it) }
                }
            }
            model.optJSONObject("gateway")?.optJSONArray("endpoints").strings().mapNotNullTo(this) { fromToken(it) }
            val capabilities = model.optJSONObject("capabilities")
            val architecture = model.optJSONObject("architecture")
            fun modalities(side: String) = (model.optJSONArray("${side}_modalities") ?: model.optJSONArray(side)
                ?: architecture?.optJSONArray("${side}_modalities") ?: capabilities?.optJSONArray("${side}_modalities"))
                .strings().map { it.lowercase() }.toSet()
            val input = modalities("input")
            val output = modalities("output")
            if (input == setOf("audio") && output == setOf("text")) add(Transcription)
            if (input == setOf("text") && output == setOf("audio")) add(Speech)
            // Audio in a chat payload doesn't imply a dedicated transcription or speech route.
            if ((isEmpty() || Chat in this || Responses in this) &&
                (capabilities?.flag("audio") == true || "audio" in input && "text" in input)) add(ChatAudio)
        }

        private val separator = Regex("[^a-z0-9]+")
        fun hint(id: String): Service? {
            val tokens = id.lowercase().split(separator)
            return when {
                "realtime" in tokens -> Realtime
                tokens.any { it in listOf("transcribe", "whisper", "stt", "asr", "transcription") } -> Transcription
                tokens.any { it in listOf("tts", "speech") } -> Speech
                tokens.any { it in listOf("embed", "embedding", "embeddings", "rerank", "reranker") } -> Other
                "audio" in tokens -> ChatAudio
                else -> null
            }
        }
    }
}

val Protocol.service get() = if (this == Protocol.Chat) Service.Chat else Service.Responses
fun JSONArray?.services() = strings().mapNotNull { name -> Service.entries.find { it.name == name } }.toSet()
fun Iterable<Service>.names() = JSONArray(map { it.name })
fun String.validId(limit: Int = 384) = length in 1..limit && isNotBlank() && trim() == this &&
    none { it.isISOControl() || it.code in 0x202a..0x202e || it.code in 0x2066..0x2069 }

data class VoiceId(val id: String, val service: Service, val model: String = "", val used: Boolean = false) {
    fun json() = obj("id" to id, "service" to service.name, "model" to model, "used" to used)
}

/** Display-only metadata. Stream aliases and a backend name are hints, never automatic request IDs. */
data class GatewayHints(
    val preferred: String = "",
    val transcriptionBackend: String = "",
    val transcriptionReady: Boolean? = null,
    val speechAvailable: Boolean? = null,
    val defaultSpeech: String = "",
    val defaultVoice: String = "",
    val streamIds: List<String> = emptyList(),
    val catalogIds: List<String> = emptyList(),
) {
    fun json() = obj("preferred" to preferred, "backend" to transcriptionBackend, "ready" to transcriptionReady,
        "available" to speechAvailable, "speech" to defaultSpeech, "voice" to defaultVoice,
        "streamIds" to JSONArray(streamIds), "catalogIds" to JSONArray(catalogIds))

    fun candidates(service: Service) = when (service) {
        Service.Speech -> catalogIds + streamIds
        Service.Transcription -> listOfNotNull(transcriptionBackend.takeIf { it.isNotEmpty() })
        else -> emptyList()
    }

    companion object {
        fun read(j: JSONObject) = GatewayHints(j.str("preferred"), j.str("backend"), j.flag("ready"),
            j.flag("available"), j.str("speech"), j.str("voice"), j.optJSONArray("streamIds").strings(),
            j.optJSONArray("catalogIds").strings())
    }
}

data class Directory(
    val reported: Set<Service> = emptySet(),
    val used: Set<Service> = emptySet(),
    val voices: List<VoiceId> = emptyList(),
    val checked: Boolean = false,
    val gateway: GatewayHints? = null,
) {
    val voiceCount get() = voices.distinctBy { it.id }.size
    fun json() = obj("reported" to reported.names(), "used" to used.names(),
        "voices" to JSONArray(voices.map(VoiceId::json)), "checked" to checked, "gateway" to gateway?.json())
    companion object {
        fun read(j: JSONObject) = Directory(j.optJSONArray("reported").services(),
            j.optJSONArray("used").services(), j.optJSONArray("voices").objects().map {
                VoiceId(it.str("id"), it.enum("service", Service.Speech), it.str("model"), it.optBoolean("used"))
            }, j.optBoolean("checked"), j.optJSONObject("gateway")?.let(GatewayHints::read))
    }
}

enum class Evidence(val label: String) {
    Used("Used here"), Reported("Reported"), Alternate("Alternate profile"),
    Hint("Name only"), Configured("Configured"), Unknown("Unclassified")
}

fun ModelInfo.evidence(service: Service): Evidence = when {
    service.label in observed -> Evidence.Used
    service in services -> Evidence.Reported
    service == Service.ChatAudio && "audio" in alternate -> Evidence.Alternate
    services.isEmpty() && observed.isEmpty() && Service.hint(id) == service -> Evidence.Hint
    else -> Evidence.Unknown
}

fun ModelInfo.matches(service: Service): Boolean {
    if (evidence(service) != Evidence.Unknown) return true
    if (service != Service.Chat && service != Service.Responses) return false
    // Many compatible servers only return IDs. Keep those directly available for text.
    if (listOf(Service.Chat, Service.Responses, Service.ChatAudio).any { it in services || it.label in observed }) return true
    return services.isEmpty() && observed.isEmpty() && Service.hint(id).let { it == null || it == Service.ChatAudio }
}

fun Profile.voicesFor(service: Service, model: String): List<VoiceId> = directory.voices
    .filter { it.service == service && (it.model == model || !it.used && it.model.isEmpty()) }
    .sortedByDescending { it.used }.distinctBy { it.id }

fun Profile.used(service: Service) = service in directory.used || catalog.any { service.label in it.observed }

fun Profile.recordUse(model: String, service: Service, voice: String = "", details: Set<String> = emptySet()): Profile {
    val previous = info(model)
    val item = previous.copy(observed = previous.observed + service.label + details)
    val updated = when {
        !model.validId() -> catalog
        previous in catalog -> catalog.map { if (it.id == model) item else it }
        catalog.size < 2000 -> catalog + item
        else -> catalog
    }
    val voices = if (voice.validId(120)) (listOf(VoiceId(voice, service, model, true)) +
        directory.voices.filterNot { it.id == voice && it.service == service && it.model == model }).take(512)
        else directory.voices
    return copy(catalog = updated, directory = directory.copy(used = directory.used + service, voices = voices))
}

/** Keep locally demonstrated uses when the server omits them, including previews completed during a refresh. */
fun Profile.retainUsage(previous: Profile): Profile {
    if (id != previous.id || base != previous.base || credential != previous.credential || trusted != previous.trusted ||
        settings.overrides != previous.settings.overrides) return this
    val items = catalog.associateByTo(linkedMapOf()) { it.id }
    for (old in previous.catalog) if (old.observed.isNotEmpty()) {
        val item = items[old.id] ?: ModelInfo(old.id)
        items[old.id] = item.copy(observed = item.observed + old.observed)
    }
    val voices = (previous.directory.voices.filter { it.used } + directory.voices)
        .distinctBy { Triple(it.id, it.service, it.model) }.take(512)
    return copy(catalog = items.values.toList(),
        directory = directory.copy(used = previous.directory.used + directory.used, voices = voices))
}

/** Suggestions only populate the editable form. Saving is always a deliberate action. */
fun Profile.suggestion(service: Service): String {
    val used = catalog.filter { it.evidence(service) == Evidence.Used }
    // With other documented speech choices, let the user choose before making a first request.
    if (used.isEmpty() && service == Service.Speech && directory.gateway?.candidates(service)?.isNotEmpty() == true) return ""
    val choices = used.ifEmpty { catalog.filter { it.evidence(service) == Evidence.Reported } }
    return (choices.singleOrNull { it.preferred } ?: choices.singleOrNull())?.id.orEmpty()
}

fun VoiceSettings.suggest(profile: Profile, replace: Boolean = false): VoiceSettings {
    var form = this
    val changeTurns = replace && mode == VoiceMode.Turns
    if (stt.isEmpty() || changeTurns && stt != profile.id) {
        val service = if (chatAudio) Service.ChatAudio else Service.Transcription
        form = form.selectTranscription(profile.id).copy(sttModel = profile.suggestion(service))
    }
    if (tts.isEmpty() || changeTurns && tts != profile.id) {
        form = form.selectSpeech(profile.id).copy(ttsModel = profile.suggestion(Service.Speech))
    }
    if (realtime.isEmpty() || replace && mode == VoiceMode.Realtime && realtime != profile.id) {
        form = form.selectRealtime(profile.id).copy(realtimeModel = profile.suggestion(Service.Realtime))
    }
    return form
}
