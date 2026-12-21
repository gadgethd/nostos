package dev.nostos.tools

import com.squareup.moshi.JsonReader
import dev.nostos.core.*
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject

/** A bounded JSON Schema subset. Reject unsupported assertions at discovery, before granting access. */
object Validation {
    private val toolName = Regex("[A-Za-z0-9_][A-Za-z0-9_.-]{0,99}")
    private val common = setOf("type", "description", "title", "default", "examples", "\$schema")
    // Match a small allowlist of fixed date and currency code shapes only.
    // Never compile a regular expression supplied by an MCP server.
    private const val DATE_PATTERN = """^\d{4}-\d{2}-\d{2}$"""
    private const val CODE_PATTERN = """^[A-Za-z0-9]{3,5}$"""
    private val patterns = mapOf(DATE_PATTERN to Regex(DATE_PATTERN), CODE_PATTERN to Regex(CODE_PATTERN))
    private val strings = setOf("enum", "maxLength", "minLength", "pattern")
    private val numeric = setOf("enum", "minimum", "maximum", "exclusiveMinimum", "exclusiveMaximum")
    private val arrays = setOf("items", "minItems", "maxItems")
    private val objects = setOf("properties", "required", "additionalProperties")

    fun supportedTool(name: String, schema: JSONObject): Boolean =
        toolName.matches(name) && schema.str("type") == "object" &&
            schema.toString().length <= 8192 && supports(schema, 0)

    /**
     * Inline only direct references to local enum definitions. Never resolve a URL or follow
     * a recursive reference. Store and re-check the same expanded contract the model receives.
     */
    internal fun reviewedSchema(name: String, input: JSONObject): JSONObject? {
        if (input.toString().length > 8192) return null
        val copy = JSONObject(input.toString())
        if (input.has("\$defs")) {
            val defs = copy.remove("\$defs") as? JSONObject ?: return null
            var remaining = 8192
            fun expand(field: JSONObject, depth: Int): JSONObject? {
                if (depth > 8) return null
                if (field.has("\$ref")) {
                    val ref = field.str("\$ref")
                    val key = ref.removePrefix("#/\$defs/")
                    if (field.length() != 1 || key == ref || !toolName.matches(key)) return null
                    val value = defs.optJSONObject(key) ?: return null
                    if (value.str("type") != "string" || !value.has("enum") || !supports(value, 0)) return null
                    remaining -= value.toString().length
                    return value.takeIf { remaining >= 0 }
                }
                field.optJSONObject("properties")?.let { props ->
                    for (key in props.keys().asSequence().toList()) {
                        val child = props.optJSONObject(key) ?: return null
                        props.put(key, expand(child, depth + 1) ?: return null)
                    }
                }
                field.optJSONObject("items")?.let { field.put("items", expand(it, depth + 1) ?: return null) }
                field.optJSONArray("anyOf")?.let { branches ->
                    for (i in 0 until branches.length()) {
                        val child = branches.optJSONObject(i) ?: return null
                        branches.put(i, expand(child, depth + 1) ?: return null)
                    }
                }
                return field
            }
            expand(copy, 0) ?: return null
        }
        if (!copy.has("properties")) copy.put("properties", obj())
        return copy.takeIf { supportedTool(name, it) }
    }

    /** Some tools accept one name or an array of names. Their JSON types are disjoint. */
    private fun oneOrMany(field: JSONObject): List<JSONObject>? {
        val options = field.optJSONArray("anyOf") ?: return null
        if (options.length() != 2 || field.keys().asSequence().any {
                it !in setOf("anyOf", "title", "description", "default", "examples") }) return null
        val branches = options.objects()
        return branches.takeIf { it.map { option -> option.str("type") }.toSet() == setOf("string", "array") }
    }

    /** Optional fields in SDK-generated schemas sometimes use a union with null. */
    private fun nullable(field: JSONObject): JSONObject? {
        if (field.has("anyOf")) {
            val branches = field.optJSONArray("anyOf")?.objects() ?: return null
            if (branches.size != 2 || field.getJSONArray("anyOf").length() != 2 ||
                field.keys().asSequence().any { it !in setOf("anyOf", "title", "description", "default", "examples") } ||
                branches.none { it.str("type") == "null" && it.length() == 1 }) return null
            return branches.singleOrNull { it.str("type") in setOf("string", "number", "integer", "boolean", "array", "object") }
        }
        val types = field.optJSONArray("type") ?: return null
        if (types.length() != 2 || types.strings().size != 2 || "null" !in types.strings()) return null
        val type = types.strings().singleOrNull { it != "null" } ?: return null
        return JSONObject(field.toString()).put("type", type)
    }

    private fun supports(raw: JSONObject, depth: Int): Boolean {
        if (depth > 3) return false
        oneOrMany(raw)?.let { return it.all { branch -> supports(branch, depth) } }
        val field = nullable(raw) ?: raw
        val type = field.str("type")
        val allowed = when (type) {
            "object" -> objects
            "array" -> arrays
            "string" -> strings
            "boolean" -> setOf("enum")
            "number", "integer" -> numeric
            else -> return false
        }
        if (field.keys().asSequence().any { it !in common && it !in allowed }) return false
        if (field.has("enum") && (field.optJSONArray("enum")?.length() ?: 0) !in 1..128) return false
        return when (type) {
            "object" -> {
                if (field.has("additionalProperties") && field.flag("additionalProperties") != false) return false
                val props = if (field.has("properties")) field.optJSONObject("properties") ?: return false else obj()
                if (props.length() > 24) return false
                if (field.has("required")) {
                    val required = field.optJSONArray("required") ?: return false
                    if (required.strings().distinct().size != required.length() ||
                        required.strings().any { !props.has(it) }) return false
                }
                props.keys().asSequence().all { key ->
                    toolName.matches(key) && props.optJSONObject(key)?.let { supports(it, depth + 1) } == true
                }
            }
            "array" -> bounds(field, "minItems", "maxItems", 32) &&
                field.optJSONObject("items")?.let { supports(it, depth + 1) } == true
            "string" -> bounds(field, "minLength", "maxLength", 4096) &&
                (!field.has("pattern") || field.str("pattern") in patterns)
            "number", "integer" -> numeric.filter { it != "enum" }.none {
                field.has(it) && (field.opt(it) !is Number || !field.getDouble(it).isFinite())
            }
            else -> true
        }
    }

    private fun bounds(field: JSONObject, min: String, max: String, limit: Int): Boolean =
        listOf(min, max).all { key ->
            !field.has(key) || field.opt(key) is Number && field.getInt(key) >= 0 &&
                field.getInt(key).toDouble() == field.getDouble(key)
        } && field.optInt(min, 0) <= minOf(field.optInt(max, limit), limit)

    /** Keep typed values and canonical object ordering for approval, dispatch and replay protection. */
    fun parse(raw: String, schema: JSONObject): JSONObject {
        require(raw.length <= 8192)
        val reader = JsonReader.of(Buffer().writeUtf8(raw))
        var budget = 256
        fun read(field: JSONObject, depth: Int): Any {
            require(depth <= 3 && --budget >= 0)
            val branch = nullable(field)
            if (branch != null && reader.peek() == JsonReader.Token.NULL) {
                field.optJSONArray("enum")?.let { allowed ->
                    require((0 until allowed.length()).any { allowed.isNull(it) })
                }
                reader.nextNull<Unit>()
                return JSONObject.NULL
            }
            val rule = branch ?: oneOrMany(field)?.single {
                it.str("type") == if (reader.peek() == JsonReader.Token.BEGIN_ARRAY) "array" else "string"
            } ?: field
            val value: Any = when (rule.getString("type")) {
                "object" -> {
                    val props = rule.optJSONObject("properties") ?: obj()
                    val args = sortedMapOf<String, Any>()
                    reader.beginObject()
                    while (reader.hasNext()) {
                        val key = reader.nextName()
                        require(key !in args)
                        args[key] = read(props.getJSONObject(key), depth + 1)
                    }
                    reader.endObject()
                    require(rule.optJSONArray("required").strings().all(args::containsKey))
                    JSONObject().apply { args.forEach { (k, v) -> put(k, v) } }
                }
                "array" -> {
                    val result = JSONArray()
                    val itemType = rule.getJSONObject("items")
                    reader.beginArray()
                    while (reader.hasNext()) {
                        require(result.length() < minOf(32, rule.optInt("maxItems", 32)))
                        result.put(read(itemType, depth + 1))
                    }
                    reader.endArray()
                    require(result.length() >= rule.optInt("minItems", 0))
                    result
                }
                "number", "integer" -> {
                    require(reader.peek() == JsonReader.Token.NUMBER)
                    val n = reader.nextDouble()
                    require(n.isFinite() && kotlin.math.abs(n) <= 1e15)
                    require(n >= rule.optDouble("minimum", -1e15) && n <= rule.optDouble("maximum", 1e15))
                    require(n > rule.optDouble("exclusiveMinimum", Double.NEGATIVE_INFINITY) &&
                        n < rule.optDouble("exclusiveMaximum", Double.POSITIVE_INFINITY))
                    if (rule.str("type") == "integer") {
                        require(n.toLong().toDouble() == n)
                        n.toLong()
                    } else n
                }
                "string" -> {
                    require(reader.peek() == JsonReader.Token.STRING)
                    reader.nextString().also {
                        if (rule.has("pattern")) require(patterns[rule.str("pattern")]?.matches(it) == true)
                        require(it.length in rule.optInt("minLength", 0)..minOf(4096, rule.optInt("maxLength", 4096)))
                        require(it.none { c -> (c.isISOControl() && c !in "\n\r\t") ||
                            c in '\u202A'..'\u202E' || c in '\u2066'..'\u2069' })
                    }
                }
                "boolean" -> reader.nextBoolean()
                else -> error("Unsupported type")
            }
            rule.optJSONArray("enum")?.let { allowed ->
                require((0 until allowed.length()).any { i ->
                    val a = allowed.opt(i)
                    if (a is Number && value is Number) a.toDouble() == value.toDouble() else a == value
                })
            }
            return value
        }
        val result = read(schema, 0)
        require(reader.peek() == JsonReader.Token.END_DOCUMENT)
        return result as JSONObject
    }
}
