package dev.nostos.core

import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

fun uid(): String = UUID.randomUUID().toString()
fun now(): Long = System.currentTimeMillis()
fun obj(vararg entries: Pair<String, Any?>): JSONObject = JSONObject().apply {
    for ((key, value) in entries) if (value != null) put(key, value)
}
fun JSONArray?.objects(): List<JSONObject> = if (this == null) emptyList() else
    (0 until length()).mapNotNull { optJSONObject(it) }
fun JSONArray?.strings(): List<String> = if (this == null) emptyList() else
    (0 until length()).mapNotNull { opt(it) as? String }
fun JSONObject.str(key: String, default: String = ""): String = (opt(key) as? String) ?: default
fun JSONObject.number(key: String): Int? = (opt(key) as? Number)?.toInt()
fun JSONObject.flag(key: String): Boolean? = opt(key) as? Boolean
inline fun <reified T : Enum<T>> JSONObject.enum(key: String, fallback: T): T =
    enumValues<T>().firstOrNull { it.name == str(key) } ?: fallback

enum class Protocol(val label: String) { Chat("Chat Completions"), Responses("Responses") }
enum class Permission(val label: String) { Off("Off"), Ask("Ask each time"), Allow("Always allow") }
enum class Appearance(val label: String) { System("System"), Light("Light"), Dark("Dark") }
enum class VoiceMode(val label: String) { Turns("Turn-based"), Realtime("Realtime") }
enum class Status { Writing, Complete, Stopped, Failed, Interrupted, Playing }
enum class Role { User, Assistant }
enum class Kind { Image, Text, Pdf }

internal fun modelCount(count: Int) = if (count == 1) "1 model" else "$count models"
internal fun tokenCount(count: Int) = if (count == 1) "1 token" else "$count tokens"

data class ModelInfo(
    val id: String,
    val context: Int? = null,
    val image: Boolean? = null,
    val audio: Boolean? = null,
    val reasoning: Boolean? = null,
    val tools: Boolean? = null,
    val loaded: Boolean? = null,
    val serverTools: List<String> = emptyList(),
    val alternate: List<String> = emptyList(),
    val observed: Set<String> = emptySet(),
    val services: Set<Service> = emptySet(),
    val efforts: List<String> = emptyList(),
    val preferred: Boolean = false,
) {
    fun json() = obj("id" to id, "context" to context, "image" to image, "audio" to audio,
        "reasoning" to reasoning, "tools" to tools, "loaded" to loaded,
        "server" to JSONArray(serverTools), "alternate" to JSONArray(alternate),
        "observed" to JSONArray(observed), "services" to services.names(),
        "efforts" to JSONArray(efforts), "preferred" to preferred)
    companion object {
        fun read(j: JSONObject) = ModelInfo(j.str("id"), j.number("context"), j.flag("image"),
            j.flag("audio"), j.flag("reasoning"), j.flag("tools"), j.flag("loaded"),
            j.optJSONArray("server").strings(), j.optJSONArray("alternate").strings(),
            j.optJSONArray("observed").strings().toSet(), j.optJSONArray("services").services(),
            j.optJSONArray("efforts").strings(), j.optBoolean("preferred"))

        fun discover(j: JSONObject): ModelInfo {
            val capabilities = j.optJSONObject("capabilities") ?: JSONObject()
            val input = j.optJSONArray("input_modalities") ?: j.optJSONArray("input")
            val advertised = j.optJSONArray("tools")
            val serverTools = (advertised.strings() + advertised.objects().map {
                it.str("name", it.str("type"))
            }).filter { it.validId(120) }.take(32)
            val efforts = (j.optJSONArray("reasoning_efforts") ?: j.optJSONArray("supported_reasoning_efforts")
                ?: j.optJSONArray("thinking_levels") ?: capabilities.optJSONArray("reasoning_efforts")
                ?: capabilities.optJSONArray("thinking_levels") ?: j.optJSONObject("reasoning")?.optJSONArray("efforts"))
                .strings().filter { it in listOf("none", "minimal", "low", "medium", "high", "xhigh", "max") }.distinct()
            return ModelInfo(
                id = j.str("id"),
                context = j.number("context_window") ?: j.number("context_length") ?: j.number("context_tokens"),
                image = capabilities.flag("vision") ?: input?.strings()?.contains("image"),
                audio = capabilities.flag("audio") ?: input?.strings()?.contains("audio"),
                reasoning = j.flag("reasoning") ?: capabilities.flag("reasoning"),
                tools = capabilities.flag("tools") ?: capabilities.flag("function_calling"),
                loaded = j.optJSONObject("gateway")?.flag("loaded"),
                serverTools = serverTools,
                alternate = j.optJSONArray("fast_input_modalities").strings().filter { it in listOf("text", "audio", "image") && it !in input.strings() }.distinct(),
                services = Service.advertised(j),
                efforts = if (j.flag("reasoning") == false || capabilities.flag("reasoning") == false) emptyList() else efforts,
                preferred = j.flag("preferred") ?: j.optJSONObject("gateway")?.flag("preferred") ?: false
            )
        }
    }
}

data class Profile(
    val id: String = uid(),
    val name: String = "",
    val base: String = "",
    val trusted: Boolean = false,
    val protocol: Protocol = Protocol.Chat,
    val model: String = "",
    val catalog: List<ModelInfo> = emptyList(),
    val credential: String = "",
    val stream: Boolean = true,
    val usage: Boolean = true,
    val directory: Directory = Directory(),
    val gatewayCatalogs: Boolean = false,
    val settings: ProfileSettings = ProfileSettings(),
) {
    /** Never offer a previous destination's catalog or model when editing the server. */
    fun withAddress(address: String) = copy(base = address, trusted = false, catalog = emptyList(), directory = Directory(), credential = "", gatewayCatalogs = false,
        settings = ProfileSettings(), model = if (base.trim().trimEnd('/') == address.trim().trimEnd('/')) model else "")
    fun info(id: String = model): ModelInfo = catalog.find { it.id == id } ?: ModelInfo(id)
    fun json() = obj("id" to id, "name" to name, "base" to base, "trusted" to trusted,
        "protocol" to protocol.name, "model" to model, "catalog" to JSONArray(catalog.map { it.json() }),
        "credential" to credential, "stream" to stream, "usage" to usage, "directory" to directory.json(),
        "gatewayCatalogs" to gatewayCatalogs, "settings" to settings.json())
    companion object {
        fun read(j: JSONObject) = Profile(j.str("id"), j.str("name"), j.str("base"), j.optBoolean("trusted"),
            j.enum("protocol", Protocol.Chat), j.str("model"), j.optJSONArray("catalog").objects().map(ModelInfo::read),
            j.str("credential"), j.optBoolean("stream", true), j.optBoolean("usage", true),
            j.optJSONObject("directory")?.let(Directory::read) ?: Directory(), j.optBoolean("gatewayCatalogs"),
            j.optJSONObject("settings")?.let(ProfileSettings::read) ?: ProfileSettings())
    }
}

/** Every device tool is separately opt-in. */
data class DeviceAccess(
    val pages: Boolean = false,
    val wikipedia: Boolean = false,
    val search: Boolean = false,
    val clock: Boolean = false,
) {
    val count get() = listOf(pages, wikipedia, search, clock).count { it }
    fun json() = obj("pages" to pages, "wikipedia" to wikipedia, "search" to search, "clock" to clock)
    companion object {
        fun read(j: JSONObject?) = DeviceAccess(j?.flag("pages") == true, j?.flag("wikipedia") == true,
            j?.flag("search") == true, j?.flag("clock") == true)
    }
}

data class Controls(
    val instructions: String = "",
    val temperature: Double? = null,
    val maxOutput: Int? = null,
    val effort: String = "",
    val summary: Boolean = false,
    val schema: String = "",
    val thinking: Boolean? = null,
    val calculator: Permission = Permission.Ask,
    val remoteTools: Set<String> = emptySet(),
    val panel: Permission = Permission.Allow,
    val device: DeviceAccess = DeviceAccess(),
    val assistant: Set<Ability> = emptySet(),
) {
    fun json() = obj("instructions" to instructions, "temperature" to temperature, "max" to maxOutput,
        "effort" to effort, "summary" to summary, "schema" to schema, "thinking" to thinking,
        "calculator" to calculator.name, "remote" to JSONArray(remoteTools), "panel" to panel.name,
        "device" to device.json(), "assistant" to assistant.ids())
    companion object {
        fun read(j: JSONObject) = Controls(j.str("instructions"), (j.opt("temperature") as? Number)?.toDouble(),
            j.number("max"), j.str("effort"), j.optBoolean("summary"), j.str("schema"), j.flag("thinking"),
            j.enum("calculator", Permission.Ask), j.optJSONArray("remote").strings().toSet(), j.enum("panel", Permission.Allow),
            DeviceAccess.read(j.optJSONObject("device")), Ability.read(j.optJSONArray("assistant")))
    }
}

data class Attachment(val kind: Kind, val name: String, val mime: String, val data: String) {
    fun json() = obj("kind" to kind.name, "name" to name, "mime" to mime, "data" to data)
    companion object {
        fun read(j: JSONObject) = Attachment(j.enum("kind", Kind.Text), j.str("name"), j.str("mime"), j.str("data"))
    }
}
data class Usage(val input: Int? = null, val output: Int? = null, val cached: Int? = null, val reasoning: Int? = null) {
    fun json() = obj("input" to input, "output" to output, "cached" to cached, "reasoning" to reasoning)
    operator fun plus(other: Usage) = Usage(add(input, other.input), add(output, other.output),
        add(cached, other.cached), add(reasoning, other.reasoning))
    private fun add(a: Int?, b: Int?): Int? = if (a == null) b else a + (b ?: 0)
    companion object {
        fun read(j: JSONObject) = Usage(j.number("input"), j.number("output"), j.number("cached"), j.number("reasoning"))
        fun fromApi(j: JSONObject) = Usage(
            j.number("prompt_tokens") ?: j.number("input_tokens"),
            j.number("completion_tokens") ?: j.number("output_tokens"),
            (j.optJSONObject("prompt_tokens_details") ?: j.optJSONObject("input_tokens_details"))?.number("cached_tokens"),
            (j.optJSONObject("completion_tokens_details") ?: j.optJSONObject("output_tokens_details"))?.number("reasoning_tokens")
        )
    }
}

data class ToolCard(
    val id: String, val name: String, val arguments: String, val result: String = "",
    val stage: String = "Requested", val server: Boolean = false, val round: Int = 0, val offset: Int = 0,
) {
    /** Private readings leave the phone once. Do not persist or replay raw tool results. */
    fun forHistory() = when {
        stage != "Completed" -> this
        name == Ability.Location.tool -> copy(result = """{"shared":"Approximate position provided for that request only"}""")
        name == Ability.Agenda.tool -> copy(result = """{"shared":"Agenda provided for that request only"}""")
        else -> this
    }

    fun json() = obj("id" to id, "name" to name, "arguments" to arguments, "result" to forHistory().result,
        "stage" to stage, "server" to server, "round" to round, "offset" to offset)
    companion object {
        fun read(j: JSONObject) = ToolCard(j.str("id"), j.str("name"), j.str("arguments"),
            j.str("result"), j.str("stage"), j.optBoolean("server"), j.optInt("round"), j.optInt("offset"))
    }
}

data class Message(
    val id: String = uid(),
    val role: Role,
    val text: String = "",
    val at: Long = now(),
    val status: Status = Status.Complete,
    val note: String = "",
    val summary: String = "",
    val usage: Usage = Usage(),
    val cards: List<ToolCard> = emptyList(),
    val file: Attachment? = null,
    val voice: Boolean = false,
    val turnId: String = uid(),
    val firstTokenMs: Long? = null,
    // Set only for the initial request. Never serialized into a replayable history.
    val choice: String = "",
    val model: String = "",
) {
    fun json() = obj("id" to id, "role" to role.name, "text" to text, "at" to at,
        "status" to status.name, "note" to note, "summary" to summary, "usage" to usage.json(),
        "cards" to JSONArray(cards.map { it.json() }), "file" to file?.json(), "voice" to voice,
        "turnId" to turnId, "ttft" to firstTokenMs, "model" to model)
    companion object {
        fun read(j: JSONObject) = Message(j.str("id"), j.enum("role", Role.User), j.str("text"),
            j.optLong("at"), j.enum("status", Status.Complete), j.str("note"), j.str("summary"),
            j.optJSONObject("usage")?.let(Usage::read) ?: Usage(),
            j.optJSONArray("cards").objects().map(ToolCard::read), j.optJSONObject("file")?.let(Attachment::read),
            j.optBoolean("voice"), j.str("turnId", j.str("id")), j.number("ttft")?.toLong(), model = j.str("model"))
    }
}

data class Chat(
    val id: String = uid(),
    val profileId: String,
    val model: String,
    val title: String = "New conversation",
    val updated: Long = now(),
    val pinned: Boolean = false,
    val archived: Boolean = false,
    val controls: Controls = Controls(),
    val draft: String = "",
    val attachment: Attachment? = null,
    val parent: String = "",
    val realtime: Boolean = false,
    val retryTurn: String = "",
    val panel: PanelState? = null,
    val temporary: Boolean = false,
    val sourceProfile: String = "",
)

/** A wake-up request is an explicit opt-in for one model at one saved endpoint. */
data class PrewarmTarget(val profileId: String, val model: String)

enum class ListeningPreset(val pauseMs: Int) {
    Quick(440), Balanced(960), Relaxed(1200);

    companion object {
        const val THRESHOLD = 700
        // Builds before configurable pauses used 36 quiet frames. Keep the
        // original timing on upgrade, even if the named preset has since moved.
        fun savedPause(j: JSONObject) = j.optInt("pauseMs", 720).coerceIn(200, 2000)
        fun savedName(j: JSONObject): String {
            if (j.optInt("threshold", THRESHOLD) != THRESHOLD || j.str("listeningPreset") == "Custom") return "Custom"
            return entries.firstOrNull { it.pauseMs == savedPause(j) }?.name ?: "Custom"
        }
    }
}

data class VoiceSettings(
    val mode: VoiceMode = VoiceMode.Turns,
    val realtime: String = "", val realtimeModel: String = "", val realtimeVoice: String = "",
    val stt: String = "", val sttModel: String = "",
    val tts: String = "", val ttsModel: String = "", val ttsVoice: String = "",
    val handsFree: Boolean = true, val vadThreshold: Int = ListeningPreset.THRESHOLD, val transcription: String = "",
    val rawPcm: Boolean = false, val chatAudio: Boolean = false, val defaultSpeech: Boolean = false,
    val reviewTranscript: Boolean = false,
    val prewarm: Set<PrewarmTarget> = emptySet(),
    val voiceInterruptions: Boolean = false, val streamSpeech: Boolean = false,
    val pauseMs: Int = ListeningPreset.Balanced.pauseMs, val unconfirmedLimitScope: String = "",
    val serverDictation: Boolean = false, val showTranscript: Boolean = false,
    val listeningPreset: String = ListeningPreset.Balanced.name, val defaultStt: Boolean = false,
    val cancelOnlyScope: String = "", val splitSpeechScope: String = "",
    val briefReplies: Boolean = true,
) {
    fun prewarms(chat: Chat) = mode == VoiceMode.Turns && !chat.realtime &&
        PrewarmTarget(chat.profileId, chat.model) in prewarm

    fun withPrewarm(chat: Chat, enabled: Boolean): VoiceSettings {
        val target = PrewarmTarget(chat.profileId, chat.model)
        return copy(prewarm = if (enabled) prewarm + target else prewarm - target)
    }

    val hasTranscription get() = sttModel.isNotBlank() || (!chatAudio && defaultStt)
    val hasSpeechModel get() = ttsModel.isNotBlank() || defaultSpeech

    fun withPreset(preset: ListeningPreset) = copy(listeningPreset = preset.name, pauseMs = preset.pauseMs,
        vadThreshold = ListeningPreset.THRESHOLD)

    /** A provider change requires an explicit choice of its model and voice. */
    fun selectTranscription(id: String) = if (stt == id) this else copy(stt = id, sttModel = "", defaultStt = false)
    fun selectSpeech(id: String) = if (tts == id) this else copy(tts = id, ttsModel = "",
        ttsVoice = "", defaultSpeech = false, rawPcm = false, streamSpeech = false, splitSpeechScope = "")
    fun selectRealtime(id: String) = if (realtime == id) this else copy(realtime = id,
        realtimeModel = "", realtimeVoice = "", transcription = "", unconfirmedLimitScope = "", cancelOnlyScope = "")

    fun json() = obj("mode" to mode.name, "realtime" to realtime, "model" to realtimeModel,
        "voice" to realtimeVoice, "stt" to stt, "sttModel" to sttModel, "tts" to tts,
        "ttsModel" to ttsModel, "ttsVoice" to ttsVoice, "listenOnOpen" to handsFree,
        "voiceInterruptions" to voiceInterruptions, "streamSpeech" to streamSpeech,
        "pauseMs" to pauseMs, "unconfirmedLimitScope" to unconfirmedLimitScope, "serverDictation" to serverDictation,
        "cancelOnlyScope" to cancelOnlyScope, "splitSpeechScope" to splitSpeechScope,
        "briefReplies" to briefReplies,
        "showTranscript" to showTranscript, "listeningPreset" to listeningPreset, "defaultStt" to defaultStt,
        "threshold" to vadThreshold, "transcription" to transcription, "rawPcm" to rawPcm, "chatAudio" to chatAudio, "defaultSpeech" to defaultSpeech,
        "reviewTranscript" to reviewTranscript,
        "prewarm" to JSONArray(prewarm.map { obj("profile" to it.profileId, "model" to it.model) }))
    companion object {
        fun read(j: JSONObject) = VoiceSettings(j.enum("mode", VoiceMode.Turns), j.str("realtime"),
            j.str("model"), j.str("voice"), j.str("stt"), j.str("sttModel"), j.str("tts"),
            j.str("ttsModel"), j.str("ttsVoice"), j.optBoolean("listenOnOpen", true), j.optInt("threshold", ListeningPreset.THRESHOLD),
            j.str("transcription"), j.optBoolean("rawPcm"), j.optBoolean("chatAudio"), j.optBoolean("defaultSpeech"),
            j.optBoolean("reviewTranscript"), j.optJSONArray("prewarm").objects()
                .map { PrewarmTarget(it.str("profile"), it.str("model")) }
                .filter { it.profileId.isNotBlank() && it.model.isNotBlank() }.toSet(),
            j.optBoolean("voiceInterruptions"), j.optBoolean("streamSpeech"),
            ListeningPreset.savedPause(j), j.str("unconfirmedLimitScope"),
            j.optBoolean("serverDictation"), j.optBoolean("showTranscript"),
            ListeningPreset.savedName(j),
            j.optBoolean("defaultStt", j.str("stt").isNotEmpty() && j.str("sttModel").isBlank() && !j.optBoolean("chatAudio")),
            j.str("cancelOnlyScope"), j.str("splitSpeechScope"), j.optBoolean("briefReplies", true))
    }
}

data class Preferences(
    val welcomeDone: Boolean = false, val appearance: Appearance = Appearance.System,
    val dynamic: Boolean = false, val selected: String = "", val lastChat: String = "",
    val voice: VoiceSettings = VoiceSettings(), val defaultCalc: Permission = Permission.Ask,
    val hidePreviews: Boolean = true, val enterToSend: Boolean = false,
    val mcp: McpConnection? = null, val defaultPanel: Permission = Permission.Allow, val hideHosts: Boolean = false,
    val defaultDevice: DeviceAccess = DeviceAccess(),
    val audioLimitMiB: Int = 256,
    val temporaryByDefault: Boolean = false,
) {
    fun json() = obj("welcome" to welcomeDone, "appearance" to appearance.name, "dynamic" to dynamic,
        "selected" to selected, "last" to lastChat, "voice" to voice.json(), "calculator" to defaultCalc.name,
        "hide" to hidePreviews, "enter" to enterToSend, "mcp" to mcp?.json(), "panel" to defaultPanel.name, "hideHosts" to hideHosts,
        "device" to defaultDevice.json(), "audioLimit" to audioLimitMiB, "temporary" to temporaryByDefault)
    companion object {
        fun read(j: JSONObject) = Preferences(j.optBoolean("welcome"), j.enum("appearance", Appearance.System),
            j.optBoolean("dynamic"), j.str("selected"), j.str("last"),
            j.optJSONObject("voice")?.let(VoiceSettings::read) ?: VoiceSettings(),
            j.enum("calculator", Permission.Ask), j.optBoolean("hide", true), j.optBoolean("enter"),
            j.optJSONObject("mcp")?.let(McpConnection::read), j.enum("panel", Permission.Allow), j.optBoolean("hideHosts"),
            DeviceAccess.read(j.optJSONObject("device")), j.optInt("audioLimit", 256).coerceIn(0, 8192),
            j.optBoolean("temporary"))
    }
}

data class McpConnection(
    val url: String, val trusted: Boolean, val credential: String, val tools: List<ExternalTool>,
    val label: String = ""
) {
    fun json() = obj("url" to url, "trusted" to trusted, "credential" to credential, "tools" to JSONArray(tools.map { it.json() }), "label" to label)
    companion object {
        fun read(j: JSONObject) = McpConnection(j.str("url"), j.optBoolean("trusted"), j.str("credential"),
            j.optJSONArray("tools").objects().map(ExternalTool::read), j.str("label"))
    }
}

data class ExternalTool(val name: String, val description: String, val schema: String, val identity: String = uid()) {
    fun json() = obj("name" to name, "description" to description, "schema" to schema, "identity" to identity)
    companion object {
        fun read(j: JSONObject) = ExternalTool(j.str("name"), j.str("description"), j.str("schema"), j.str("identity"))
    }
}
