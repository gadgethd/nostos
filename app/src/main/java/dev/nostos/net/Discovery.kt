package dev.nostos.net

import dev.nostos.core.*
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import org.json.JSONArray
import org.json.JSONObject

/** Keep explicit URLs verbatim. A bare server address is shorthand for its v1 API. */
fun apiBase(input: String, trusted: Boolean): String {
    val address = input.trim()
    if (address.isEmpty() || "://" in address) return address
    val scheme = if (trusted) "http" else "https"
    val authority = address.substringBefore('/')
    val host = if (!authority.startsWith('[') && authority.count { it == ':' } > 1) "[$authority]" else authority
    return "$scheme://$host" + if ('/' in address) address.substring(authority.length) else "/v1"
}

private const val NO_CATALOG = "No service catalog found. You can still enter model IDs manually."
private const val TOO_LARGE = "Model catalog too large. Enter an ID manually."

/** Only these read-only paths may be requested, all under the exact saved base. */
internal val metadataPaths = listOf(
    "openapi.json", "audio/models", "audio/transcriptions/models", "audio/speech/models",
    "realtime/models", "audio/voices", "audio/speech/voices", "realtime/voices", "voices",
)

private suspend fun Transport.metadata(
    dest: Destination, p: Profile, key: String?, path: String,
): JSONObject = exchange(dest, p.credential, dest.route(path), suppliedKey = key,
    headers = mapOf("Accept" to "application/json")) { response ->
    val source = response.stringLimited(if (path == "models" || path == "openapi.json") 2_000_000 else 512_000)
    val json = if (source.trimStart().startsWith("[")) {
        parseObject("""{"data":$source}""").also { requireSafe(it.length() == 1, "Invalid model list.") }
    } else parseObject(source)
    if (json.has("error") && !json.isNull("error")) throw apiError(response.code, json)
    json
}

/** A failed initial auth, TLS, LAN, redirect, rate limit or connectivity check stops the entire lookup. */
suspend fun Transport.discover(p: Profile, key: String? = null): Profile = coroutineScope {
    val dest = Destination.parse(p.base, p.trusted)
    val primary = try {
        withTimeoutOrNull(10_000) { metadata(dest, p, key, "models") }
            ?: throw Problem("Model discovery timed out. Try again or enter IDs manually.")
    } catch (e: Problem) {
        // Voice-only APIs sometimes have no general model index.
        if (!e.missingRoute) throw e
        null
    }
    val catalog = Catalog(dest.url.encodedPath.trimEnd('/'))
    if (primary != null) catalog.common(primary)
    gateway(p, dest, primary)?.let { return@coroutineScope catalog.finish(p, it) }
    val generalIds = catalog.models.keys.toSet()
    val slots = Semaphore(3)
    val parts = metadataPaths.map { path ->
        async {
            slots.withPermit {
                try {
                    withTimeoutOrNull(1_600) { metadata(dest, p, key, path) }
                } catch (e: CancellationException) { throw e }
                catch (_: java.io.IOException) { null }
            }
        }
    }.awaitAll()
    for ((path, doc) in metadataPaths.zip(parts)) {
        ensureActive()
        if (doc == null || doc.repeatsIndex(generalIds)) continue
        when (path) {
            "openapi.json" -> catalog.openApi(doc)
            "audio/models" -> catalog.common(doc)
            else -> {
                val service = when (path.substringBeforeLast('/')) {
                    "realtime" -> Service.Realtime
                    "audio/transcriptions" -> Service.Transcription
                    else -> Service.Speech
                }
                if (path.endsWith("voices")) catalog.voices(doc, service)
                else catalog.dedicated(doc, service)
            }
        }
    }
    catalog.finish(p)
}

// A catch-all route that repeats the index is not a voice or service advertisement.
private fun JSONObject.repeatsIndex(ids: Set<String>): Boolean {
    if (ids.isEmpty() || has("voices")) return false
    val entries = optJSONArray("data") ?: optJSONArray("models") ?: return false
    return entries.records().map { it.str("id") }.toSet() == ids
}

/** One strict /models request, also used where no service lookup was requested. */
internal fun readModels(json: JSONObject, p: Profile): List<ModelInfo> {
    val catalog = Catalog("")
    catalog.common(json)
    requireSafe(catalog.models.isNotEmpty(), "No model IDs returned. Enter an ID manually.")
    return catalog.finish(p).catalog
}

private fun JSONArray?.records(voice: Boolean = false): List<JSONObject> {
    val array = this ?: return emptyList()
    return (0 until minOf(array.length(), 2_001)).mapNotNull { index ->
        val entry = when (val value = array.opt(index)) {
            is JSONObject -> value
            is String -> obj("id" to value)
            else -> return@mapNotNull null
        }
        val id = entry.str("id", entry.str(if (voice) "voice_id" else "model", entry.str("name")))
        if (!id.validId(if (voice) 120 else 384)) null else entry.put("id", id)
    }
}

private class Catalog(private val prefix: String) {
    val models = linkedMapOf<String, ModelInfo>()
    private val reported = mutableSetOf<Service>()
    private val voices = linkedSetOf<VoiceId>()

    private fun add(item: JSONObject, service: Service? = null) {
        val next = ModelInfo.discover(item)
        val old = models[next.id]
        requireSafe(old != null || models.size < 2_000, TOO_LARGE)
        val roles = next.services + old?.services.orEmpty() + listOfNotNull(service)
        reported.addAll(roles)
        models[next.id] = (old ?: next).copy(services = roles)
        if (Service.Speech in roles || Service.Realtime in roles) {
            val role = service ?: if (Service.Speech in roles) Service.Speech else Service.Realtime
            addVoices(item.optJSONArray("voices"), role, next.id)
        }
    }

    fun common(j: JSONObject) {
        (j.optJSONArray("data") ?: j.optJSONArray("models")).records().forEach { add(it) }
        addVoices(j.optJSONArray("voices"), Service.Speech)
        for (field in listOf("endpoints", "supported_endpoints", "services")) {
            j.optJSONArray(field).strings().mapNotNullTo(reported) { route ->
                Service.fromToken(route.removePrefix("$prefix/"))
            }
            j.optJSONObject(field)?.let(::grouped)
        }
        j.optJSONObject("data")?.let(::grouped)
        j.optJSONObject("models")?.let(::grouped)
        grouped(j)
    }

    private fun grouped(groups: JSONObject) {
        for (name in groups.keys()) {
            val role = Service.fromToken(name.removePrefix("$prefix/").removeSuffix("_models")) ?: continue
            if (role == Service.Other) continue
            val group = groups.optJSONObject(name)
            if (group?.flag("enabled") == false) continue
            if (groups.flag(name) == true || group?.flag("enabled") == true) reported.add(role)
            (groups.optJSONArray(name) ?: group?.optJSONArray("models")).records().forEach { add(it, role) }
            group?.let { addVoices(it.optJSONArray("voices"), role) }
        }
    }

    fun dedicated(j: JSONObject, service: Service) {
        (j.optJSONArray("models") ?: j.optJSONArray("data")).records().forEach { add(it, service) }
        addVoices(j.optJSONArray("voices"), service)
    }

    private fun addVoices(array: JSONArray?, service: Service, model: String = "") {
        if (service != Service.Speech && service != Service.Realtime) return
        for (entry in array.records(voice = true)) {
            if (voices.size >= 512) break
            val id = entry.str("id")
            val forModel = entry.str("model", model)
            if (forModel.isNotEmpty() && !forModel.validId()) continue
            voices.add(VoiceId(id, service, forModel))
        }
    }

    fun voices(j: JSONObject, service: Service) {
        val list = j.optJSONArray("voices") ?: j.optJSONArray("data")
        if (list.objects().any { it.str("object") == "model" }) return
        addVoices(list, service)
    }

    /** Resolve local component names only, with no network access or recursive schema walk. */
    fun openApi(j: JSONObject) {
        if (!j.str("openapi").startsWith("3.")) return
        val paths = j.optJSONObject("paths") ?: return
        fun resolve(node: JSONObject?): JSONObject? {
            val ref = node?.str("\$ref").orEmpty()
            if (ref.isEmpty()) return node
            val parts = ref.split('/')
            if (parts.size != 4 || parts[0] != "#" || parts[1] != "components") return null
            return j.optJSONObject("components")?.optJSONObject(parts[2])?.optJSONObject(parts[3])
        }
        for (s in listOf(Service.Chat, Service.Responses, Service.Transcription, Service.Speech, Service.Realtime)) {
            val versioned = if (prefix.endsWith("/v1")) paths.optJSONObject("/v1/${s.route}") else null
            val path = paths.optJSONObject("$prefix/${s.route}") ?: versioned ?: paths.optJSONObject("/${s.route}") ?: continue
            val op = path.optJSONObject(if (s == Service.Realtime) "get" else "post") ?: continue
            reported.add(s)
            val content = resolve(op.optJSONObject("requestBody"))?.optJSONObject("content")
            val fields = listOf("application/json", "multipart/form-data").mapNotNull { media ->
                resolve(content?.optJSONObject(media)?.optJSONObject("schema"))?.optJSONObject("properties")
            }
            fun values(property: String): JSONArray {
                val result = JSONArray()
                val schemas = fields.mapNotNull { resolve(it.optJSONObject(property)) } +
                    op.optJSONArray("parameters").objects().filter { it.str("name") == property && it.str("in") == "query" }
                        .mapNotNull { resolve(it.optJSONObject("schema")) }
                for (root in schemas.take(8)) {
                    val choices = (root.optJSONArray("anyOf") ?: root.optJSONArray("oneOf")).objects()
                    for (schema in listOf(root) + choices.take(64).mapNotNull(::resolve)) {
                        if (result.length() > 2_000) break
                        schema.optJSONArray("enum").strings().take(2_001).forEach { result.put(it) }
                        schema.str("const").takeIf { it.isNotEmpty() }?.let { result.put(it) }
                    }
                }
                return result
            }
            values("model").records().forEach { add(it, s) }
            addVoices(values("voice"), s)
        }
    }

    fun finish(p: Profile, gateway: GatewayResult? = null): Profile {
        if (gateway != null) {
            reported.addAll(gateway.roles)
            for (id in gateway.chat) models[id]?.let { models[id] = it.copy(services = it.services + Service.Chat) }
            if (Service.Speech in gateway.roles) {
                for (id in gateway.engines) if (models.size < 2_000) add(obj("id" to id), Service.Speech)
            }
            val eligible = models.keys + gateway.hints.catalogIds
            voices.addAll(gateway.voices.filter { it.model in eligible }.take(512 - voices.size))
        }
        requireSafe(models.isNotEmpty() || voices.isNotEmpty() || reported.isNotEmpty(), NO_CATALOG)
        val result = p.copy(catalog = models.values.toList(),
            directory = Directory(reported = reported, voices = voices.toList(), checked = true,
                gateway = gateway?.hints)).retainUsage(p)
        requireSafe(result.catalog.size <= 2_000 && result.json().toString().toByteArray().size <= 1_100_000, TOO_LARGE)
        return result
    }
}
