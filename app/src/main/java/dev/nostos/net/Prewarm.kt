package dev.nostos.net

import dev.nostos.core.*
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONArray

/**
 * Try to bring a model into memory during voice capture. This request cannot see
 * the chat, its instructions, attachments, tools, or audio. Never follow a tool
 * proposal or retry with different settings if the server rejects the limit.
 */
internal suspend fun Transport.prewarm(profile: Profile, model: String) {
    requireSafe(model.isNotBlank(), "Select a model.")
    val dest = Destination.parse(profile.base, profile.trusted)
    val chat = profile.protocol == Protocol.Chat
    val target = dest.route(if (chat) "chat/completions" else "responses")
    val greeting = obj("role" to "user", "content" to "Hi")
    val body = obj("model" to model, "stream" to false)
    if (chat) {
        body.put("messages", JSONArray().put(greeting)).put("max_tokens", 1)
    } else {
        body.put("input", JSONArray().put(greeting.put("type", "message")))
            .put("max_output_tokens", 1).put("store", false)
    }
    currentCoroutineContext().ensureActive()
    exchange(dest, profile.credential, target, body.postBody()) { response ->
        val reply = response.json(65_536)
        // Reaching the requested limit is expected, even with no visible text.
        val answered = if (chat) {
            val first = reply.optJSONArray("choices")?.optJSONObject(0)
            first?.optJSONObject("message") != null && first.str("finish_reason") in setOf("stop", "length")
        } else {
            reply.optJSONArray("output") != null && (reply.str("status") == "completed" ||
                reply.str("status") == "incomplete" &&
                reply.optJSONObject("incomplete_details")?.str("reason") == "max_output_tokens")
        }
        requireSafe(answered, "Pre-warm unavailable.")
    }
}
