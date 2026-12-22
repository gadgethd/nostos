package dev.nostos.tools

import dev.nostos.core.*
import dev.nostos.net.*
import okhttp3.HttpUrl

internal data class Source(
    val address: HttpUrl, val title: String, val snippet: String = "", val excerpt: PageExcerpt? = null,
    val dated: String = ""
)

/** The model can mention an address, but only a completed phone lookup can add it to Sources. */
internal data class WebEvidence(val sources: List<Source>, val unmatchedLinks: Boolean) {
    val read get() = sources.count { it.excerpt != null }

    // Bind a Markdown link to an actual phone result. An unmatched URL is never interactive.
    private val byUrl by lazy {
        sources.associateBy { canonical(it.address.toString()) ?: it.address.toString().trimEnd('/') }
    }
    fun reviewed(destination: String): Source? {
        val key = canonical(destination) ?: return null
        return byUrl[key]
    }

    companion object {
        private val url = Regex("""https?://[^\s<>"\[\]]+""", RegexOption.IGNORE_CASE)
        private fun canonical(value: String): String? =
            WebQuery.sourceUrl(value)?.toString()?.trimEnd('/')

        fun collect(message: Message): WebEvidence {
            val list = linkedMapOf<String, Source>()
            for (card in message.cards) {
                if (card.server || card.stage != "Completed" || card.result.length !in 1..8192) continue
                if (card.name == Ability.Web.tool) {
                    val result = runCatching { parseObject(card.result) }.getOrNull() ?: continue
                    for (entry in result.optJSONArray("untrusted_search_results").objects().take(7)) {
                        val link = WebQuery.sourceUrl(entry.str("url")) ?: continue
                        list.putIfAbsent(link.toString().trimEnd('/'), Source(link, entry.str("title").clean(150),
                            entry.str("snippet").clean(460), dated = entry.str("date").clean(48)))
                    }
                } else {
                    val pages = PageExcerpt.restore(card)?.let { listOf(it) } ?: PageMatches.restore(card)?.matches ?: continue
                    for (page in pages) {
                        val link = runCatching { PublicWeb.address(page.url) }.getOrNull() ?: continue
                        val key = canonical(page.url) ?: link.toString().trimEnd('/')
                        list[key] = Source(link, page.title, excerpt = page)
                    }
                }
            }
            if (list.isEmpty()) return WebEvidence(emptyList(), false)
            val mentions = url.findAll(message.text).take(64).map { match ->
                val address = match.value.trimEnd('.', ',', ';', '!', '?', ':', '\'', '’', '”')
                // A link to a page whose slug ends with a parenthesis is valid too.
                val key = canonical(address)
                if (key != null && key in list) key else canonical(address.trimEnd(')'))
            }.toList()
            val order = mentions.filterNotNull().distinct()
            val sources = list.entries.sortedBy { (key, item) ->
                order.indexOf(key).takeIf { it >= 0 } ?: if (item.excerpt != null) 65 else 66
            }.map { it.value }
            return WebEvidence(sources, mentions.any { it == null || it !in list })
        }
    }
}
