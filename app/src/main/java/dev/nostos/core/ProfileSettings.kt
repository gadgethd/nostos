package dev.nostos.core

import org.json.JSONArray
import org.json.JSONObject

/** The credential is a vault reference bound to the exact override, never inherited. */
data class RouteOverride(val url: String, val trusted: Boolean = false, val credential: String = "") {
    fun json() = obj("url" to url, "trusted" to trusted, "credential" to credential)
    companion object {
        fun read(j: JSONObject) = RouteOverride(j.str("url"), j.optBoolean("trusted"), j.str("credential"))
    }
}

val routes = listOf(Service.Models, Service.Chat, Service.Responses, Service.Transcription, Service.Speech, Service.Realtime)

/** Safe, bounded observations. No response bodies, transcripts, URLs or keys. */
data class Check(
    val service: Service, val at: Long, val binding: String, val passed: Boolean,
    val note: String, val status: Int? = null
) {
    fun json() = obj("service" to service.name, "at" to at, "binding" to binding,
        "passed" to passed, "note" to note, "status" to status)
    companion object {
        fun read(j: JSONObject) = Check(j.enum("service", Service.Other), j.optLong("at"), j.str("binding"),
            j.optBoolean("passed"), j.str("note"), j.number("status"))
    }
}

data class ToolPolicy(
    val calculator: Boolean = true, val device: DeviceAccess = DeviceAccess(pages = true, search = true, clock = true),
    val connections: List<McpConnection> = emptyList(), val yolo: Boolean = false,
    val assistant: Set<Ability> = Ability.starter,
    val defaultRemote: Set<String> = emptySet(),
    val offerAssistant: Boolean = false,
    val searchProvider: SearchProvider = SearchProvider.Parallel,
    val firecrawlCredential: String = "",
    val parallelCredential: String = "",
) {
    fun credentialFor(provider: SearchProvider) = when (provider) {
        SearchProvider.Firecrawl -> firecrawlCredential
        SearchProvider.Parallel -> parallelCredential
    }

    fun withSearch(provider: SearchProvider, ref: String) = when (provider) {
        SearchProvider.Firecrawl -> copy(searchProvider = provider, firecrawlCredential = ref)
        SearchProvider.Parallel -> copy(searchProvider = provider, parallelCredential = ref)
    }

    val reviewed get() = connections.flatMap { it.tools }.map { it.identity }.toSet()
    fun defaults() = Controls(calculator = if (calculator) Permission.Ask else Permission.Off, device = device,
        assistant = assistant, remoteTools = defaultRemote.intersect(reviewed))

    /** Never escalate a chat to match a newly granted profile permission. */
    fun restrict(chat: Controls) = chat.copy(
        calculator = if (!calculator || chat.calculator == Permission.Off) Permission.Off else Permission.Ask,
        panel = if (chat.panel == Permission.Off) Permission.Off else Permission.Allow,
        device = DeviceAccess(
            pages = device.pages && chat.device.pages,
            wikipedia = device.wikipedia && chat.device.wikipedia,
            search = device.search && chat.device.search,
            clock = device.clock && chat.device.clock,
        ),
        assistant = assistant.intersect(chat.assistant),
        remoteTools = chat.remoteTools.intersect(reviewed)
    )

    fun json() = obj("calculator" to calculator, "device" to device.json(), "yolo" to yolo,
        "connections" to JSONArray(connections.map { it.json() }), "assistant" to assistant.ids(),
        "defaultRemote" to JSONArray(defaultRemote), "offerAssistant" to offerAssistant,
        "searchProvider" to searchProvider.name, "firecrawlCredential" to firecrawlCredential,
        "parallelCredential" to parallelCredential)
    companion object {
        fun read(j: JSONObject) = ToolPolicy(j.optBoolean("calculator", true), DeviceAccess.read(j.optJSONObject("device")),
            if (j.has("connections")) j.optJSONArray("connections").objects().map(McpConnection::read)
            else listOfNotNull(j.optJSONObject("mcp")?.let(McpConnection::read)), j.optBoolean("yolo"),
            Ability.read(j.optJSONArray("assistant")), j.optJSONArray("defaultRemote").strings().toSet(),
            j.optBoolean("offerAssistant", !j.has("assistant")),
            // Existing grants from early builds were specifically for Firecrawl.
            SearchProvider.entries.firstOrNull { it.name == j.str("searchProvider") }
                ?: if (j.has("assistant")) SearchProvider.Firecrawl else SearchProvider.Parallel,
            j.str("firecrawlCredential"), j.str("parallelCredential"))
    }
}

data class ProfileSettings(
    val voice: VoiceSettings = VoiceSettings(),
    val tools: ToolPolicy = ToolPolicy(),
    val overrides: Map<Service, RouteOverride> = emptyMap(),
    val checks: List<Check> = emptyList(),
    val templateOptions: Boolean = false,
    val instructions: String = "",
) {
    fun json() = obj("voice" to voice.json(), "tools" to tools.json(),
        "overrides" to JSONObject().apply { overrides.forEach { (role, cfg) -> put(role.name, cfg.json()) } },
        "checks" to JSONArray(checks.map { it.json() }), "templateOptions" to templateOptions,
        "instructions" to instructions)
    companion object {
        fun read(j: JSONObject) = ProfileSettings(
            j.optJSONObject("voice")?.let(VoiceSettings::read) ?: VoiceSettings(),
            j.optJSONObject("tools")?.let(ToolPolicy::read) ?: ToolPolicy(),
            routes.mapNotNull { s -> j.optJSONObject("overrides")?.optJSONObject(s.name)?.let { s to RouteOverride.read(it) } }.toMap(),
            j.optJSONArray("checks").objects().map(Check::read),
            j.optBoolean("templateOptions"), j.str("instructions")
        )
    }
}

fun Profile.withVoice(value: VoiceSettings) = copy(settings = settings.copy(voice = value))
fun Profile.withTools(value: ToolPolicy) = copy(settings = settings.copy(tools = value))

fun Profile.clearObservations() = copy(
    catalog = catalog.map { it.copy(observed = emptySet()) },
    directory = directory.copy(used = emptySet(), voices = directory.voices.filterNot { it.used }),
    settings = settings.copy(checks = emptyList())
)

fun Profile.suggestedVoice(): VoiceSettings {
    val v = settings.voice.suggest(this)
    fun voice(role: Service, id: String) = voicesFor(role, id).singleOrNull()?.id.orEmpty()
    return v.copy(
        ttsVoice = v.ttsVoice.ifBlank { if (v.tts == this.id) voice(Service.Speech, v.ttsModel) else "" },
        realtimeVoice = v.realtimeVoice.ifBlank { if (v.realtime == this.id) voice(Service.Realtime, v.realtimeModel) else "" }
    )
}

/** An explicit lack of function calling support disables exposure and dispatch for this model. */
fun ToolPolicy.forModel(chat: Controls, model: ModelInfo): Controls {
    val allowed = restrict(chat)
    return if (model.tools != false) allowed else allowed.copy(calculator = Permission.Off,
        device = DeviceAccess(), panel = Permission.Off, remoteTools = emptySet(), assistant = emptySet())
}
