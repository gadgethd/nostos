package dev.nostos.tools

import com.squareup.moshi.JsonReader
import dev.nostos.core.*
import dev.nostos.net.*
import java.math.BigDecimal
import java.math.MathContext
import java.security.MessageDigest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject

data class Approval(val card: ToolCard, val destination: String? = null, val webHost: String? = null)
typealias Approve = suspend (Approval) -> Boolean

object Validation {
    private val toolName = Regex("[a-zA-Z][a-zA-Z0-9_-]{0,52}")
    private val primitive = setOf("string", "number", "integer", "boolean")
    private val supported = setOf("type", "description", "title", "enum", "minimum", "maximum", "maxLength", "minLength")
    fun supportedTool(name: String, schema: JSONObject): Boolean {
        if (!toolName.matches(name) || schema.str("type") != "object" ||
            schema.toString().length > 4096 || schema.has("additionalProperties") && schema.flag("additionalProperties") != false) return false
        if (schema.keys().asSequence().any { it !in setOf("type", "properties", "required", "additionalProperties", "title", "description", schemaKey) }) return false
        val properties = schema.optJSONObject("properties") ?: return false
        if (properties.length() > 16) return false
        if (schema.has("required")) {
            val required = schema.optJSONArray("required") ?: return false
            if (required.strings().distinct().size != required.length() || required.strings().any { !properties.has(it) }) return false
        }
        return properties.keys().asSequence().all { key ->
            val prop = properties.optJSONObject(key) ?: return@all false
            val type = prop.str("type")
            if (!toolName.matches(key) || type !in primitive || prop.keys().asSequence().any { it !in supported }) return@all false
            if (prop.has("enum") && (prop.optJSONArray("enum")?.length() ?: 0) < 1) return@all false
            if (listOf("minimum", "maximum").any { prop.has(it) &&
                    (type !in setOf("number", "integer") || prop.opt(it) !is Number) }) return@all false
            listOf("minLength", "maxLength").none { field ->
                prop.has(field) && (type != "string" || prop.number(field) == null ||
                    prop.getDouble(field) != prop.getInt(field).toDouble() || prop.getInt(field) < 0)
            }
        }
    }
    private const val schemaKey = "\$schema"

    /** Strict JSON, flat primitive arguments only. Reject unknown and repeated keys before consent. */
    fun parse(raw: String, schema: JSONObject): JSONObject {
        require(raw.length <= 8192)
        val reader = JsonReader.of(Buffer().writeUtf8(raw))
        val props = schema.getJSONObject("properties")
        val args = sortedMapOf<String, Any>()
        reader.beginObject()
        while (reader.hasNext()) {
            val key = reader.nextName()
            require(key !in args)
            val field = props.getJSONObject(key)
            val value: Any = when (field.getString("type")) {
                "number", "integer" -> {
                    require(reader.peek() == JsonReader.Token.NUMBER)
                    val n = reader.nextDouble()
                    require(n.isFinite() && kotlin.math.abs(n) <= 1e15)
                    require(n >= field.optDouble("minimum", -1e15) && n <= field.optDouble("maximum", 1e15))
                    if (field.str("type") == "integer") {
                        require(n.toLong().toDouble() == n)
                        n.toLong()
                    } else n
                }
                "string" -> {
                    require(reader.peek() == JsonReader.Token.STRING)
                    reader.nextString().also {
                        require(it.length in field.optInt("minLength", 0)..minOf(4096, field.optInt("maxLength", 4096)))
                        require(it.none { c -> (c.isISOControl() && c !in "\n\r\t") || c in '\u202A'..'\u202E' || c in '\u2066'..'\u2069' })
                    }
                }
                "boolean" -> reader.nextBoolean()
                else -> error("Unsupported type")
            }
            field.optJSONArray("enum")?.let { allowed ->
                require((0 until allowed.length()).any { i ->
                    val a = allowed.opt(i)
                    if (a is Number && value is Number) a.toDouble() == value.toDouble() else a == value
                })
            }
            args[key] = value
        }
        reader.endObject()
        require(reader.peek() == JsonReader.Token.END_DOCUMENT)
        require(schema.optJSONArray("required").strings().all { args.containsKey(it) })
        return JSONObject().apply { args.forEach { (k, v) -> put(k, v) } }
    }
}

object Calculator {
    val spec get() = FunctionSpec("calculator", "Compute a single arithmetic operation on numbers a and b.",
        obj("type" to "object", "properties" to obj(
            "a" to obj("type" to "number"), "b" to obj("type" to "number"),
            "operation" to obj("type" to "string", "enum" to JSONArray(listOf("add", "subtract", "multiply", "divide")))),
            "required" to JSONArray(listOf("a", "b", "operation")), "additionalProperties" to false))

    fun run(args: JSONObject): String {
        val a = BigDecimal.valueOf(args.getDouble("a"))
        val b = BigDecimal.valueOf(args.getDouble("b"))
        val result = when (args.getString("operation")) {
            "add" -> a + b
            "subtract" -> a - b
            "multiply" -> a * b
            "divide" -> {
                require(b.compareTo(BigDecimal.ZERO) != 0)
                a.divide(b, MathContext.DECIMAL64)
            }
            else -> error("Invalid operation")
        }
        return result.stripTrailingZeros().toPlainString()
    }
}

class ToolKit internal constructor(
    private val controls: Controls,
    private val connection: McpConnection?,
    private val mcp: McpClient,
    private val approve: Approve,
    private val claim: (String, String) -> Boolean,
    private val device: DeviceMcp,
    private val yolo: Boolean = false,
    private val stillAllowed: (String) -> Boolean = { true },
    private val display: suspend (ToolCard) -> Unit = {},
) {
    constructor(controls: Controls, connection: McpConnection?, mcp: McpClient, approve: Approve,
        claim: (String, String) -> Boolean) : this(controls, connection, mcp, approve, claim,
        DeviceMcp(controls, emptyList(), mcp.transport::page))

    private val external = connection?.tools.orEmpty().filter { it.identity in controls.remoteTools }.associateBy { "mcp_" + it.name }
    val specs: List<FunctionSpec> = buildList {
        addAll(device.specs)
        if (controls.panel != Permission.Off) add(ShowPanel.spec)
        external.forEach { (name, tool) -> add(FunctionSpec(name, tool.description, JSONObject(tool.schema))) }
    }

    suspend fun execute(turn: String, card: ToolCard): ToolCard {
        fun denied(message: String, stage: String = "Blocked") = card.copy(result = obj("error" to message).toString(), stage = stage)
        val spec = specs.firstOrNull { it.name == card.name } ?: return denied("Tool not enabled")
        val panel = card.name == ShowPanel.NAME
        val args = try {
            if (panel) { ShowPanel.parse(card.arguments); JSONObject(card.arguments) }
            else Validation.parse(card.arguments, spec.schema)
        } catch (_: Exception) {
            return denied("Invalid arguments")
        }
        val remote = external[card.name]
        val page = try { device.destination(card.name, args) }
            catch (e: Problem) { return denied(e.reason) }
        if (!panel && !stillAllowed(card.name)) return denied("Permission changed")
        if (!panel && !yolo) {
            val allowed = withTimeoutOrNull(90_000) {
                val destination = page?.toString() ?: if (remote != null) connection?.url else null
                approve(Approval(card.copy(arguments = args.toString(2)), destination, page?.host))
            }
            if (allowed != true) return denied(if (allowed == null) "Approval expired" else "User denied", "Denied")
        }
        currentCoroutineContext().ensureActive()
        if (!panel && !stillAllowed(card.name)) return denied("Permission changed")
        return try {
            if (panel) {
                card.copy(result = obj("displayed" to true, "selection" to "local_only").toString(),
                    stage = "Completed").also { display(it) }
            } else if (remote == null) {
                if (page != null && !claim(turn, fingerprint("web\n$page"))) {
                    return denied("This page was already requested for this turn.")
                }
                val result = withTimeoutOrNull(18_000) { device.call(spec, args, page) }
                    ?: return denied("Device tool timed out. Nothing was retried.")
                card.copy(result = result, stage = "Completed")
            } else {
                val target = requireNotNull(connection)
                val digest = fingerprint(target.url + "\n" + remote.name + "\n" + args)
                if (!claim(turn, digest)) return denied("Previously attempted. Check the external service before retrying.")
                val result = withTimeoutOrNull(20_000) { mcp.call(target, remote, args) }
                    ?: return denied("Timed out. External action may have run.", "Unconfirmed")
                card.copy(result = result, stage = "Completed")
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            when {
                remote != null -> denied("External tool failed. The action may have run.", "Unconfirmed")
                card.name == "calculator" -> denied("Could not calculate. Check numbers and divisor.")
                e is Problem -> denied(e.reason)
                else -> denied("Device tool unavailable. Nothing was retried.")
            }
        }
    }

    private fun fingerprint(text: String) = MessageDigest.getInstance("SHA-256")
        .digest(text.toByteArray()).joinToString("") { "%02x".format(it) }
}
