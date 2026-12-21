package dev.nostos.voice

import dev.nostos.core.*
import dev.nostos.net.*
import java.io.IOException
import java.util.Base64
import kotlinx.coroutines.*
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONArray
import org.json.JSONObject

/** Current GA WebSocket dialect. Client-side turn detection for both hold and hands-free. */
class Realtime(private val transport: Transport) {
    private val socket = java.util.concurrent.atomic.AtomicReference<WebSocket?>()
    private var trimEvent: String? = null
    private val messages = VoiceInbox<String>(8_000_000, "Realtime receive buffer exceeded.") { it.length * 2L }
    private val listener = object : WebSocketListener() {
        override fun onMessage(webSocket: WebSocket, text: String) {
            if (text.length > 1_500_000) {
                messages.close(Problem("The server sent an oversized Realtime event."))
                webSocket.cancel()
            } else if (!messages.offer(text)) webSocket.cancel()
        }
        override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
            messages.close(Problem("Unexpected binary data. This Realtime route requires JSON events."))
            webSocket.cancel()
        }
        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            messages.close(response?.let { apiError(it.code) } ?: t)
        }
        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            messages.close(Problem("The server disconnected. Start a new session to reconnect."))
        }
        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            webSocket.close(1000, null)
            messages.close(Problem("The server ended this session."))
        }
    }
    fun close() {
        messages.cancel()
        socket.getAndSet(null)?.cancel()
    }

    private fun send(event: JSONObject) {
        val connection = socket.get()
        requireSafe(connection != null && connection.queueSize() < 512_000 && connection.send(event.toString()),
            "Realtime connection unavailable. Audio stopped.")
    }

    suspend fun connect(profile: Profile, settings: VoiceSettings, instructions: String, tools: List<FunctionSpec>) {
        try {
            withContext(Dispatchers.IO) {
                val connection = transport.realtime(profile, settings.realtimeModel, listener)
                socket.set(connection)
                ensureActive()
            }
        } catch (e: Exception) {
            close()
            throw e
        }
        val ready = withTimeoutOrNull(15_000) {
            val created = next()
            requireSafe(created.str("type") == "session.created", "The endpoint did not start a Realtime session.")
            val pcm = obj("type" to "audio/pcm", "rate" to RATE)
            val input = obj("format" to pcm, "turn_detection" to JSONObject.NULL)
            if (settings.transcription.isNotBlank()) input.put("transcription", obj("model" to settings.transcription))
            val audio = obj("input" to input, "output" to obj("format" to pcm, "voice" to settings.realtimeVoice.ifBlank { null }))
            val config = obj("type" to "realtime", "audio" to audio, "output_modalities" to JSONArray().put("audio"),
                "instructions" to AssistantPrompt.build(instructions, tools, voice = true).takeIf { it.isNotBlank() }, "truncation" to "disabled",
                "tools" to JSONArray(tools.map { it.build(false) }))
            send(obj("type" to "session.update", "session" to config))
            var session: JSONObject? = null
            while (session == null) {
                val event = next()
                if (event.str("type") == "session.updated") session = event.getJSONObject("session")
            }
            confirm(session, profile.acceptsMissingLimit(settings))
            true
        }
        requireSafe(ready == true, "No Realtime session confirmation. Check the endpoint and model.")
    }

    suspend fun next(): JSONObject {
        val j = parseObject(messages.receive())
        if (j.str("type") == "error") {
            if (trimEvent != null && j.optJSONObject("error")?.str("event_id") == trimEvent) {
                throw Problem("The server rejected trimming the interrupted reply. If it supports cancellation only, " +
                    "review “Cancel without trimming” in Realtime settings.", stage = "Realtime interruption")
            }
            throw apiError(200, j)
        }
        if (j.str("type") == "conversation.item.truncated") trimEvent = null
        return j
    }
    /** Carry available dialogue into a new socket. Do not replay pending tools,
     * approval prompts, binary files or unread partial spoken replies. */
    fun restore(history: List<Message>) {
        val context = dialogue(history)
        requireSafe(context.size <= 160 && context.sumOf { it.toString().toByteArray().size } <= 360_000,
            "This conversation is too long for Realtime. Start a new chat or continue by typing.")
        context.forEach { send(it) }
    }

    fun append(bytes: ByteArray) = send(obj("type" to "input_audio_buffer.append",
        "audio" to Base64.getEncoder().encodeToString(bytes)))
    fun discard() = send(obj("type" to "input_audio_buffer.clear"))
    fun commit(choice: String = "") {
        if (choice.isNotEmpty()) send(obj("type" to "conversation.item.create",
            "item" to obj("type" to "message", "role" to "user",
                "content" to JSONArray().put(obj("type" to "input_text", "text" to choice)))))
        send(obj("type" to "input_audio_buffer.commit"))
        requestResponse()
    }
    fun requestResponse(finish: Boolean = false) = send(obj("type" to "response.create",
        "response" to if (finish) obj("tool_choice" to "none") else null))
    fun toolResult(card: ToolCard) = send(obj("type" to "conversation.item.create",
        "item" to obj("type" to "function_call_output", "call_id" to card.id, "output" to card.result)))
    fun interrupt(generating: Boolean, item: String, index: Int, playedMs: Int) {
        if (generating) send(obj("type" to "response.cancel"))
        if (item.isNotBlank()) {
            trimEvent = uid()
            send(obj("type" to "conversation.item.truncate", "event_id" to trimEvent,
                "item_id" to item, "content_index" to index, "audio_end_ms" to playedMs.coerceAtLeast(0)))
        }
    }

    companion object {
        internal fun dialogue(history: List<Message>): List<JSONObject> = history.mapNotNull { m ->
            val user = m.role == Role.User
            if (m.text.isBlank() || m.status != Status.Complete || (user && m.voice && m.note.isNotBlank())) return@mapNotNull null
            val part = obj("type" to if (user) "input_text" else "output_text", "text" to m.text)
            obj("type" to "conversation.item.create", "item" to obj("type" to "message",
                "role" to if (user) "user" else "assistant", "content" to JSONArray().put(part)))
        }

        fun confirm(session: JSONObject, allowUnconfirmedLimit: Boolean = false) {
            requireSafe(session.str("type", "realtime") == "realtime" &&
                (!session.has("output_modalities") || "audio" in session.optJSONArray("output_modalities").strings()),
                "This session does not support spoken replies.")
            val input = session.optJSONObject("audio")?.optJSONObject("input")
            val out = session.optJSONObject("audio")?.optJSONObject("output")
            fun ok(p: JSONObject?): Boolean = p?.optJSONObject("format")?.let {
                it.str("type") == "audio/pcm" && it.number("rate") == RATE &&
                    (!it.has("channels") || it.number("channels") == 1)
            } == true
            requireSafe(ok(input) && ok(out), "Realtime requires PCM16 mono at 24 kHz in both directions.")
            requireSafe(input?.has("turn_detection") == true && input.isNull("turn_detection"), "Server did not accept manual turn control.")
            if (!session.has("truncation")) {
                if (!allowUnconfirmedLimit) throw Problem(
                    "The server didn’t confirm whether it trims older messages. You can decide whether to allow this for the selected Realtime model.",
                    missingContextConfirmation = true)
            } else requireSafe(session.str("truncation") == "disabled",
                "The server didn’t accept the request to keep the full context. Choose a model that supports disabling automatic trimming.")
        }
    }
}

/** Native call IDs differ from item IDs. Wait for response.done before executing anything. */
class RealtimeCalls {
    private data class Parts(var id: String, var name: String = "", var args: String = "")
    private val calls = linkedMapOf<String, Parts>()
    private fun update(item: JSONObject, delta: Boolean = false) {
        val id = item.str("call_id")
        requireSafe(id.isNotBlank() && id.length <= 512 && (id in calls || calls.size < 8), "Invalid Realtime call ID.")
        val p = calls.getOrPut(id) { Parts(id) }
        if (item.str("name").isNotBlank()) {
            requireSafe(p.name.isEmpty() || p.name == item.str("name"), "Realtime tool name changed in transit.")
            p.name = item.str("name")
        }
        if (delta) p.args += item.str("delta")
        else if (item.str("arguments").isNotBlank()) p.args = item.str("arguments")
        requireSafe(p.args.length <= 8192 && p.name.length <= 128, "Tool arguments too large.")
    }
    fun event(j: JSONObject) {
        when (j.str("type")) {
            "response.output_item.added", "response.output_item.done" -> j.optJSONObject("item")?.let {
                if (it.str("type") == "function_call") update(it)
            }
            "response.function_call_arguments.delta" -> update(j, true)
            "response.function_call_arguments.done" -> update(j)
        }
    }
    fun finish(response: JSONObject): List<Invocation> {
        val native = response.optJSONArray("output").objects().filter { it.str("type") == "function_call" }
        requireSafe(native.map { it.str("call_id") }.distinct().size == native.size, "Repeated audio tool call blocked.")
        native.forEach { update(it) }
        return calls.values.map {
            requireSafe(it.args.isNotBlank() && it.name.isNotBlank(), "Incomplete audio tool call.")
            Invocation(it.id, it.name, it.args)
        }.also { calls.clear() }
    }
}
