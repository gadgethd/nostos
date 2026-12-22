package dev.nostos.tools

import dev.nostos.BuildConfig
import dev.nostos.core.*
import dev.nostos.net.*
import kotlinx.coroutines.CancellationException
import org.json.JSONArray
import org.json.JSONObject

/**
 * A short-lived MCP peer over an in-process JSON-RPC transport. There is no Android service,
 * socket, shell, port or intent for other applications to call. The client provides the
 * executor for one previously authorized operation, never a general-purpose device handle.
 */
internal class InProcessMcp(val name: String, val specs: List<FunctionSpec>) {
    private enum class State { New, Starting, Ready }
    private val version = "2025-06-18"

    inner class Session(private val run: suspend (String, JSONObject) -> String) {
        private var state = State.New
        private val seen = mutableSetOf<Any>()

        suspend fun receive(frame: String): String? {
            fun error(id: Any?, code: Int, message: String) =
                obj("jsonrpc" to "2.0","id" to (id ?: JSONObject.NULL),
                    "error" to obj("code" to code, "message" to message)).toString()
            if (frame.length > 24_576) return error(null,-32600,"Frame too large")
            val request = try { parseObject(frame) } catch (_: Problem) { return error(null,-32700,"Invalid JSON") }
            val id = request.opt("id")
            val method = request.str("method")
            if (request.str("jsonrpc") != "2.0" || method.isBlank() ||
                id != null && id !is Int && id !is Long && id !is String) return error(null,-32600,"Invalid request")
            if (id == null) {
                if (method == "notifications/initialized" && state == State.Starting) state = State.Ready
                return null
            }
            if (seen.size >= 32 || !seen.add(id)) return error(id,-32600,"Invalid request ID")
            val params = if (!request.has("params")) obj() else request.optJSONObject("params")
                ?: return error(id,-32602,"Invalid parameters")
            fun success(result: JSONObject) = obj("jsonrpc" to "2.0", "id" to id, "result" to result).toString()
            if (method == "ping") return success(obj())
            if (method == "initialize") {
                if (state != State.New || params.str("protocolVersion").isEmpty() ||
                    params.optJSONObject("clientInfo") == null || params.optJSONObject("capabilities") == null)
                    return error(id,-32602,"Invalid initialization")
                state = State.Starting
                return success(obj("protocolVersion" to version, "capabilities" to obj("tools" to obj()),
                    "serverInfo" to obj("name" to name, "version" to BuildConfig.VERSION_NAME)))
            }
            if (state != State.Ready) return error(id,-32002,"Initialize first")
            return when (method) {
                "tools/list" -> success(obj("tools" to JSONArray(specs.map {
                    obj("name" to it.name, "description" to it.description, "inputSchema" to it.schema)
                })))
                "tools/call" -> {
                    val spec = specs.singleOrNull { it.name == params.str("name") }
                        ?: return error(id,-32602,"Unknown tool")
                    val raw = if (params.has("arguments")) params.optJSONObject("arguments")
                        ?: return error(id,-32602,"Invalid arguments") else obj()
                    val args = try { Validation.parse(raw.toString(), spec.schema) }
                        catch (_: Exception) { return error(id,-32602,"Invalid arguments") }
                    // Preserve status for local retry policy without exposing transport details in model text.
                    fun content(text: String, failure: Boolean, problem: Problem? = null) = success(obj("isError" to failure,
                        "_meta" to problem?.let { obj("dev.nostos/httpStatus" to it.status,
                            "dev.nostos/stage" to it.stage.ifEmpty { null }) },
                        "content" to JSONArray().put(obj("type" to "text", "text" to text))))
                    try {
                        val result = run(spec.name, args)
                        requireSafe(result.length <= 8192, "Tool result too large.")
                        content(result, false)
                    } catch (e: CancellationException) { throw e }
                    catch (e: Problem) { content(e.reason, true, e) }
                    catch (_: Exception) { content("The device tool could not complete this request.", true) }
                }
                else -> error(id,-32601,"Unknown method")
            }
        }
    }

    suspend fun call(spec: FunctionSpec, args: JSONObject, perform: suspend () -> String): String {
        var used = false
        val session = Session { tool, input ->
            requireSafe(!used && tool == spec.name && input.toString() == args.toString(), "Device tool request changed.")
            used = true
            perform()
        }
        var next = 0
        suspend fun rpc(method: String, params: JSONObject): JSONObject {
            val id = ++next
            val frame = obj("jsonrpc" to "2.0", "id" to id, "method" to method, "params" to params)
            val reply = parseObject(requireNotNull(session.receive(frame.toString())))
            requireSafe(reply.str("jsonrpc") == "2.0" && reply.number("id") == id && !reply.has("error"),
                "Device tool rejected the request.")
            return reply.getJSONObject("result")
        }
        val info = rpc("initialize", obj("protocolVersion" to version, "capabilities" to obj(),
            "clientInfo" to obj("name" to "Nostos", "version" to BuildConfig.VERSION_NAME)))
        requireSafe(info.str("protocolVersion") == version && info.getJSONObject("capabilities").has("tools"),
            "Incompatible device tool.")
        session.receive(obj("jsonrpc" to "2.0", "method" to "notifications/initialized").toString())
        val declared = rpc("tools/list", obj()).optJSONArray("tools").objects()
        requireSafe(declared.any { it.str("name") == spec.name && it.getJSONObject("inputSchema").toString() == spec.schema.toString() },
            "Device tool unavailable.")
        val result = rpc("tools/call", obj("name" to spec.name, "arguments" to args))
        val block = result.getJSONArray("content").getJSONObject(0)
        requireSafe(block.str("type") == "text", "Unexpected device tool result.")
        if (result.flag("isError") == true) throw Problem(block.str("text"),
            status = result.optJSONObject("_meta")?.number("dev.nostos/httpStatus"),
            stage = result.optJSONObject("_meta")?.str("dev.nostos/stage").orEmpty())
        return block.getString("text")
    }
}
