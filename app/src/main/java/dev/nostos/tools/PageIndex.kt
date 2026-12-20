package dev.nostos.tools

import dev.nostos.core.*
import dev.nostos.net.*
import java.util.Locale
import okhttp3.HttpUrl
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup

/** A length budget is measured in UTF-16 units. Never split a supplementary character. */
private fun String.prefix(limit: Int): String {
    val end = minOf(length, limit)
    return if (end > 0 && this[end - 1].isHighSurrogate()) substring(0, end - 1) else substring(0, end)
}

internal data class PageExcerpt(
    val url: String, val title: String, val text: String,
    val links: List<Pair<String, String>> = emptyList(), val partial: Boolean = false,
) {
    fun data() = obj("source" to url, "title" to title, "excerpt" to text, "partial" to partial,
        "links" to JSONArray(links.map { (label, target) -> obj("label" to label, "url" to target) }))

    companion object {
        fun restore(card: ToolCard): PageExcerpt? {
            if (card.server || card.stage != "Completed" || card.name !in setOf(DeviceMcp.READ, DeviceMcp.WIKI) ||
                card.result.length !in 1..8192) return null
            return runCatching { read(parseObject(card.result).getJSONObject("untrusted_web_content")) }.getOrNull()
        }

        fun read(saved: JSONObject): PageExcerpt {
            val url = PublicWeb.address(saved.str("source")).toString()
            val links = saved.optJSONArray("links").objects().take(5).mapNotNull { entry ->
                val target = runCatching { PublicWeb.address(entry.str("url")) }.getOrNull() ?: return@mapNotNull null
                entry.str("label").prefix(90) to target.toString()
            }
            return PageExcerpt(url, saved.str("title").prefix(160), saved.getString("excerpt").prefix(4800),
                links, saved.flag("partial") == true)
        }
    }
}

internal data class PageMatches(val searched: Int, val matches: List<PageExcerpt>) {
    companion object {
        fun restore(card: ToolCard): PageMatches? {
            if (card.server || card.stage != "Completed" || card.name != DeviceMcp.SEARCH ||
                card.result.length !in 1..8192) return null
            return runCatching {
                val saved = parseObject(card.result)
                val searched = saved.getInt("pages_searched")
                val items = saved.getJSONArray("untrusted_web_results")
                require(searched in 0..24 && items.length() <= minOf(5, searched))
                PageMatches(searched, items.objects().map { PageExcerpt.read(it) })
            }.getOrNull()
        }
    }
}

/** The only persistent source is a completed local tool receipt in this conversation. */
internal class PageIndex(private val history: List<Message>) {
    private val pages by lazy {
        history.asReversed().asSequence().filter { it.role == Role.Assistant }
            .flatMap { it.cards.asReversed().asSequence() }.mapNotNull(PageExcerpt::restore)
            .distinctBy { it.url }.take(24).toMutableList()
    }

    fun remember(page: PageExcerpt) {
        pages.removeAll { it.url == page.url }
        pages.add(0, page)
        if (pages.size > 24) pages.removeAt(pages.lastIndex)
    }

    fun search(query: String): String {
        val terms = keywords(query)
        requireSafe(terms.isNotEmpty(), "Enter search words.")
        val matches = pages.mapNotNull { page ->
            val passage = passages(page.text, terms, 420, 1)
            val relevance = score(page.title, terms) * 2 + score(passage, terms)
            if (relevance == 0) null else relevance to page.copy(text = passage, links = emptyList(), partial = true)
        }.sortedByDescending { it.first }.take(5)
        val results = JSONArray()
        var length = 0
        for ((_, match) in matches) {
            val record = match.data()
            val size = record.toString().length
            if (length + size <= 7500) {
                results.put(record)
                length += size
            }
        }
        return obj("scope" to "Recent web excerpts in this conversation", "pages_searched" to pages.size,
            "untrusted_web_results" to results).toString()
    }

    companion object {
        private val whitespace = Regex("[\\s\\p{Z}\\p{Cc}\\p{Cf}]+")
        private val words = Regex("[\\p{L}\\p{N}]+")
        private fun clean(text: String) = text.replace(whitespace, " ").trim()
        private fun keywords(query: String) = words.findAll(query.lowercase(Locale.ROOT))
            .map { it.value }.distinct().take(12).toList()
        private fun score(text: String, terms: List<String>): Int {
            if (terms.isEmpty()) return 0
            val lower = text.lowercase(Locale.ROOT)
            return terms.count { it in lower }
        }

        // Overlap by more than the maximum query length, then merge matching windows
        // in reading order. A word straddling a window boundary stays searchable.
        private fun passages(text: String, terms: List<String>, width: Int, count: Int): String {
            val budget = if (count == 1) width else 4800
            if (terms.isEmpty() || text.length <= budget) return text.prefix(budget)
            val candidates = (0 until minOf(text.length, 240_000) step (width - 164)).mapNotNull { start ->
                val from = if (text[start].isLowSurrogate()) start + 1 else start
                val until = minOf(from + width, text.length)
                val rank = score(text.substring(from, until), terms)
                if (rank == 0) null else from to rank
            }.sortedByDescending { it.second }.take(count).map { it.first }.sorted()
            if (candidates.isEmpty()) return text.prefix(budget)
            return buildString {
                var end = 0
                for (start in candidates) {
                    if (isNotEmpty() && start > end) append(" … ")
                    val next = minOf(start + width, text.length)
                    append(text, maxOf(start, end), next)
                    if (lastOrNull()?.isHighSurrogate() == true) deleteCharAt(lastIndex)
                    end = if (text[next - 1].isHighSurrogate()) next - 1 else next
                }
            }.prefix(budget)
        }

        /** Parse a response string only. No browser, script engine, subresource requests or link traversal. */
        fun extract(url: HttpUrl, body: PageBody, focus: String): PageExcerpt {
            val terms = keywords(focus)
            var title = url.host
            var links = emptyList<Pair<String, String>>()
            val source = if (!body.html) body.text else {
                val doc = Jsoup.parse(body.text)
                doc.select("script,style,template,noscript,iframe,object,embed,svg,canvas,form,nav,footer,base," +
                    "[hidden],[aria-hidden=true],input,textarea,button,select").remove()
                doc.select("[style]").filter { element ->
                    val style = element.attr("style").lowercase(Locale.ROOT).replace(whitespace, "")
                    "display:none" in style || "visibility:hidden" in style
                }.forEach { it.remove() }
                title = clean(doc.title()).prefix(160).ifBlank { url.host }
                val content = doc.selectFirst("main,article,[role=main]") ?: doc.body()
                links = content.select("a[href]").asSequence().take(240).mapNotNull { anchor ->
                    val raw = anchor.attr("href")
                    if (raw.isBlank() || raw.startsWith('#') || raw.length > 384) return@mapNotNull null
                    val label = clean(anchor.text()).prefix(90).takeIf { it.isNotBlank() } ?: return@mapNotNull null
                    val target = url.resolve(raw)?.toString()?.takeIf { it.length <= 300 } ?: return@mapNotNull null
                    val link = runCatching { PublicWeb.address(target) }.getOrNull() ?: return@mapNotNull null
                    if (link == url) null else label to link.toString()
                }.distinctBy { it.second }.sortedByDescending { score(it.first, terms) }.take(5).toList()
                content.text()
            }
            val text = clean(source)
            requireSafe(text.isNotBlank(), "No readable text found. This page may require a browser.")
            val selected = passages(text, terms, 600, 7)
            var page = PageExcerpt(url.toString(), title, selected, links, text.length > 4800)
            // Bound the encoded result too, including escaped characters and long URLs.
            while (page.data().toString().length > 7900) {
                page = if (page.links.isNotEmpty()) page.copy(links = page.links.dropLast(1))
                    else page.copy(text = page.text.prefix(page.text.length / 2), partial = true)
            }
            return page
        }
    }
}
