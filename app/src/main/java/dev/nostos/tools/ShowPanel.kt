package dev.nostos.tools

import com.squareup.moshi.JsonReader
import dev.nostos.core.ToolCard
import dev.nostos.core.obj
import dev.nostos.net.FunctionSpec
import okio.Buffer
import org.json.JSONArray

data class Option(val label: String, val value: String, val detail: String)
data class Bar(val label: String, val value: Double, val unit: String)
data class PanelData(val title: String, val markdown: String, val choices: List<Option>, val highlight: String = "",
    val bars: List<Bar> = emptyList())

/** Local presentation only. No executable content, deep links, images, intents or callbacks. */
object ShowPanel {
    const val NAME = "show_panel"
    private fun string(max: Int) = obj("type" to "string", "maxLength" to max)
    private fun required(vararg fields: String) = JSONArray(fields.toList())
    val spec get() = FunctionSpec(NAME,
        "Use only when the user asks for a panel or when a visual comparison, table, long checklist or interactive choice helps. " +
            "Answer greetings, simple questions and short requests directly without this tool. Show one panel per answer. " +
            "Use Markdown for the body, optional choices for radio buttons or bars with a common unit for a chart. " +
            "Only an explicit selection accompanies the next user turn. Finish with a brief spoken or text answer.",
        obj("type" to "object", "additionalProperties" to false,
            "properties" to obj(
                "title" to string(100),
                "markdown" to string(3600),
                "highlight" to string(60),
                "bars" to obj("type" to "array", "maxItems" to 8, "items" to obj(
                    "type" to "object", "additionalProperties" to false,
                    "properties" to obj("label" to string(60), "value" to obj("type" to "number",
                        "minimum" to 0, "maximum" to 1e12), "unit" to string(24)),
                    "required" to required("label", "value", "unit")
                )),
                "choices" to obj("type" to "array", "maxItems" to 6, "items" to obj(
                    "type" to "object", "additionalProperties" to false,
                    "properties" to obj("label" to string(60), "value" to string(100), "detail" to string(280)),
                    "required" to required("label", "value", "detail")
                ))
            ),
            "required" to required("title", "markdown")))

    private val active = Regex("""(?i)<\s*(?:/?[a-z][\w:-]*(?:\s[^<>]*)?/?|![-\w][^<>]*)>|!\[.*?]\(|(?:javascript|data|file|intent):(?://|[a-z])""")
    private fun JsonReader.text(max: Int): String {
        require(peek() == JsonReader.Token.STRING)
        val s = nextString().trim()
        require(s.length <= max && s.none { it == '\u0000' || it in '\u202A'..'\u202E' || it in '\u2066'..'\u2069' })
        require(!active.containsMatchIn(s))
        return s
    }

    fun parse(raw: String): PanelData {
        require(raw.length in 1..8192)
        val reader = JsonReader.of(Buffer().writeUtf8(raw))
        val seen = mutableSetOf<String>()
        val choices = mutableListOf<Option>()
        val bars = mutableListOf<Bar>()
        var title = ""
        var content = ""
        var highlight = ""
        reader.beginObject()
        while (reader.hasNext()) {
            val key = reader.nextName()
            require(seen.add(key))
            when (key) {
                "title" -> title = reader.text(100)
                "markdown" -> content = reader.text(3600)
                "highlight" -> highlight = reader.text(60)
                "bars" -> {
                    reader.beginArray()
                    while (reader.hasNext()) {
                        require(bars.size < 8)
                        reader.beginObject()
                        var label: String? = null
                        var unit: String? = null
                        var value: Double? = null
                        while (reader.hasNext()) when (reader.nextName()) {
                            "label" -> { require(label == null); label = reader.text(60) }
                            "unit" -> { require(unit == null); unit = reader.text(24) }
                            "value" -> {
                                require(value == null && reader.peek() == JsonReader.Token.NUMBER)
                                value = reader.nextDouble()
                            }
                            else -> error("Unknown chart field")
                        }
                        reader.endObject()
                        require(!label.isNullOrBlank() && unit != null && value != null && value in 0.0..1e12)
                        require(bars.all { it.unit == unit && it.label != label })
                        bars.add(Bar(label, value, unit))
                    }
                    reader.endArray()
                }
                "choices" -> {
                    reader.beginArray()
                    while (reader.hasNext()) {
                        require(choices.size < 6)
                        reader.beginObject()
                        val item = mutableMapOf<String, String>()
                        while (reader.hasNext()) {
                            val f = reader.nextName()
                            require(f !in item)
                            item[f] = reader.text(when (f) {
                                "label" -> 60
                                "value" -> 100
                                "detail" -> 280
                                else -> error("Unknown option field")
                            })
                        }
                        reader.endObject()
                        require(item.size == 3 && !item["label"].isNullOrBlank())
                        choices.add(Option(item.getValue("label"), item.getValue("value"), item.getValue("detail")))
                    }
                    reader.endArray()
                }
                else -> error("Unknown panel field")
            }
        }
        reader.endObject()
        require(reader.peek() == JsonReader.Token.END_DOCUMENT && title.isNotBlank() && content.isNotBlank())
        require(choices.distinctBy { it.label }.size == choices.size)
        require(highlight.isEmpty() || choices.any { it.label == highlight })
        return PanelData(title, content, choices, highlight, bars)
    }

    fun from(card: ToolCard): PanelData? =
        if (card.name == NAME && card.stage == "Completed" && !card.server)
            runCatching { parse(card.arguments) }.getOrNull() else null
}
