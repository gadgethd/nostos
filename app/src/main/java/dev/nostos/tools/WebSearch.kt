package dev.nostos.tools

import dev.nostos.core.*
import dev.nostos.net.*
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.Locale
import okhttp3.HttpUrl
import org.json.JSONArray
import org.json.JSONObject

/** End an unsupported search locally. Giving the model another turn here can produce
 * invented addresses and estimates precisely when the user asked for verification.
 * Never discard a different action or a useful result from the same turn. */
internal object SearchOutage {
    const val LIMITED = "Rate limited"
    const val UNAVAILABLE = "Unavailable"

    fun notice(cards: List<ToolCard>, voice: Boolean): String? {
        val failed = cards.firstOrNull { !it.server && it.name == Ability.Web.tool &&
            (it.stage == LIMITED || it.stage == UNAVAILABLE) } ?: return null
        if (cards.any { card ->
                card.server || when (card.name) {
                    DeviceMcp.TIME -> false
                    Ability.Web.tool, DeviceMcp.READ, DeviceMcp.WIKI -> card.stage == "Completed"
                    DeviceMcp.SEARCH -> card.stage == "Completed" && PageMatches.restore(card)?.matches?.isEmpty() != true
                    else -> true
                }
            }) return null
        val reason = if (failed.stage == LIMITED) "The search provider has reached its limit."
            else "The search provider is unavailable."
        return if (voice) "$reason I couldn’t verify that. You can try another provider in Web search."
        else "$reason I couldn’t verify this. Choose **Review search & provider** to try another service, or open a known address in **Web search → Page**."
    }
}

internal enum class Recency(val value: String, val label: String, val tbs: String?) {
    All("any", "Any time", null), Day("day", "Past day", "qdr:d"), Week("week", "Past week", "qdr:w"),
    Month("month", "Past month", "qdr:m"), Year("year", "Past year", "qdr:y")
}

/** Nothing here can change the destination or turn a search into a page fetch. */
internal class WebQuery private constructor(
    val terms: String, val site: String, val recency: Recency, val news: Boolean, val phrases: List<String>
) {
    val query = if (site.isEmpty()) terms else "site:$site $terms"
    val summary = (listOfNotNull(query, "News".takeIf { news }, recency.label.takeIf { recency != Recency.All }) +
        phrases.map { "• $it" }).joinToString("\n")
    val source = if (news) "news" else "web"
    fun body() = obj("query" to query, "limit" to 7, "sources" to JSONArray().put(source), "tbs" to recency.tbs)

    private fun from(now: Instant): LocalDate? {
        val day = now.atZone(ZoneOffset.UTC).toLocalDate()
        return when (recency) {
            Recency.All -> null
            Recency.Day -> day.minusDays(1)
            Recency.Week -> day.minusWeeks(1)
            Recency.Month -> day.minusMonths(1)
            Recency.Year -> day.minusYears(1)
        }
    }

    // This fixed adapter sends no conversation, model ID, client location or provider session ID.
    fun parallelArgs(now: Instant): JSONObject {
        val since = from(now)
        val objective = listOfNotNull(if (news) "Find dated news reports about" else "Find reliable primary sources for",
            query, since?.let { "published since $it" }).joinToString(" ")
        // One call, even when the approved search includes alternative ways to describe the same thing.
        val keywords = phrases.ifEmpty { listOf(terms.replace("\"", "").trim().ifBlank { terms }) }
        val queries = keywords.map { words ->
            listOfNotNull("site:$site".takeIf { site.isNotEmpty() }, words, "news".takeIf { news },
                since?.let { "after:$it" }).joinToString(" ")
        }
        return obj("objective" to objective, "search_queries" to JSONArray(queries))
    }

    fun parallelResults(data: JSONObject, retrieved: Instant): JSONObject {
        val after = from(retrieved)
        val today = retrieved.atZone(ZoneOffset.UTC).toLocalDate()
        val items = data.optJSONArray("results") ?: throw Problem("Missing search results.")
        val output = JSONArray()
        for (item in items.objects().take(24)) {
            val raw = item.str("publish_date").take(10)
            val published = runCatching { LocalDate.parse(raw) }.getOrNull()
            if (after != null && (published == null || published < after || published > today)) continue
            val excerpts = item.optJSONArray("excerpts").strings().take(12).joinToString(" … ") { it.take(6000) }
            output.put(obj("title" to item.str("title"), "url" to item.str("url"),
                "snippet" to PageIndex.snippet(excerpts, terms), "date" to published?.toString()))
        }
        return normalize(output, retrieved, SearchProvider.Parallel)
    }

    /** Apply site boundaries locally as well. A search operator is only a hint to the index. */
    fun results(reply: JSONObject, retrieved: Instant): JSONObject {
        requireSafe(reply.flag("success") == true, "Web search was unavailable.")
        val items = reply.optJSONObject("data")?.optJSONArray(source) ?: throw Problem("Missing search results.")
        return normalize(items, retrieved, SearchProvider.Firecrawl)
    }

    private fun normalize(items: JSONArray, retrieved: Instant, provider: SearchProvider): JSONObject {
        val found = items.objects().asSequence().take(24).mapNotNull { item ->
            val url = sourceUrl(item.str("url")) ?: return@mapNotNull null
            if (site.isNotEmpty() && url.host != site && !url.host.endsWith(".$site")) return@mapNotNull null
            val snippet = item.str("description").ifBlank { item.str("snippet") }.clean(460)
            val title = item.str("title").clean(150)
            if (title.isBlank() && snippet.isBlank()) return@mapNotNull null
            obj("title" to title.ifBlank { url.host }, "url" to url.toString(),
                "snippet" to snippet, "date" to item.str("date").clean(48).ifEmpty { null })
        }.distinctBy { it.str("url").trimEnd('/') }.take(7).toMutableList()
        fun result() = obj("source" to provider.name, "retrieved_utc" to retrieved.toString(),
            "scope" to if (news) "News snippets" else "Web snippets", "query" to query,
            "period" to recency.label, "untrusted_search_results" to JSONArray(found))
        while (found.isNotEmpty() && result().toString().length > 7600) found.removeAt(found.lastIndex)
        requireSafe(found.isNotEmpty(), when {
            news && site.isNotEmpty() -> "No news matches on $site. Try a regular web search on this site."
            site.isEmpty() -> "No usable public results. Try other keywords or a wider date range."
            else -> "No results on $site. Try different words or check the domain."
        })
        return result()
    }

    companion object {
        private val operator = Regex("""(?:^|\s)site:([^\s]+)""", RegexOption.IGNORE_CASE)
        private val tracking = setOf("fbclid", "gclid", "msclkid", "mc_cid", "mc_eid")
        fun sourceUrl(input: String): HttpUrl? {
            val url = try { PublicWeb.address(input) } catch (_: Problem) { return null }
            val clean = url.newBuilder()
            url.queryParameterNames.filter {
                it.startsWith("utm_", ignoreCase = true) || it.lowercase(Locale.ROOT) in tracking ||
                    it == "source" && url.queryParameterValues(it).all { value -> value?.startsWith("post_page---") == true }
            }.forEach(clean::removeAllQueryParameters)
            return clean.build().takeIf { it.toString().length <= 800 }
        }

        fun parse(args: JSONObject): WebQuery {
            val input = args.str("query").trim()
            requireSafe(input.length in 1..350 && input.none { it.isISOControl() || it in '\u202a'..'\u202e' ||
                it in '\u2066'..'\u2069' }, "Enter plain search terms.")
            val matches = operator.findAll(input).toList()
            val domains = listOf(args.str("site")) + matches.map { it.groupValues[1] }
            val sites = domains.filter { it.isNotBlank() }.map { raw ->
                val host = raw.trim().lowercase(Locale.ROOT).removePrefix("https://").trimEnd('/')
                requireSafe(host.length in 3..253 && host.none { it in "/#?:@\\" },
                    "Use a domain like example.org without a path.")
                PublicWeb.address("https://$host/").host
            }.distinct()
            requireSafe(sites.size <= 1, "Search one website at a time.")
            val terms = operator.replace(input, " ").trim().replace(Regex(" +"), " ")
            requireSafe(terms.isNotBlank(), "Add search terms for this website.")
            val recency = Recency.entries.find { it.value == args.str("period", "any") }
                ?: throw Problem("Choose a supported search period.")
            requireSafe(args.str("kind", "web") in listOf("web", "news"), "Choose web or news.")
            val phrases = args.optJSONArray("keywords")?.let { values ->
                requireSafe(values.length() in 1..3 && values.strings().size == values.length(), "Use up to three keyword phrases.")
                values.strings().map { raw ->
                    val text = raw.replace("\"", "").trim()
                    requireSafe(text.length in 1..120 && text == text.clean(120) &&
                        !text.contains("site:", true) && "://" !in text, "Use plain keywords. Put the domain in the site filter.")
                    text
                }.distinct()
            }.orEmpty()
            return WebQuery(terms, sites.firstOrNull().orEmpty(), recency, args.str("kind") == "news", phrases)
        }
    }
}
