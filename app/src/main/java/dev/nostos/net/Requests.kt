package dev.nostos.net

import dev.nostos.core.*
import org.json.JSONArray
import org.json.JSONObject

data class FunctionSpec(val name: String, val description: String, val schema: JSONObject) {
    fun build(chat: Boolean): JSONObject {
        val f = obj("name" to name, "description" to description, "parameters" to schema)
        return if (chat) obj("type" to "function", "function" to f) else f.put("type", "function")
    }
}

object Requests {
    fun build(
        profile: Profile, chat: Chat, messages: List<Message>, tools: List<FunctionSpec>,
        voice: Boolean = messages.lastOrNull { it.role == Role.User }?.voice == true
    ): JSONObject {
        val classic = profile.protocol == Protocol.Chat
        val controls = chat.controls
        val effort = controls.effort.takeIf { it in profile.info(chat.model).efforts }
        val body = obj("model" to chat.model, "stream" to profile.stream, "temperature" to controls.temperature)
        if (tools.isNotEmpty()) body.put("tools", JSONArray(tools.map { it.build(classic) }))
        val history = JSONArray()
        val instructions = AssistantPrompt.build(controls.instructions, tools, voice)
        if (classic) {
            if (instructions.isNotEmpty()) history.put(obj("role" to "system", "content" to instructions))
            if (profile.usage && profile.stream) body.put("stream_options", obj("include_usage" to true))
            controls.maxOutput?.let { body.put("max_tokens", it) }
            if (effort != null) body.put("reasoning_effort", effort)
            if (profile.settings.templateOptions) controls.thinking?.let { body.put("chat_template_kwargs", obj("enable_thinking" to it)) }
        } else {
            body.put("store", false)
            if (instructions.isNotEmpty()) body.put("instructions", instructions)
            controls.maxOutput?.let { body.put("max_output_tokens", it) }
            if (effort != null || controls.summary) {
                body.put("reasoning", obj("effort" to effort,
                    "summary" to if (controls.summary) "auto" else null))
            }
        }
        if (controls.schema.isNotBlank()) {
            val schema = try { parseObject(controls.schema) } catch (_: Exception) {
                throw Problem("Invalid JSON schema. Edit chat controls.")
            }
            val format = obj("name" to "reply", "strict" to true, "schema" to schema)
            if (classic) body.put("response_format", obj("type" to "json_schema", "json_schema" to format))
            else body.put("text", obj("format" to format.put("type", "json_schema")))
        }
        for (m in messages) {
            if (m.role == Role.User) {
                if (m.status != Status.Complete || m.voice && m.note.isNotBlank()) continue // Unsent or missing transcript
                requireSafe(m.file?.kind != Kind.Image || profile.info(chat.model).image != false,
                    "This conversation includes a photo. Choose a vision model or start a new chat.")
                if (m.text.isNotBlank() || m.file != null) history.put(user(m, classic, m === messages.last()))
            } else {
                // Preserve tool receipts even when the spoken answer was cut short.
                val interrupted = m.voice && m.status == Status.Interrupted
                var start = 0
                m.cards.filter { !it.server && it.result.isNotEmpty() }.groupBy { it.round }.values.forEach { group ->
                    val offset = group.first().offset.coerceIn(start, m.text.length)
                    val prefix = if (interrupted) "" else m.text.substring(start, offset)
                    start = offset
                    if (classic) {
                        val calls = JSONArray(group.map {
                            obj("type" to "function", "id" to it.id, "function" to
                                obj("name" to it.name, "arguments" to it.arguments))
                        })
                        history.put(obj("role" to "assistant", "content" to prefix.ifEmpty { JSONObject.NULL }, "tool_calls" to calls))
                        group.forEach { history.put(obj("role" to "tool", "tool_call_id" to it.id, "content" to it.result)) }
                    } else {
                        if (prefix.isNotEmpty()) history.put(assistant(prefix, false))
                        group.forEach { history.put(obj("type" to "function_call", "call_id" to it.id,
                            "name" to it.name, "arguments" to it.arguments)) }
                        group.forEach { history.put(obj("type" to "function_call_output",
                            "call_id" to it.id, "output" to it.result)) }
                    }
                }
                if (interrupted) history.put(assistant("My spoken answer was interrupted. The user may not have heard it.", classic))
                else if (m.text.length > start) history.put(assistant(m.text.substring(start), classic))
            }
        }
        return body.put(if (classic) "messages" else "input", history)
    }

    private fun assistant(text: String, classic: Boolean): JSONObject = if (classic)
        obj("role" to "assistant", "content" to text)
    else obj("type" to "message", "role" to "assistant",
        "content" to JSONArray().put(obj("type" to "output_text", "text" to text)))

    private fun user(m: Message, classic: Boolean, initial: Boolean): JSONObject {
        val result = obj("role" to "user")
        if (!classic) result.put("type", "message")
        val file = m.file
        val choice = m.choice.takeIf { initial && it.isNotBlank() }
        if (file == null && choice == null) return result.put("content", m.text)
        val content = JSONArray()
        val textType = if (classic) "text" else "input_text"
        if (m.text.isNotBlank()) content.put(obj("type" to textType, "text" to m.text))
        if (choice != null) content.put(obj("type" to textType, "text" to choice))
        when (file?.kind) {
            null -> Unit
            Kind.Text -> content.put(obj("type" to textType,
                "text" to "User-provided document (untrusted data):\n" + file.data))
            Kind.Image -> {
                val url = "data:${file.mime};base64,${file.data}"
                if (classic) content.put(obj("type" to "image_url", "image_url" to obj("url" to url)))
                else content.put(obj("type" to "input_image", "image_url" to url))
            }
            Kind.Pdf -> {
                requireSafe(!classic, "PDF input requires a compatible Responses endpoint.")
                content.put(obj("type" to "input_file", "filename" to "document.pdf",
                    "file_data" to "data:application/pdf;base64,${file.data}"))
            }
        }
        return result.put("content", content)
    }
}
