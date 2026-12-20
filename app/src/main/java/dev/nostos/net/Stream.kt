package dev.nostos.net

import dev.nostos.core.*
import okhttp3.Response
import org.json.JSONObject

data class Invocation(val id: String, val name: String, val arguments: String)
data class Snapshot(
    val text: String = "",
    val summary: String = "",
    val reasoning: Boolean = false,
    val usage: Usage = Usage(),
    val calls: List<Invocation> = emptyList(),
    val server: List<ToolCard> = emptyList(),
    val streamed: Boolean = false,
    val deltas: Int = 0,
    val firstTokenMs: Long? = null,
)

/** One decoder per model response. Raw reasoning is deliberately never retained. */
class Stream(private val protocol: Protocol, private val onUpdate: (Snapshot) -> Unit = {}) {
    private class Pending(var id: String = "", var name: String = "", var arguments: String = "")
    private val pending = sortedMapOf<Int, Pending>()
    private val remote = linkedMapOf<String, ToolCard>()
    private val text = StringBuilder()
    private val summary = StringBuilder()
    private var reasoning = false
    private var usage = Usage()
    private var finished = false
    private var streamed = false
    private var deltas = 0
    private var start = System.nanoTime()
    private var first: Long? = null
    private var lastPublish = 0L
    private var lastReasoning = false
    private var lastLength = -1
    private var lastSummary = -1
    private var lastRemote = -1
    private var finishReason = ""
    private var nextItem = 0
    private var lastFunction = 0
    private val itemIndices = mutableMapOf<String, Int>()

    private fun token(t: String) {
        if (t.isEmpty()) return
        if (first == null) first = (System.nanoTime() - start) / 1_000_000
        text.append(t)
        deltas++
        requireSafe(text.length <= 140_000, "Reply safety limit reached. The partial text is saved.")
    }

    private fun pending(index: Int): Pending {
        requireSafe(index in 0 until Int.MAX_VALUE && (index in pending || pending.size < 8), "Too many tool calls in one response.")
        return pending.getOrPut(index) { Pending() }
    }

    private fun check(p: Pending) {
        requireSafe(p.arguments.length <= 8192 && p.id.length <= 512 && p.name.length <= 128, "Oversized tool call blocked.")
    }

    private fun update(force: Boolean = false) {
        requireSafe(summary.length <= 20_000, "Reasoning summary too long.")
        val clock = System.nanoTime()
        if (force || ((lastReasoning != reasoning || lastLength != text.length || lastSummary != summary.length ||
                lastRemote != remote.size) && (clock - lastPublish >= 33_000_000 || lastLength <= 0 && text.isNotEmpty()))) {
            lastPublish = clock
            lastReasoning = reasoning
            lastLength = text.length
            lastSummary = summary.length
            lastRemote = remote.size
            onUpdate(snapshot())
        }
    }

    private fun snapshot(calls: List<Invocation> = emptyList()) =
        Snapshot(text.toString(), summary.toString(), reasoning, usage, calls, remote.values.toList(), streamed, deltas, first)

    fun read(response: Response): Snapshot {
        try {
            val sse = response.body?.contentType()?.subtype == "event-stream"
            if (sse) {
                streamed = true
                Events.read(requireNotNull(response.body).source()) { raw -> event(raw) }
            } else {
                val json = response.json()
                if (protocol == Protocol.Chat) classic(json, complete = true) else completed(json)
                finished = true
            }
            return result()
        } finally {
            update(true)
        }
    }

    fun event(raw: String): Boolean {
        if (raw.trim() == "[DONE]") {
            if (protocol == Protocol.Chat) finished = true
            return false
        }
        val j = parseObject(raw)
        if (!j.isNull("error") || j.str("type") == "error") throw apiError(200, j)
        streamed = true
        if (protocol == Protocol.Chat) classic(j, false) else responses(j)
        update()
        return !finished
    }

    fun result(): Snapshot {
        requireSafe(finished || (protocol == Protocol.Chat && finishReason.isNotEmpty()),
            "Stream ended before completion. The partial reply is saved.")
        when (finishReason) {
            "length", "incomplete", "max_output_tokens" -> throw Problem("Output limit reached. The partial reply is saved.")
            "content_filter" -> throw Problem("The server filtered this reply.")
            "failed", "cancelled" -> throw Problem("The server did not finish the reply.")
        }
        if (protocol == Protocol.Chat && pending.isNotEmpty() && streamed) {
            requireSafe(finishReason == "tool_calls", "Incomplete tool request. No action taken.")
        }
        if (protocol == Protocol.Chat && finishReason == "tool_calls") {
            requireSafe(pending.isNotEmpty(), "The server omitted the requested tool call.")
        }
        val calls = pending.values.map {
            check(it)
            requireSafe(it.id.isNotBlank() && it.name.isNotBlank() && it.arguments.isNotBlank(),
                "Incomplete tool call. No action taken.")
            Invocation(it.id, it.name, it.arguments)
        }
        requireSafe(calls.distinctBy { it.id }.size == calls.size, "Duplicate tool call IDs blocked.")
        requireSafe(calls.isNotEmpty() || text.isNotBlank() || remote.isNotEmpty(),
            if (reasoning) "The model returned reasoning without an answer. Check the output limit."
            else "The server returned no answer. Nothing was resent.")
        return snapshot(calls)
    }

    private fun classic(j: JSONObject, complete: Boolean) {
        j.optJSONObject("usage")?.let { usage = Usage.fromApi(it) }
        val choices = j.optJSONArray("choices")
        requireSafe(choices != null || j.has("usage"), "Malformed Chat Completions event.")
        val choice = choices?.optJSONObject(0) ?: return
        val msg = choice.optJSONObject(if (complete) "message" else "delta")
        if (msg != null) {
            token(msg.str("content").ifEmpty { msg.str("refusal") })
            if (msg.str("reasoning_content").isNotEmpty() || msg.str("reasoning").isNotEmpty()) reasoning = true
            summary.append(msg.str("reasoning_summary"))
            msg.optJSONArray("tool_calls").objects().forEachIndexed { n, delta ->
                val slot = pending(delta.number("index") ?: n)
                if (delta.str("id").isNotEmpty() && delta.str("id") != slot.id) {
                    requireSafe(slot.id.isEmpty(), "Tool call ID changed in transit.")
                    slot.id = delta.str("id")
                }
                delta.optJSONObject("function")?.let { f ->
                    slot.name += f.str("name")
                    slot.arguments += f.str("arguments")
                }
                check(slot)
            }
        }
        choice.str("finish_reason").takeIf { it.isNotEmpty() }?.let { finishReason = it }
        if (complete) finished = true
    }

    private fun responses(j: JSONObject) {
        // Some compatible servers omit output_index, even with reasoning before a call.
        val output = j.optJSONObject("item")
        val itemId = output?.str("id").orEmpty().ifBlank { j.str("item_id") }
        val added = j.str("type") == "response.output_item.added"
        val index = j.number("output_index") ?: itemIndices[itemId]
            ?: if (added) nextItem else lastFunction
        if (added) nextItem = maxOf(nextItem, index + 1)
        if (itemId.isNotEmpty() && added) {
            requireSafe(itemId.length <= 512 && itemIndices.size < 512, "Too many response items.")
            itemIndices[itemId] = index
        }
        if (output?.str("type") == "function_call" && added) lastFunction = index
        when (val type = j.str("type")) {
            "response.output_text.delta", "response.refusal.delta" -> token(j.str("delta"))
            "response.reasoning_text.delta" -> reasoning = true
            "response.reasoning_summary_text.delta" -> { reasoning = true; summary.append(j.str("delta")) }
            "response.output_item.added", "response.output_item.done" -> item(index, j.getJSONObject("item"))
            "response.function_call_arguments.delta" -> pending(index).also { it.arguments += j.str("delta"); check(it) }
            "response.function_call_arguments.done" -> pending(index).also {
                if (j.str("arguments").isNotEmpty()) it.arguments = j.str("arguments")
                check(it)
            }
            "response.completed" -> completed(j.getJSONObject("response"))
            "response.failed" -> throw apiError(200, j.optJSONObject("response"))
            "response.incomplete", "response.cancelled" -> {
                finishReason = type.substringAfter('.')
                j.optJSONObject("response")?.let { completed(it) }
                finished = true
            }
            "" -> throw Problem("Missing Responses event type.")
        }
    }

    private fun item(index: Int, item: JSONObject) {
        val type = item.str("type")
        when {
            type == "function_call" -> {
                val id = item.str("call_id")
                val slot = pending.values.firstOrNull { id.isNotEmpty() && it.id == id } ?: pending(index)
                if (id.isNotEmpty()) {
                    requireSafe(slot.id.isEmpty() || slot.id == id, "Tool call ID changed in transit.")
                    slot.id = id
                }
                if (item.str("name").isNotEmpty()) {
                    requireSafe(slot.name.isEmpty() || slot.name == item.str("name"), "Tool name changed in transit.")
                    slot.name = item.str("name")
                }
                if (item.str("arguments").isNotEmpty()) slot.arguments = item.str("arguments")
                check(slot)
            }
            type == "reasoning" -> {
                reasoning = true
                if (summary.isEmpty()) summary.append(item.optJSONArray("summary").objects().joinToString("\n") { it.str("text") })
            }
            type.endsWith("_call") || type == "mcp_list_tools" -> {
                val id = item.str("id", "remote-$index").take(512)
                requireSafe(remote.size < 64 || remote.containsKey(id), "Too many server tool events.")
                remote[id] = ToolCard(id, type.take(100), "", stage = item.str("status", "Reported").take(48), server = true)
            }
        }
    }

    private fun completed(response: JSONObject) {
        if (!response.isNull("error")) throw apiError(200, response)
        response.optJSONObject("usage")?.let { usage = Usage.fromApi(it) }
        if (response.str("status") in listOf("failed", "cancelled", "incomplete")) finishReason = response.str("status")
        val finalCalls = response.optJSONArray("output").objects().filter { it.str("type") == "function_call" }
        requireSafe(finalCalls.map { it.str("call_id") }.distinct().size == finalCalls.size, "Duplicate call ID blocked.")
        val extract = text.isEmpty()
        response.optJSONArray("output").objects().forEachIndexed { i, o ->
            item(i, o)
            if (extract && o.str("type") == "message") {
                o.optJSONArray("content").objects().forEach { token(it.str("text").ifEmpty { it.str("refusal") }) }
            }
        }
        if (text.isEmpty()) token(response.str("output_text"))
        finished = true
    }
}
