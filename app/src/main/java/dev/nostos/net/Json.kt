package dev.nostos.net

import com.squareup.moshi.JsonReader
import okio.Buffer
import org.json.JSONObject

/**
 * Android's JSONObject accepts some non-JSON syntax and repeated keys.
 * Check framing, depth and uniqueness before constructing any protocol object.
 */
internal fun parseObject(source: String): JSONObject {
    try {
        val reader = JsonReader.of(Buffer().writeUtf8(source))
        var remaining = 110_000
        fun read(depth: Int) {
            require(depth <= 48 && --remaining >= 0)
            when (reader.peek()) {
                JsonReader.Token.BEGIN_OBJECT -> {
                    reader.beginObject()
                    val seen = mutableSetOf<String>()
                    while (reader.hasNext()) {
                        val name = reader.nextName()
                        require(name.length <= 2048 && seen.add(name))
                        read(depth + 1)
                    }
                    reader.endObject()
                }
                JsonReader.Token.BEGIN_ARRAY -> {
                    reader.beginArray()
                    while (reader.hasNext()) read(depth + 1)
                    reader.endArray()
                }
                JsonReader.Token.BOOLEAN, JsonReader.Token.NUMBER,
                JsonReader.Token.NULL, JsonReader.Token.STRING -> reader.skipValue()
                else -> error("Unexpected JSON value")
            }
        }
        require(reader.peek() == JsonReader.Token.BEGIN_OBJECT)
        read(0)
        require(reader.peek() == JsonReader.Token.END_DOCUMENT)
        return JSONObject(source)
    } catch (_: Exception) {
        throw Problem("Invalid or overly complex JSON. Nothing was resent.")
    }
}
