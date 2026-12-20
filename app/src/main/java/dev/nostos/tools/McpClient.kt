package dev.nostos.tools

import dev.nostos.core.*
import dev.nostos.net.*
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

/**
 * Deliberately small MCP Streamable HTTP client. One short-lived session per discovery or
 * invocation. No roots, server-initiated sampling, elicitation, resources, OAuth or stdio.
 */
class McpClient(internal val transport: Transport) {
    suspend fun discover(url: String, lan: Boolean, ref: String, key: String? = null): List<ExternalTool> =
        withTimeoutOrNull(20_000) {
            val session = Session(Destination.parse(url, lan), ref, key)
            session.start()
            session.list()
        } ?: throw Problem("MCP discovery timed out.")

    suspend fun call(connection: McpConnection, tool: ExternalTool, args: JSONObject): String {
        val session = Session(Destination.parse(connection.url, connection.trusted), connection.credential, null)
        session.start()
        requireSafe(session.list().any { it.name == tool.name && it.schema == tool.schema && it.description == tool.description },
            "Tool definition changed. Review the connection.")
        val response = session.rpc("tools/call", obj("name" to tool.name, "arguments" to args))
        requireSafe(!response.optBoolean("isError"), "External tool failed.")
        val content = response.optJSONArray("content").objects()
        requireSafe(content.isNotEmpty() && content.all { it.str("type") == "text" }, "Only text tool results are supported.")
        val text = content.joinToString("\n") { it.str("text") }
        requireSafe(text.length <= 8192, "External tool result too large.")
        return obj("untrusted_tool_data" to text).toString()
    }

    private inner class Session(val dest: Destination, val ref: String, val key: String?) {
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

        suspend fun list(): List<ExternalTool> = rpc("tools/list", obj()).optJSONArray("tools").objects()
            .mapNotNull {
                val schema = it.optJSONObject("inputSchema") ?: return@mapNotNull null
                if (!Validation.supportedTool(it.str("name"), schema)) return@mapNotNull null
                ExternalTool(it.str("name"), it.str("description").take(500), schema.toString())
            }.also { tools ->
                requireSafe(tools.distinctBy { it.name }.size == tools.size, "Conflicting MCP tool names.")
            }.take(16)

        suspend fun rpc(method: String, params: JSONObject, notification: Boolean = false): JSONObject {
            val id = if (notification) null else next++
            val request = obj("jsonrpc" to "2.0", "id" to id, "method" to method, "params" to params)
            val headers = buildMap {
                put("Accept", "application/json, text/event-stream")
                if (token.isNotEmpty()) put("Mcp-Session-Id", token)
                if (version.isNotEmpty()) put("MCP-Protocol-Version", version)
            }
            return transport.exchange(dest, ref, dest.url, request.postBody(), key, headers) { r ->
                if (method == "initialize") {
                    token = r.header("Mcp-Session-Id").orEmpty()
                    requireSafe(token.length <= 512 && token.all { it.code in 33..126 }, "Invalid session ID.")
                }
                if (notification) return@exchange obj()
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
                value.getJSONObject("result")
            }
        }
    }
}
