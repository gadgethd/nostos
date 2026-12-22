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

    // The active turn or call can search farther into a document than the returned
    // excerpt. Only small excerpts survive closing the session, never page HTML.
    private data class Body(val requested: String, val focus: String, val text: String)
    private val bodies = linkedMapOf<String, Body>()

    fun read(url: HttpUrl, response: PageBody, focus: String): PageExcerpt {
        val key = (response.resolved ?: url).toString()
        val page = extract(url, response, focus) { text ->
            bodies.remove(key)
            bodies[key] = Body(url.toString(), focus.trim(), text.prefix(240_000))
            if (bodies.size > 4) bodies.remove(bodies.keys.first())
        }
        remember(page)
        return page
    }

    private fun active(url: HttpUrl) = bodies.entries.lastOrNull {
        it.key == url.toString() || it.value.requested == url.toString()
    }

    fun canRefocus(url: HttpUrl, focus: String): Boolean {
        val body = active(url)?.value ?: return false
        return focus.isNotBlank() && !body.focus.equals(focus.trim(), ignoreCase = true)
    }

    /** A second focus is strictly local. Missing or expired material must never trigger a GET. */
    fun refocus(url: HttpUrl, focus: String): PageExcerpt {
        val body = active(url) ?: throw Problem("This copy is no longer available.")
        val page = pages.firstOrNull { it.url == body.key } ?: throw Problem("The page is no longer available.")
        val terms = keywords(focus)
        requireSafe(terms.isNotEmpty(), "Enter search words.")
        val selected = passages(body.value.text, terms, 600, 7)
        requireSafe(score(selected, terms) > 0, "No matching passage in this copy. Try another source.")
        return bounded(page.copy(text = selected, partial = true)).also(::remember)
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
            val passage = passages(bodies[page.url]?.text ?: page.text, terms, 720, 1)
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
        return obj("scope" to "Pages read in this session and recent excerpts in this conversation", "pages_searched" to pages.size,
            "untrusted_web_results" to results).toString()
    }

    companion object {
        private val whitespace = Regex("[\\s\\p{Z}\\p{Cc}\\p{Cf}]+")
        private val words = Regex("[\\p{L}\\p{N}]+")
        private fun clean(text: String) = text.replace(whitespace, " ").trim()
        private val filler = setOf("a", "an", "at", "of", "from", "in", "it", "on", "or", "is", "to",
            "and", "are", "do", "does", "for", "that", "the", "this", "with", "was", "what", "how", "which")
        private val related = listOf(
            listOf("duration", "minutes", "minute", "lasts", "long"),
            listOf("cost", "price", "fee", "fees", "prices", "charge"),
            listOf("accessibility", "accessible", "access", "wheelchair"),
            listOf("closing", "opens", "closes", "opening", "hours")
        )
        fun snippet(text: String, query: String): String = passages(clean(text), keywords(query), 460, 1)

        private fun keywords(query: String): List<String> {
            val all = words.findAll(query.lowercase(Locale.ROOT)).map { it.value }.distinct().take(24).toList()
            val main = all.filterNot(filler::contains).ifEmpty { all }.take(12)
            return (main + related.filter { group -> group.any(main::contains) }.flatten()).distinct().take(22)
        }

        private fun matches(lower: String, term: String): Boolean {
            // Avoid a tiny word matching inside almost every English passage.
            if (term.length > 3 || term.first().code > 127) return term in lower
            var i = lower.indexOf(term)
            while (i >= 0) {
                val end = i + term.length
                if ((i == 0 || !lower[i-1].isLetterOrDigit()) &&
                    (end >= lower.length || !lower[end].isLetterOrDigit())) return true
                i = lower.indexOf(term, i + 1)
            }
            return false
        }

        private fun score(text: String, terms: List<String>): Int {
            if (terms.isEmpty()) return 0
            val lower = text.lowercase(Locale.ROOT)
            return terms.count { matches(lower, it) }
        }

        // Overlap by more than the maximum query length, then merge matching windows
        // in reading order. A word straddling a window boundary stays searchable.
        private fun passages(text: String, terms: List<String>, width: Int, count: Int): String {
            val budget = if (count == 1) width else 4800
            if (terms.isEmpty() || text.length <= budget) return text.prefix(budget)
            // Prefer rare terms and different parts of a multi-part question over
            // repeating the same navigation phrase in every selected passage.
            val frequencies = IntArray(terms.size)
            val windows = (0 until minOf(text.length, 240_000) step (width - 164)).mapNotNull { start ->
                val from = if (text[start].isLowSurrogate()) start + 1 else start
                val window = text.substring(from, minOf(from + width, text.length)).lowercase(Locale.ROOT)
                val hits = terms.indices.filter { matches(window, terms[it]) }
                hits.forEach { frequencies[it]++ }
                if (hits.isEmpty()) null else from to hits
            }.toMutableList()
            val covered = IntArray(terms.size)
            val candidates = buildList {
                repeat(minOf(count, windows.size)) {
                    val best = windows.maxBy { (_, hits) ->
                        hits.sumOf { 1.0 / (kotlin.math.sqrt(frequencies[it].toDouble()) * (1 + covered[it])) }
                    }
                    add(best.first)
                    best.second.forEach { covered[it]++ }
                    windows.remove(best)
                }
            }.sorted()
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
        fun extract(requested: HttpUrl, body: PageBody, focus: String, rememberText: ((String) -> Unit)? = null): PageExcerpt {
            val url = body.resolved ?: requested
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
            val page = bounded(PageExcerpt(url.toString(), title, selected, links, text.length > 4800))
            rememberText?.invoke(text)
            return page
        }

        private fun bounded(initial: PageExcerpt): PageExcerpt {
            var page = initial
            // Bound the encoded result too, including escaped characters and long URLs.
            while (page.data().toString().length > 7900) {
                page = if (page.links.isNotEmpty()) page.copy(links = page.links.dropLast(1))
                    else page.copy(text = page.text.prefix(page.text.length / 2), partial = true)
            }
            return page
        }
    }
}
