package dev.nostos.tools

import com.squareup.moshi.JsonReader
import dev.nostos.core.ToolCard
import dev.nostos.core.obj
import dev.nostos.net.FunctionSpec
import okio.Buffer
import org.json.JSONArray

data class Option(val label: String, val value: String, val detail: String)
data class PanelData(val title: String, val markdown: String, val choices: List<Option>)

/** Local presentation only. No executable content, deep links, images, intents or callbacks. */
object ShowPanel {
    const val NAME = "show_panel"
    private fun string(max: Int) = obj("type" to "string", "maxLength" to max)
    private fun required(vararg fields: String) = JSONArray(fields.toList())
    val spec get() = FunctionSpec(NAME,
        "Display a rich reference panel while answering. Use for comparisons, tables, steps or interactive options. " +
            "Use Markdown for the body and optional choices for local radio buttons with details. " +
            "Selections stay local. Give a brief spoken or text answer after the tool result.",
        obj("type" to "object", "additionalProperties" to false,
            "properties" to obj(
                "title" to string(100),
                "markdown" to string(3600),
                "choices" to obj("type" to "array", "maxItems" to 6, "items" to obj(
                    "type" to "object", "additionalProperties" to false,
                    "properties" to obj("label" to string(60), "value" to string(100), "detail" to string(280)),
                    "required" to required("label", "value", "detail")
                ))
            ),
            "required" to required("title", "markdown")))

    private fun JsonReader.text(max: Int): String {
        require(peek() == JsonReader.Token.STRING)
        val s = nextString().trim()
        require(s.length <= max && s.none { it == '\u0000' || it in '\u202A'..'\u202E' || it in '\u2066'..'\u2069' })
        return s
    }

    fun parse(raw: String): PanelData {
        require(raw.length in 1..8192)
        val reader = JsonReader.of(Buffer().writeUtf8(raw))
        val seen = mutableSetOf<String>()
        val choices = mutableListOf<Option>()
        var title = ""
        var content = ""
        reader.beginObject()
        while (reader.hasNext()) {
            val key = reader.nextName()
            require(seen.add(key))
            when (key) {
                "title" -> title = reader.text(100)
                "markdown" -> content = reader.text(3600)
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
        return PanelData(title, content, choices)
    }

    fun from(card: ToolCard): PanelData? =
        if (card.name == NAME && card.stage == "Completed" && !card.server)
            runCatching { parse(card.arguments) }.getOrNull() else null
}
