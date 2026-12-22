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
    private data class Link(val label: String, val target: HttpUrl, val navigation: Boolean)
    private data class Body(val requested: String, val focus: String, val text: String, val links: List<Link>)
    private val bodies = linkedMapOf<String, Body>()

    fun read(url: HttpUrl, response: PageBody, focus: String): PageExcerpt {
        val key = (response.resolved ?: url).toString()
        val page = parse(url, response, focus) { text, links ->
            bodies.remove(key)
            bodies[key] = Body(url.toString(), focus.trim(), text.prefix(240_000), links)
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
        val links = rankLinks(body.value.links, terms)
        val inText = score(selected, terms) > 0
        requireSafe(inText || body.value.links.any { it.relevance(terms) > 0 },
            "No matching passage in this copy. Try another source.")
        // A navigation label is a lead. Never present it as a passage from the target page.
        return bounded(page.copy(text = if (inText) selected else page.text, links = links, partial = true)).also(::remember)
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

        private fun matchOffset(text: String, term: String, ignoreCase: Boolean = false): Int {
            var i = text.indexOf(term, ignoreCase = ignoreCase)
            // Avoid a tiny word matching inside almost every English passage.
            if (term.length > 3 || term.first().code > 127) return i
            while (i >= 0) {
                val end = i + term.length
                if ((i == 0 || !text[i-1].isLetterOrDigit()) &&
                    (end >= text.length || !text[end].isLetterOrDigit())) return i
                i = text.indexOf(term, i + 1, ignoreCase)
            }
            return -1
        }

        // A single winning window can end immediately after the query, cutting off
        // the answer. Keep every matched term and share the spare space on both sides.
        private fun centeredStart(text: String, start: Int, width: Int, hits: List<String>): Int {
            val window = text.substring(start, minOf(start + width, text.length))
            var first = window.length
            var last = 0
            for (term in hits) {
                // Recheck in the original text. Lowercasing can change UTF-16 offsets.
                val i = matchOffset(window, term, ignoreCase = true)
                if (i < 0) return start
                first = minOf(first, i)
                last = maxOf(last, i + term.length)
            }
            val padding = (width - (last - first)) / 2
            val from = (start + first - padding).coerceIn(0, text.length - width)
            return if (text[from].isLowSurrogate()) from + 1 else from
        }

        private fun score(text: String, terms: List<String>): Int {
            if (terms.isEmpty()) return 0
            val lower = text.lowercase(Locale.ROOT)
            return terms.count { matchOffset(lower, it) >= 0 }
        }

        // Overlap matches across window boundaries, then merge in reading order.
        private fun passages(text: String, terms: List<String>, width: Int, count: Int): String {
            val budget = if (count == 1) width else 4800
            if (terms.isEmpty() || text.length <= budget) return text.prefix(budget)
            // Prefer rare terms and different parts of a multi-part question over
            // repeating the same navigation phrase in every selected passage.
            val frequencies = IntArray(terms.size)
            val windows = (0 until minOf(text.length, 240_000) step (width - 164)).mapNotNull { start ->
                val from = if (text[start].isLowSurrogate()) start + 1 else start
                val window = text.substring(from, minOf(from + width, text.length)).lowercase(Locale.ROOT)
                val hits = terms.indices.filter { matchOffset(window, terms[it]) >= 0 }
                hits.forEach { frequencies[it]++ }
                if (hits.isEmpty()) null else from to hits
            }.toMutableList()
            val covered = IntArray(terms.size)
            val candidates = buildList {
                repeat(minOf(count, windows.size)) {
                    val best = windows.maxBy { (_, hits) ->
                        hits.sumOf { 1.0 / (kotlin.math.sqrt(frequencies[it].toDouble()) * (1 + covered[it])) }
                    }
                    add(if (count == 1) centeredStart(text, best.first, width, best.second.map { terms[it] })
                        else best.first)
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
        fun extract(requested: HttpUrl, body: PageBody, focus: String): PageExcerpt =
            parse(requested, body, focus, null)

        // A site may put the only link to hours, accessibility or tickets in its navigation.
        // Keep relevant same-host links without putting the menu in the returned article text.
        private fun links(anchors: org.jsoup.select.Elements, url: HttpUrl, navigation: Boolean): List<Link> =
            anchors.asSequence().take(if (navigation) 120 else 240).mapNotNull { anchor ->
                val raw = anchor.attr("href").trim()
                if (raw.isEmpty() || raw.startsWith('#') || raw.length > 384 || '\\' in raw ||
                    raw.any(Char::isISOControl)) return@mapNotNull null
                val label = clean(anchor.text()).ifEmpty { clean(anchor.attr("aria-label")) }
                    .ifEmpty { clean(anchor.selectFirst("img[alt]")?.attr("alt").orEmpty()) }
                    .prefix(90).takeIf { it.isNotBlank() } ?: return@mapNotNull null
                val target = url.resolve(raw)?.toString()?.takeIf { it.length <= 300 } ?: return@mapNotNull null
                val link = runCatching { PublicWeb.address(target) }.getOrNull() ?: return@mapNotNull null
                if (link == url || navigation && link.host != url.host) null else Link(label, link, navigation)
            }.toList()

        private fun Link.relevance(terms: List<String>) =
            score(label, terms) * 2 + score(target.pathSegments.joinToString(" "), terms)

        private fun rankLinks(links: List<Link>, terms: List<String>): List<Pair<String, String>> =
            links.map { it to it.relevance(terms) }.filter { (link, score) -> !link.navigation || score > 0 }
                .sortedByDescending { it.second }.distinctBy { it.first.target }.take(5)
                .map { (link, _) -> link.label to link.target.toString() }

        private fun parse(requested: HttpUrl, body: PageBody, focus: String,
                          remember: ((String, List<Link>) -> Unit)?): PageExcerpt {
            val url = body.resolved ?: requested
            val terms = keywords(focus)
            var title = url.host
            var candidates = emptyList<Link>()
            val source = if (!body.html) body.text else {
                val doc = Jsoup.parse(body.text)
                doc.select("script,style,template,noscript,iframe,object,embed,svg,canvas,form,base," +
                    "[hidden],[aria-hidden=true],input,textarea,button,select").remove()
                doc.select("[style]").filter { element ->
                    val style = element.attr("style").lowercase(Locale.ROOT).replace(whitespace, "")
                    "display:none" in style || "visibility:hidden" in style
                }.forEach { it.remove() }
                title = clean(doc.title()).prefix(160).ifBlank { url.host }
                val menu = links(doc.select("nav a[href],header a[href],footer a[href],[role=navigation] a[href]"), url, true)
                doc.select("nav,footer,body > header,[role=navigation]").remove()
                val content = doc.selectFirst("main,[role=main]") ?: doc.select("article").singleOrNull() ?: doc.body()
                candidates = links(content.select("a[href]"), url, false) + menu
                content.text()
            }
            val text = clean(source)
            requireSafe(text.isNotBlank(), "No readable text found. This page may require a browser.")
            val selected = passages(text, terms, 600, 7)
            val page = bounded(PageExcerpt(url.toString(), title, selected, rankLinks(candidates, terms), text.length > 4800))
            remember?.invoke(text, candidates)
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
