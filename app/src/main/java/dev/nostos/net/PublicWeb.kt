package dev.nostos.net

import dev.nostos.core.validId
import java.net.InetAddress
import java.net.UnknownHostException
import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Response

/** Pure validation for the approval preview. No DNS or other network activity occurs here. */
internal object PublicWeb {
    private val label = Regex("[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?")
    private val local = setOf("localhost","local","localdomain","lan","internal","home","intranet","corp",
        "arpa","onion","alt","invalid","test","example")
    private val secrets = setOf("key","api_key","apikey","access_token","token","id_token","password","pwd",
        "authorization","session","secret","signature","x-amz-signature","x-goog-signature")

    fun address(raw: String): HttpUrl {
        val reason = "Use a public HTTPS page without credentials, a custom port or a private address."
        requireSafe(raw.validId(1500) && raw.startsWith("https://", true) &&
            raw.none { it.isWhitespace() || it == '\\' } &&
            '@' !in raw.substringAfter("://").substringBefore('/').substringBefore('?'), reason)
        val url = raw.toHttpUrlOrNull() ?: throw Problem(reason)
        val parts = url.host.split('.')
        requireSafe(url.isHttps && url.port == 443 && url.username.isEmpty() && url.password.isEmpty() &&
            url.host.length <= 253 && parts.size >= 2 && parts.all { label.matches(it) } &&
            parts.last().any { it in 'a'..'z' } && parts.last() !in local &&
            url.queryParameterNames.none { it.lowercase() in secrets }, reason)
        val clean = url.newBuilder().fragment(null).build()
        requireSafe(clean.toString().length <= 1500, reason)
        Destination.parse(clean.newBuilder().query(null).build().toString(), false)
        return clean
    }

    // Conservative subset of public unicast. Exclude special assignments, documentation ranges,
    // transition mechanisms, broadcast and networks with local or ambiguous routing.
    fun isPublic(ip: InetAddress): Boolean {
        val b = ip.address.map { it.toInt() and 255 }
        if (b.size == 4) {
            val (a, second, third) = b
            return when (a) {
                0, 10, 127 -> false
                100 -> second !in 64..127
                169 -> second != 254
                172 -> second !in 16..31
                192 -> second != 168 && !(second == 0 && third in setOf(0, 2)) &&
                    !(second == 31 && third == 196) && !(second == 52 && third == 193) &&
                    !(second == 88 && third == 99) && !(second == 175 && third == 48)
                198 -> second !in 18..19 && !(second == 51 && third == 100)
                203 -> second != 0 || third != 113
                else -> a in 1..223
            }
        }
        if (b.size != 16 || b[0] !in 0x20..0x3f) return false
        fun word(i: Int) = (b[2*i] shl 8) or b[2*i+1]
        return when (word(0)) {
            0x2001 -> word(1) >= 0x0200 && word(1) != 0x0db8
            0x2002 -> false
            0x2620 -> word(1) != 0x4f || word(2) != 0x8000
            0x3fff -> word(1) >= 0x1000
            else -> true
        }
    }
}

/** Validate the actual addresses returned to the socket layer. A mixed answer fails closed. */
internal class PublicDns(private val resolver: Dns = Dns.SYSTEM) : Dns {
    override fun lookup(hostname: String): List<InetAddress> {
        val records = resolver.lookup(hostname.trimEnd('.') + ".")
        if (records.isEmpty() || !records.all(PublicWeb::isPublic)) throw UnknownHostException("Public site unavailable")
        return records
    }
}

internal data class PageBody(val text: String, val html: Boolean, val resolved: HttpUrl? = null)

internal sealed interface PageStep {
    data class Content(val body: PageBody) : PageStep
    data class Moved(val location: String?) : PageStep
}

/** A page may have moved within the approved host. No other kind of request can use this path. */
internal suspend fun readPublicPage(start: HttpUrl, request: suspend (HttpUrl) -> PageStep): PageBody {
    var url = PublicWeb.address(start.toString())
    val visited = mutableSetOf<HttpUrl>()
    while (true) {
        requireSafe(visited.size < 4 && visited.add(url), "Too many redirects. Use the final page address.")
        when (val hop = request(url)) {
            is PageStep.Content -> return hop.body.copy(resolved = url)
            is PageStep.Moved -> {
                val raw = hop.location.orEmpty()
                val resolved = raw.takeIf { it.isNotBlank() && it.length <= 1500 && '\\' !in it &&
                    it.none(Char::isISOControl) }?.let { url.resolve(it) }
                    ?: throw Problem("Invalid page redirect.")
                url = PublicWeb.address(resolved.toString())
                requireSafe(url.host == start.host, "This link redirects to another host. Search for its final address.")
            }
        }
    }
}

internal fun Response.pageBody(): PageBody {
    val mime = body?.contentType()
    val html = mime?.let { it.type == "text" && it.subtype == "html" ||
        it.type == "application" && it.subtype == "xhtml+xml" } == true
    requireSafe(html || mime?.type == "text" && mime.subtype in setOf("plain", "markdown"),
        "Only text and HTML pages are supported.")
    val charset = mime?.charset(Charsets.UTF_8) ?: Charsets.UTF_8
    val content = bytesLimited(2_000_000).toString(charset)
    requireSafe(content.isNotBlank(), "The page was empty.")
    return PageBody(content, html)
}

internal const val PARALLEL_ENDPOINT = "https://mcp.parallel.ai/mcp"
internal const val SEARCH_ENDPOINT = "https://api.firecrawl.dev/v2/search"
internal const val GEOCODE_ENDPOINT = "https://geocoding-api.open-meteo.com/v1/search"
internal const val FORECAST_ENDPOINT = "https://api.open-meteo.com/v1/forecast"
