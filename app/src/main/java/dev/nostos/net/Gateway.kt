package dev.nostos.net

import dev.nostos.core.*
import java.io.IOException
import kotlinx.coroutines.*
import org.json.JSONObject

/** The editor offers the gateway layout only for bare hosts, / and exactly /v1. */
internal fun gatewayAddress(address: String): Boolean {
    val value = apiBase(address, false)
    val path = value.substringAfter("://").substringAfter('/', "")
    return value.isNotBlank() && path in listOf("", "v1", "v1/")
}

/** Only a new, pathless, private address suggests this layout. Existing profiles keep their scope. */
internal fun suggestGateway(address: String): Boolean {
    if (address.trim().substringAfter("://").substringAfter('/', "").isNotEmpty()) return false
    val dest = runCatching { Destination.parse(apiBase(address, false), true) }.getOrNull() ?: return false
    return Destination.privateAddress(dest.url.host)
}

internal fun Profile.resolvedApi(root: Boolean = false): String {
    val normal = apiBase(base, trusted, root)
    if (!gatewayCatalogs || !gatewayAddress(base)) return normal
    return if (normal.substringAfter("://").substringAfter('/', "").isEmpty()) normal.trimEnd('/') + "/v1" else normal
}

internal data class GatewayResult(
    val hints: GatewayHints, val roles: Set<Service>, val chat: Set<String>,
    val engines: Set<String>, val voices: List<VoiceId>,
)

/**
 * Require both the saved choice and the managed model format before leaving the API prefix.
 * The two metadata reads are anonymous even when the primary index requires a bearer token.
 * Catalog URLs, tool descriptions, samples, and external schema references are never followed.
 */
internal suspend fun Transport.gateway(
    p: Profile, dest: Destination, index: JSONObject?,
): GatewayResult? {
    if (!p.gatewayCatalogs || dest.url.encodedPath !in setOf("/v1", "/v1/")) return null
    val managed = index?.optJSONArray("data").objects().take(2_000).filter {
        it.str("id").validId() && it.optJSONObject("gateway")?.flag("managed") == true &&
            "text" in it.optJSONArray("input").strings()
    }
    if (managed.isEmpty()) return null
    val api = Destination.parse(dest.url.newBuilder().encodedPath("/api").build().toString(), p.trusted)
    suspend fun read(path: String) = withTimeoutOrNull(2_500) {
        exchange(api, "", api.route(path), suppliedKey = "", headers = mapOf("Accept" to "application/json")) {
            it.json(if (path == "docs/reference") 1_000_000 else 512_000)
        }
    }
    suspend fun optional(block: suspend () -> JSONObject?): JSONObject? = try {
        block()
    } catch (e: CancellationException) { throw e }
    catch (_: IOException) { null }

    return coroutineScope {
        val docs = async { optional { read("docs/reference") } }
        val media = optional {
            try { read("media-catalog") }
            catch (e: Problem) {
                if (!e.missingRoute) throw e
                read("capabilities")?.optJSONObject("models")?.optJSONObject("media")
            }
        }
        val ref = docs.await()
        ensureActive()
        parseGateway(managed, media, ref)
    }
}

private fun parseGateway(managed: List<JSONObject>, media: JSONObject?, ref: JSONObject?): GatewayResult {
    val chat = managed.map { it.str("id") }.toSet()
    val preferred = managed.singleOrNull { it.optJSONObject("gateway")?.flag("preferred") == true }?.str("id").orEmpty()
    val roles = mutableSetOf<Service>()
    var stream = emptyList<String>()
    if (ref?.str("openapi")?.startsWith("3.") == true) {
        for (item in ref.optJSONArray("endpoints").objects().take(1_024)) {
            if (item.str("method") != "POST") continue
            when (item.str("path")) {
                "/v1/chat/completions" -> roles.add(Service.Chat)
                "/v1/audio/transcriptions" -> roles.add(Service.Transcription)
                "/v1/audio/speech" -> roles.add(Service.Speech)
                "/v1/responses" -> roles.add(Service.Responses)
                "/api/tts/stream" -> {
                    val schema = item.optJSONObject("operation")?.optJSONObject("requestBody")
                        ?.optJSONObject("content")?.optJSONObject("application/json")?.optJSONObject("schema") ?: continue
                    val model = when (schema.str("\$ref")) {
                        "" -> schema
                        "#/components/schemas/TTSStreamRequest" -> ref.optJSONObject("schemas")?.optJSONObject("TTSStreamRequest")
                        else -> null
                    }?.optJSONObject("properties")?.optJSONObject("model")
                    stream = model?.optJSONArray("enum").strings().filter { it.validId() }.distinct().take(128)
                }
            }
        }
    }
    val tts = media?.optJSONObject("tts")
    val available = tts?.flag("available")
    val engines = if (available == true) tts.optJSONArray("models").objects().asSequence()
        .map { it.str("key") }.filter { it.validId() && it !in chat }.take(256).toSet() else emptySet()
    val voices = tts?.optJSONArray("voices").objects().asSequence()
        .filter { it.str("model") in engines && it.str("id").validId(120) }
        .map { VoiceId(it.str("id"), Service.Speech, it.str("model")) }.distinct().take(512).toList()
    val defaultEngine = tts?.str("default_model")?.takeIf { it in engines }.orEmpty()
    val voice = tts?.str("default_voice")?.takeIf { id -> voices.any { it.id == id && it.model == defaultEngine } }.orEmpty()
    val stt = media?.optJSONObject("stt")
    val ready = if (stt?.flag("available") == false) false else stt?.flag("inference_ready")
    val backend = stt?.str("model")?.takeIf { it.validId() && it !in chat && it !in engines }.orEmpty()
    val extra = if (Service.Speech in roles) stream.filter { it !in engines && it !in chat } else emptyList()
    // A valid catalog can outlive a temporarily unavailable reference. Keep the model/voice
    // bindings for manual selection without asserting a compatible synthesis endpoint.
    val unconfirmed = if (Service.Speech in roles) emptyList() else engines.toList()
    return GatewayResult(GatewayHints(preferred, backend, ready, available, defaultEngine, voice, extra, unconfirmed),
        roles, if (Service.Chat in roles) chat else emptySet(), engines, voices)
}
