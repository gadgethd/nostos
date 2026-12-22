package dev.nostos.tools

import dev.nostos.core.*
import dev.nostos.net.*
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import org.json.JSONArray

data class ToolCatalog(val tools: List<ExternalTool>, val unsupported: Int, val more: Boolean)

/**
 * Deliberately small MCP Streamable HTTP client. One short-lived session per discovery or
 * invocation. No roots, server-initiated sampling, elicitation, resources, OAuth or stdio.
 */
class McpClient(internal val transport: Transport) {
    suspend fun discover(url: String, lan: Boolean, ref: String, key: String? = null): List<ExternalTool> =
        catalog(url, lan, ref, key).tools

    suspend fun catalog(url: String, lan: Boolean, ref: String, key: String? = null): ToolCatalog =
        withTimeoutOrNull(20_000) {
            val session = Session(Destination.parse(url, lan), ref, key)
            session.start()
            session.list()
        } ?: throw Problem("MCP discovery timed out.")

    suspend fun call(connection: McpConnection, tool: ExternalTool, args: JSONObject): String {
        val session = Session(Destination.parse(connection.url, connection.trusted), connection.credential, null)
        session.start()
        if (session.list().tools.none { it.name == tool.name && it.description == tool.description &&
                canonical(JSONObject(it.schema)) == canonical(JSONObject(tool.schema)) }) {
            throw Problem("Tool definition changed. Review the connection.", stage = "MCP review")
        }
        val checked = try { Validation.parse(args.toString(), JSONObject(tool.schema)) }
            catch (_: Exception) { throw Problem("Tool arguments no longer match the reviewed definition.") }
        val response = session.rpc("tools/call", obj("name" to tool.name, "arguments" to checked))
        val blocks = response.optJSONArray("content").objects()
        val structured = response.optJSONObject("structuredContent")
        val text = blocks.filter { it.str("type") == "text" }.joinToString("\n") { it.str("text") }
        // A successful JSON-RPC exchange can still report a provider rejection. Only expose
        // our own messages. Never echo an error body (it can contain a key or instructions).
        val issue = providerFailure(structured) ?: providerFailure(structured?.opt("result")) ?: providerFailure(text)
        if (issue != null || response.optBoolean("isError")) {
            throw Problem(issue ?: "The external tool reported an error. Check the service before retrying.",
                stage = "MCP reply")
        }
        requireSafe(text.isNotBlank() || structured != null, "No supported tool result was returned.")
        val result = obj()
        if (structured != null && structured.toString().length <= 6800) result.put("untrusted_tool_data", structured)
        else {
            val data = text.ifBlank { requireNotNull(structured).toString() }
            var end = minOf(7000, data.length)
            do {
                result.put("untrusted_tool_data", data.take(end).dropLastWhile { it.isHighSurrogate() })
                if (end < data.length) result.put("truncated", true)
                end = end * 3 / 4
            } while (result.toString().length > 8000)
        }
        if (blocks.any { it.str("type") != "text" }) result.put("omitted_non_text", true)
        return result.toString()
    }

    /** Pinned read-only provider. Its catalog can neither add model tools nor supply arguments. */
    internal suspend fun search(args: JSONObject, credential: String = ""): JSONObject {
        val session = Session(Destination.parse(PARALLEL_ENDPOINT, false), credential, null, searchOnly = true)
        session.start()
        val search = session.list().tools.singleOrNull { it.name == "web_search" }
            ?: throw Problem("Parallel search is unavailable.")
        requireSafe(args.keys().asSequence().toSet() == setOf("objective", "search_queries"),
            "Unexpected search arguments.")
        val verified = Validation.parse(args.toString(), JSONObject(search.schema))
        val response = session.rpc("tools/call", obj("name" to "web_search", "arguments" to verified))
        return searchData(response)
    }

    /** MCP failures can arrive in an HTTP 200. Never quote the service's error or match article text. */
    internal fun searchData(response: JSONObject): JSONObject {
        val text = response.optJSONArray("content").objects().firstOrNull { it.str("type") == "text" }?.str("text")
        val data = response.optJSONObject("structuredContent") ?: text?.let { runCatching { parseObject(it) }.getOrNull() }
        if (response.optBoolean("isError") || data?.optJSONArray("results") == null) {
            val code = data?.optJSONObject("error")?.str("code") ?: data?.str("error")
            val detail = if (response.optBoolean("isError")) text.orEmpty().take(256).lowercase() else ""
            if (code?.lowercase() in setOf("rate_limit_exceeded", "rate_limited", "too_many_requests", "429") ||
                listOf("rate limit", "rate_limit", "too many requests", "quota exceeded").any { it in detail })
                throw Problem("Parallel rate limit reached.", status = 429)
            throw Problem("Parallel could not complete this search. Try another provider or check the search key.")
        }
        return data
    }

    private fun providerFailure(value: Any?): String? {
        val data = when (value) {
            is JSONObject -> value
            is String -> value.takeIf { it.length <= 8192 && it.trimStart().startsWith("{") }
                ?.let { runCatching { parseObject(it) }.getOrNull() }
            else -> null
        } ?: return null
        val code = data.optJSONObject("error")?.str("code") ?: data.str("error")
        return when (code.lowercase()) {
            "client_not_allowed", "forbidden", "access_denied" -> "This service refused access. Review the server or choose another."
            "unauthorized", "invalid_api_key", "authentication_required" -> "The service requires valid credentials. Check the MCP connection."
            "rate_limit_exceeded", "rate_limited", "too_many_requests" -> "This service is rate limited. Try later."
            else -> null
        }
    }

    private fun canonical(value: Any?): String = when (value) {
        is JSONObject -> value.keys().asSequence().sorted().joinToString(",", "{", "}") {
            JSONObject.quote(it) + ":" + canonical(value.opt(it))
        }
        is JSONArray -> (0 until value.length()).joinToString(",", "[", "]") { canonical(value.opt(it)) }
        is String -> JSONObject.quote(value)
        else -> value.toString()
    }

    private inner class Session(val dest: Destination, val ref: String, val key: String?, val searchOnly: Boolean = false) {
        private var token = ""
        private var version = ""
        private var next = 1

        suspend fun start() {
            val result = rpc("initialize", obj("protocolVersion" to "2025-06-18",
                "capabilities" to obj(), "clientInfo" to obj("name" to "Nostos", "version" to dev.nostos.BuildConfig.VERSION_NAME)))
            version = result.str("protocolVersion")
            requireSafe(version in listOf("2025-03-26", "2025-06-18", "2025-11-25") &&
                result.optJSONObject("capabilities")?.has("tools") == true, "Incompatible MCP service or no tools capability.")
            rpc("notifications/initialized", obj(), notification = true)
        }

        suspend fun list(): ToolCatalog {
            val tools = mutableListOf<ExternalTool>()
            val names = mutableSetOf<String>()
            val cursors = mutableSetOf<String>()
            var cursor: String? = null
            var unsupported = 0
            repeat(8) {
                val reply = rpc("tools/list", obj("cursor" to cursor))
                val listed = reply.optJSONArray("tools") ?: throw Problem("MCP server returned no tools list.")
                for (i in 0 until listed.length()) {
                    if (tools.size == 64) return ToolCatalog(tools, unsupported, true)
                    val item = listed.optJSONObject(i)
                    val name = item?.str("name").orEmpty()
                    val schema = item?.optJSONObject("inputSchema")?.let { Validation.reviewedSchema(name, it) }
                    requireSafe(name.isBlank() || names.add(name), "Conflicting MCP tool names.")
                    if (schema == null) {
                        unsupported++
                        continue
                    }
                    tools.add(ExternalTool(name, item.str("description").clean(600), schema.toString()))
                }
                val nextPage = reply.str("nextCursor").ifEmpty { return ToolCatalog(tools, unsupported, false) }
                requireSafe(nextPage.length <= 2048 && cursors.add(nextPage), "Invalid MCP pagination.")
                cursor = nextPage
            }
            return ToolCatalog(tools, unsupported, true)
        }

        suspend fun rpc(method: String, params: JSONObject, notification: Boolean = false): JSONObject {
            val id = if (notification) null else next++
            val request = obj("jsonrpc" to "2.0", "id" to id, "method" to method, "params" to params)
            val headers = buildMap {
                put("Accept", "application/json, text/event-stream")
                if (token.isNotEmpty()) put("Mcp-Session-Id", token)
                if (version.isNotEmpty()) put("MCP-Protocol-Version", version)
            }
            fun decode(r: okhttp3.Response): JSONObject {
                if (method == "initialize") {
                    token = r.header("Mcp-Session-Id").orEmpty()
                    requireSafe(token.length <= 512 && token.all { it.code in 33..126 }, "Invalid session ID.")
                }
                if (notification) return obj()
                var answer: JSONObject? = null
                if (r.body?.contentType()?.subtype == "event-stream") {
                    Events.read(requireNotNull(r.body).source()) { data ->
                        val message = parseObject(data)
                        if (message.number("id") == id && !message.has("method")) answer = message
                        answer == null
                    }
                } else answer = r.json(256_000)
                val value = answer ?: throw Problem("Missing MCP response.")
                requireSafe(value.str("jsonrpc") == "2.0" && value.number("id") == id && !value.has("error"),
                    "MCP request rejected.")
                return value.getJSONObject("result")
            }
            return if (searchOnly) transport.searchRpc(request, headers, ref, ::decode)
            else transport.exchange(dest, ref, dest.url, request.postBody(), key, headers, read = ::decode)
        }
    }
}
