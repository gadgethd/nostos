package dev.nostos.net

import dev.nostos.core.*
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject

/** Keep explicit URLs verbatim. A bare server address is shorthand for its v1 API. */
fun apiBase(input: String, trusted: Boolean, root: Boolean = false): String {
    val address = input.trim()
    if (address.isEmpty() || "://" in address) return address
    val scheme = if (trusted) "http" else "https"
    val authority = address.substringBefore('/')
    val host = if (!authority.startsWith('[') && authority.count { it == ':' } > 1) "[$authority]" else authority
    return "$scheme://$host" + when {
        '/' in address -> address.substring(authority.length)
        root -> "/"
        else -> "/v1"
    }
}

private const val NO_CATALOG = "No service catalog found. You can still enter model IDs manually."
private const val TOO_LARGE = "Model catalog too large. Enter an ID manually."

/** A plain index is the entire discovery contract. No fallback probes or inference. */
suspend fun Transport.discover(p: Profile, key: String? = null): Profile {
    val route = p.resolve(Service.Models)
    val primary = withTimeoutOrNull(10_000) {
        exchange(route.scope, route.credential, route.url, suppliedKey = key,
            headers = mapOf("Accept" to "application/json")) { it.json(2_000_000) }
    } ?: throw Problem("Model discovery timed out. Try again or enter IDs manually.")
    val data = primary.optJSONArray("data") ?: throw Problem(NO_CATALOG)
    requireSafe(data.length() <= 2_000, TOO_LARGE)
    val catalog = Catalog(route.scope.url.encodedPath.trimEnd('/'))
    catalog.common(primary)
    requireSafe(catalog.models.isNotEmpty(), NO_CATALOG)
    val hints = if (Service.Models !in p.settings.overrides) gateway(p, route.scope, primary) else null
    return catalog.finish(p, hints)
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
            addVoices(item.optJSONArray("voices") ?: item.optJSONObject("capabilities")?.optJSONArray("voices"), role, next.id)
        }
    }

    fun common(j: JSONObject) {
        j.optJSONArray("data").records().forEach { add(it) }
        requireSafe(models.isNotEmpty(), NO_CATALOG)
        addVoices(j.optJSONArray("voices"), Service.Speech)
        for (field in listOf("endpoints", "supported_endpoints", "services")) {
            j.optJSONArray(field).strings().mapNotNullTo(reported) { route ->
                Service.fromToken(route.removePrefix("$prefix/"))
            }
            j.optJSONObject(field)?.let(::grouped)
        }
        val preferred = j.optJSONObject("preferred_models") ?: j.optJSONObject("defaults")
        for (key in preferred?.keys()?.asSequence() ?: emptySequence()) {
            val role = Service.fromToken(key) ?: continue
            val item = models[preferred?.str(key)] ?: continue
            if (role in item.services) models[item.id] = item.copy(preferred = true)
        }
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
