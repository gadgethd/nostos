package dev.nostos.tools

import dev.nostos.core.*
import dev.nostos.net.*
import okhttp3.HttpUrl
import org.json.JSONObject

/**
 * Short citations are scoped to a single text response. Annotate only trusted fields in
 * successful device receipts, never a server tool, a page's outbound links or its body.
 * Wire-only annotations leave stored receipts and later turns untouched.
 */
internal class WebReferences {
    private val numbers = linkedMapOf<HttpUrl, Int>()
    private val annotated = mutableMapOf<String, ToolCard>()

    fun forPrompt(card: ToolCard): ToolCard {
        if (card.server || card.stage != "Completed" || card.result.length !in 1..8192) return card
        annotated[card.id]?.let { return it }
        if (card.name !in webTools) return card
        val json = runCatching { parseObject(card.result) }.getOrNull() ?: return card
        fun cite(entry: JSONObject, key: String) {
            val address = runCatching { PublicWeb.address(entry.str(key)) }.getOrNull() ?: return
            val number = numbers.getOrPut(address) { numbers.size + 1 }
            entry.put("cite", "[S$number]")
        }
        when (card.name) {
            Ability.Web.tool -> json.optJSONArray("untrusted_search_results").objects().take(7).forEach { cite(it, "url") }
            DeviceMcp.READ, DeviceMcp.WIKI -> json.optJSONObject("untrusted_web_content")?.let { cite(it, "source") }
            DeviceMcp.SEARCH -> json.optJSONArray("untrusted_web_results").objects().take(5).forEach { cite(it, "source") }
        }
        return card.copy(result = json.toString()).also { annotated[card.id] = it }
    }

    /** Keep the prefix before each tool call byte-for-byte for transcript reconstruction. */
    fun resolve(message: Message): Message {
        if (numbers.isEmpty()) return message
        val offset = message.cards.maxOfOrNull { it.offset }?.coerceIn(0, message.text.length) ?: 0
        val links = numbers.keys.toList()
        var count = 0
        val text = marker.replace(message.text.substring(offset)) { token ->
            val n = token.groups[3]?.value?.toIntOrNull()
            if (n == null || ++count > 64) return@replace token.value
            val previous = token.value.substringBeforeLast("[S")
            val url = links.getOrNull(n - 1) ?: return@replace "$previous[source unavailable]"
            // A model may supply both a Markdown link and its marker. Merge only exact destinations.
            val supplied = token.groups[2]?.value
            val same = supplied != null && WebQuery.sourceUrl(supplied) == url
            val label = if (same) token.groupValues[1] else url.host.removePrefix("www.")
            val address = url.toString()
            val destination = if ('(' in address || ')' in address) "<$address>" else address
            previous.takeUnless { same }.orEmpty() + "[$label]($destination)"
        }
        return message.copy(text = message.text.take(offset) + text)
    }

    companion object {
        private val webTools = setOf(Ability.Web.tool, DeviceMcp.READ, DeviceMcp.WIKI, DeviceMcp.SEARCH)
        private val marker = Regex("""```[\s\S]*?(?:```|\z)|`[^`\n]*`|(?<![!\\])(?:\[([^\[\]\r\n]{1,220})\]\((https://[^\s)]{1,1500})\)[ \t]{0,12})?\[S([1-9][0-9]?)\](?!\(|:[ \t]*https?://)""")
    }
}
