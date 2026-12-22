package dev.nostos.net

import dev.nostos.core.*
import java.io.EOFException
import java.io.IOException
import java.net.ConnectException
import java.net.Proxy
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.*
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import okio.Buffer
import okio.BufferedSink
import okio.BufferedSource
import org.json.JSONException
import org.json.JSONObject

class Problem(
    val reason: String, val missingRoute: Boolean = false, val status: Int? = null, val stage: String = "",
    val missingContextConfirmation: Boolean = false,
) : IOException(reason)
fun requireSafe(condition: Boolean, reason: String) {
    if (!condition) throw Problem(reason)
}

/** Never surface exception messages, request URLs, server error bodies or secrets. */
fun failure(e: Throwable): String = when (e) {
    is Problem -> e.reason
    is SSLException -> "Secure connection failed. Check the certificate and server name."
    is UnknownHostException, is ConnectException -> "Server unreachable. Check the address, network and server."
    is SocketTimeoutException, is java.io.InterruptedIOException -> "The server timed out. Nothing was resent."
    is JSONException, is EOFException -> "The reply was incomplete or malformed. Nothing was resent."
    is IOException -> "Connection lost or unavailable. Nothing was resent."
    is SecurityException -> "Access denied. Check the app’s permissions."
    else -> "Operation failed. Check the settings and try again."
}

fun apiError(status: Int, json: JSONObject? = null): Problem {
    val details = json?.optJSONObject("error")
    val code = listOfNotNull(details?.str("code"), details?.str("type"), json?.str("code"))
        .map { it.lowercase().replace('-', '_') }
    val message = (details?.str("message") ?: json?.str("error")).orEmpty().lowercase()
    val error = (code + message).joinToString(" ")
    // Only explicit allocation codes or anchored runtime failures count. Do not
    // diagnose arbitrary error prose, echoed prompts or top-level metadata.
    val gpu = code.any { it in setOf("cuda_out_of_memory", "gpu_out_of_memory", "cuda_oom") } ||
        Regex("""^(cuda|gpu)( error)?:? (allocation failed: )?out of memory([.:]|$)""").containsMatchIn(message)
    val allocation = code.any { it in setOf("out_of_memory", "memory_allocation_failed", "oom") }
    // A gateway can translate parameters internally. Its error can name a
    // field the client never sent, including when no limit was requested.
    val tokenField = details?.str("param")?.takeIf {
        it == "max_tokens" || it == "max_output_tokens" || it == "max_completion_tokens"
    }
    val http = if (status >= 400) " (HTTP $status)" else ""
    val missing = status == 404 || status == 405 || status == 200 &&
        ("unexpected endpoint" in error || "not implemented" in error)
    return Problem(when {
        status in 300..399 -> "Redirect refused. Enter the final server address directly."
        status == 401 -> "Authentication required (HTTP 401). Check the credential for this service."
        status == 403 -> "The server refused this request (HTTP 403). Check the route, model and access policy."
        "context" in error && ("length" in error || "limit" in error || "window" in error) ->
            "Context limit reached. Start a new chat or edit a branch. History is intact."
        status == 413 -> "Request too large (HTTP 413). Try a shorter message or recording, or a smaller attachment."
        missing ->
            "This route is unavailable. Check the base path and protocol."
        status == 429 -> "Server rate limit reached. Wait before trying again."
        gpu ->
            "The service reported a GPU memory allocation failure$http."
        allocation -> "The service reported a memory allocation failure$http."
        "model" in error && ("not found" in error || "does not exist" in error) -> "Model unavailable. Check the model ID."
        tokenField != null && code.any { it == "unknown_parameter" || it == "unsupported_parameter" } ->
            "The server rejected $tokenField$http. Check which protocol this model supports."
        tokenField != null || "max_tokens" in error || "max_output_tokens" in error || "max_completion_tokens" in error ->
            "The server rejected a token limit$http. Check the output limit and model compatibility."
        "tool" in error || "function" in error -> "The server rejected tool calling. Check this chat’s tools."
        status >= 500 -> "Server error ($status). Check service availability."
        status >= 400 -> "Request rejected ($status). Check the model, protocol and optional controls."
        else -> "The server reported an error instead of a reply. Check the route and controls."
    }, missingRoute = missing, status = status.takeIf { it >= 300 })
}

class Destination private constructor(val url: HttpUrl, private val lan: Boolean) {
    val base: String get() = url.toString()
    val plain: Boolean get() = !url.isHttps
    val localNetwork: Boolean get() {
        val host = url.host.trimEnd('.')
        if (host == "::1" || host.startsWith("127.") || host == "localhost") return false
        return privateAddress(host) || host.endsWith(".local") || host.endsWith(".lan") ||
            host.endsWith(".home.arpa") || ('.' !in host && ':' !in host)
    }
    fun route(path: String): HttpUrl {
        requireSafe(path == "openapi.json" || path == "media-catalog" || path.matches(Regex("[a-z]+(/[a-z]+)*")), "Invalid API route.")
        return url.newBuilder().addPathSegments(path).build().also(::verify)
    }

    fun verify(other: HttpUrl) {
        val root = url.encodedPath.trimEnd('/')
        requireSafe(url.scheme == other.scheme && url.host == other.host && url.port == other.port &&
            other.username.isEmpty() && other.password.isEmpty() && other.fragment == null &&
            (other.encodedPath == root || other.encodedPath.startsWith("$root/")), "Unexpected destination blocked.")
        requireSafe(other.isHttps || (lan && privateAddress(other.host)), "Unencrypted traffic blocked.")
    }

    companion object {
        const val WARNING = "HTTP and WS are unencrypted. Anyone on the route can read or change messages, audio and API keys."
        fun parse(input: String, trusted: Boolean): Destination {
            val raw = input.trim()
            requireSafe(raw.isNotEmpty(), "Enter the server address first.")
            requireSafe(raw.startsWith("https://", true) || raw.startsWith("http://", true),
                "Enter a full HTTPS base URL including the API prefix.")
            val path = raw.substringAfter("://").substringAfter('/', "")
            requireSafe(raw.length <= 2048 && raw.none { it.isWhitespace() || it == '\\' || it.isISOControl() } &&
                '@' !in raw.substringAfter("://").substringBefore('/') &&
                !Regex("(?i)%2e|%2f|%5c|%00|%0d|%0a").containsMatchIn(path) &&
                path.split('/').none { it == "." || it == ".." }, "Remove credentials, spaces and path traversal from the URL.")
            val u = raw.toHttpUrlOrNull() ?: throw Problem("Enter a valid server address.")
            requireSafe(u.username.isEmpty() && u.password.isEmpty() && u.query == null && u.fragment == null &&
                u.port in 1..65535, "Use a base URL without a key, query or fragment.")
            if (!u.isHttps) {
                requireSafe(privateAddress(u.host), "HTTP needs a literal private LAN or loopback address. Use HTTPS for other hosts.")
                requireSafe(trusted, "Trusted LAN is off. Enable it for this endpoint to use HTTP or WS.")
            }
            return Destination(u, trusted)
        }

        /** No DNS lookups for cleartext, so the validated address cannot be rebound. */
        internal fun privateAddress(host: String): Boolean {
            if (':' in host) return host == "::1" || Regex("f[cd][0-9a-f]{2}:[0-9a-f:]+").matches(host)
            val octets = host.split('.')
            if (octets.size != 4 || octets.any { it.isEmpty() || it.length > 3 ||
                it.length > 1 && it.first() == '0' || it.any { ch -> ch !in '0'..'9' } ||
                it.toInt() !in 0..255 }) return false
            val a = octets[0].toInt()
            val b = octets[1].toInt()
            return a == 10 || a == 127 || (a == 172 && b in 16..31) || (a == 192 && b == 168)
        }
    }
}

class Transport(
    private val access: (Destination) -> Unit = {},
    private val vault: (String, String) -> String = { _, _ -> "" }
) {
    private val shared = OkHttpClient.Builder()
        .proxy(Proxy.NO_PROXY)
        // Reuse connections within a burst. A gateway can retire an idle
        // HTTP/1 socket during the next utterance, before OkHttp probes it.
        // Expire idle sockets early instead of retrying a one-shot recording.
        .connectionPool(ConnectionPool(5, 1, TimeUnit.SECONDS))
        .followRedirects(false)
        .followSslRedirects(false)
        .retryOnConnectionFailure(false)
        .connectTimeout(12, TimeUnit.SECONDS)
        .writeTimeout(35, TimeUnit.SECONDS)
        .readTimeout(90, TimeUnit.SECONDS)
        .callTimeout(8, TimeUnit.MINUTES)
        .build()

    // Never share a connection pool, credential, cache, or proxy with the user's API profiles.
    private val publicPages by lazy {
        shared.newBuilder().dns(PublicDns()).connectionPool(ConnectionPool(0, 1, TimeUnit.SECONDS))
            .protocols(listOf(okhttp3.Protocol.HTTP_1_1))
            .connectTimeout(6, TimeUnit.SECONDS).readTimeout(10, TimeUnit.SECONDS)
            .callTimeout(15, TimeUnit.SECONDS).build()
    }

    internal suspend fun page(url: HttpUrl) = readPublicPage(url) { target ->
        try {
            publicRequest(target, "text/html,text/plain,text/markdown", null, page = true) {
                if (it.isSuccessful) PageStep.Content(it.pageBody()) else PageStep.Moved(it.header("Location"))
            }
        } catch (e: Problem) {
            when (e.status) {
                401, 403, 451 -> throw Problem("This page restricts access. Try another public source.")
                404, 410 -> throw Problem("Page not found. Look for the current link in search results.")
                429 -> throw Problem("This site is limiting requests. Try another source or return later.")
                null -> throw e
                else -> throw Problem("The site could not serve this page (HTTP ${e.status}).")
            }
        }
    }

    /** No API-profile credentials or cookie jar, including when a public provider shares an origin. */
    internal suspend fun lookup(url: HttpUrl, body: JSONObject?) = lookup(url, body, "")

    internal suspend fun lookup(url: HttpUrl, body: JSONObject?, credential: String): JSONObject {
        val path = url.newBuilder().query(null).build().toString()
        requireSafe(if (body != null) path == SEARCH_ENDPOINT && url.query == null
            else path == GEOCODE_ENDPOINT || path == FORECAST_ENDPOINT, "Unknown information provider.")
        return publicRequest(url, "application/json", body?.postBody(), credential = credential) { it.json(256_000) }
    }

    internal suspend fun searchRpc(
        data: JSONObject, headers: Map<String, String>, credential: String, read: (Response) -> JSONObject
    ): JSONObject {
        requireSafe(headers.keys.all { it in setOf("Accept", "Mcp-Session-Id", "MCP-Protocol-Version") },
            "Unexpected search header.")
        return publicRequest(PARALLEL_ENDPOINT.toHttpUrlOrNull()!!, "application/json, text/event-stream",
            data.postBody(), credential = credential, extra = headers, read = read)
    }

    private suspend fun <T> publicRequest(
        url: HttpUrl, accept: String, body: RequestBody?, page: Boolean = false, credential: String = "",
        extra: Map<String, String> = emptyMap(), read: (Response) -> T
    ): T {
        requireSafe(PublicWeb.address(url.toString()) == url, "Invalid web destination.")
        val dest = Destination.parse(url.newBuilder().query(null).build().toString(), false)
        requireSafe(credential.isEmpty() || body != null && url.toString() in setOf(SEARCH_ENDPOINT, PARALLEL_ENDPOINT),
            "Use a search key only with its own provider.")
        val builder = request(dest, url, credential, if (credential.isEmpty()) "" else null).header("Accept", accept)
            .apply {
                if (body != null) post(body)
                extra.forEach { (name, value) -> header(name, value) }
            }
            .header("User-Agent", "NostosReader/${dev.nostos.BuildConfig.VERSION_NAME} (https://github.com/gadgethd/nostos)")
        val expected = builder.build()
        val sent = java.util.concurrent.atomic.AtomicBoolean()
        val client = publicPages.newBuilder().apply {
            // A broad search can take longer than a page GET. Give the single approved
            // search time to finish, without changing other timeouts or replaying the POST.
            if (body != null) readTimeout(20, TimeUnit.SECONDS).callTimeout(23, TimeUnit.SECONDS)
        }.addNetworkInterceptor { chain ->
            val outbound = chain.request()
            requireSafe(sent.compareAndSet(false, true) && outbound.url == url && outbound.method == (if (body == null) "GET" else "POST") &&
                outbound.headers("Authorization") == expected.headers("Authorization") && outbound.header("Cookie") == null, "Unexpected web request blocked.")
            chain.proceed(outbound)
        }.build()
        return execute(client.newCall(expected), read, page && body == null)
    }

    private fun client(dest: Destination): OkHttpClient = shared.newBuilder()
        .addInterceptor { chain ->
            dest.verify(chain.request().url)
            chain.proceed(chain.request())
        }.build()

    private fun request(dest: Destination, target: HttpUrl, credential: String, suppliedKey: String?): Request.Builder {
        dest.verify(target)
        access(dest)
        val key = suppliedKey ?: try {
            vault(dest.base, credential)
        } catch (_: Exception) {
            throw Problem("The saved key is unavailable. Re-enter it for this endpoint.")
        }
        requireSafe(key.length <= 8192 && key.all { it.code in 33..126 }, "The API key contains invalid characters.")
        return Request.Builder().url(target).header("User-Agent", "Nostos").apply {
            if (key.isNotEmpty()) header("Authorization", "Bearer $key")
        }
    }

    suspend fun <T> exchange(
        dest: Destination, credential: String, target: HttpUrl, body: RequestBody? = null,
        suppliedKey: String? = null, headers: Map<String, String> = emptyMap(),
        dispatch: TurnDispatch? = null, read: (Response) -> T
    ): T {
        val builder = request(dest, target, credential, suppliedKey)
        headers.forEach { (k, v) -> builder.header(k, v) }
        if (body != null) builder.post(object : RequestBody() {
            override fun isOneShot() = true
            override fun contentLength() = body.contentLength()
            override fun contentType() = body.contentType()
            override fun writeTo(sink: BufferedSink) {
                dispatch?.begin()
                body.writeTo(sink)
            }
        })
        return execute(client(dest).newCall(builder.build()), read)
    }

    private suspend fun <T> execute(call: Call, read: (Response) -> T, page: Boolean = false): T =
        suspendCancellableCoroutine { continuation ->
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    continuation.resumeWithException(e)
                }
                override fun onResponse(call: Call, response: Response) {
                    try {
                        val value = response.use {
                            val moved = page && it.code in setOf(301, 302, 303, 307, 308)
                            if (!it.isSuccessful && !moved) throw apiError(it.code,
                                runCatching { parseObject(it.stringLimited(32_768)) }.getOrNull())
                            read(it)
                        }
                        continuation.resume(value)
                    } catch (e: Throwable) {
                        // The callback runs on OkHttp's dispatcher. Always finish the
                        // suspended caller even when a decoder throws an assertion.
                        continuation.resumeWithException(e)
                    }
                }
            })
        }

    suspend fun models(profile: Profile, key: String? = null): List<ModelInfo> {
        val route = profile.resolve(Service.Models)
        return exchange(route.scope, route.credential, route.url, suppliedKey = key) { response ->
            readModels(response.json(2_000_000), profile)
        }
    }

    internal fun speechSocket(profile: Profile, listener: WebSocketListener): WebSocket {
        val dest = Destination.parse(profile.base, profile.trusted)
        requireSafe(dest.url.encodedPath.trimEnd('/') in setOf("", "/v1", "/api"),
            "Streaming speech needs a server root, /v1 or /api base URL.")
        // Explicit speech opt-in permits this one sibling path, never the chat credential.
        val api = Destination.parse(dest.url.newBuilder().encodedPath("/api").build().toString(), profile.trusted)
        val req = request(api, api.route("tts/stream"), "", "").build()
        return client(api).newBuilder().pingInterval(20, TimeUnit.SECONDS).build().newWebSocket(req, listener)
    }

    fun realtime(profile: Profile, model: String, listener: WebSocketListener): WebSocket {
        val (dest, url, credential) = profile.resolve(Service.Realtime)
        val target = url.newBuilder().addQueryParameter("model", model).build()
        val req = request(dest, target, credential, null).build()
        return client(dest).newBuilder().pingInterval(20, TimeUnit.SECONDS).build().newWebSocket(req, listener)
    }
}

fun JSONObject.postBody(): RequestBody = toString().toRequestBody("application/json; charset=utf-8".toMediaType())

fun Response.stringLimited(limit: Int): String = bytesLimited(limit).toString(Charsets.UTF_8)
fun Response.bytesLimited(limit: Int): ByteArray {
    val content = body ?: throw Problem("Empty server response.")
    requireSafe(content.contentLength() <= limit, "Response exceeds the safety limit.")
    val buffer = Buffer()
    val source = content.source()
    while (buffer.size <= limit) {
        if (source.read(buffer, minOf(16_384L, limit + 1L - buffer.size)) < 0) break
    }
    requireSafe(buffer.size <= limit, "Response exceeds the safety limit.")
    return buffer.readByteArray()
}
fun Response.json(limit: Int = 1_400_000): JSONObject = parseObject(stringLimited(limit)).also {
    if (it.has("error") && !it.isNull("error")) throw apiError(code, it)
}

/** A UTF-8 line may span any number of HTTP chunks. SSE messages end at an empty line. */
object Events {
    private const val MAX_LINE = 1_900_000L
    fun read(source: BufferedSource, event: (String) -> Boolean) {
        val data = StringBuilder()
        var first = true
        var lines = 0
        while (!source.exhausted()) {
            requireSafe(++lines <= 250_000, "Stream safety limit reached.")
            val raw = try {
                source.readUtf8LineStrict(MAX_LINE)
            } catch (_: EOFException) {
                throw Problem("Truncated or oversized event.")
            }
            val line = if (first) raw.removePrefix("\uFEFF") else raw
            first = false
            if (line.isEmpty()) {
                if (data.isNotEmpty()) {
                    if (!event(data.toString())) return
                    data.setLength(0)
                }
            } else if (line.startsWith("data:")) {
                if (data.isNotEmpty()) data.append('\n')
                data.append(line.substring(5).removePrefix(" "))
                requireSafe(data.length <= MAX_LINE, "Event too large.")
            }
        }
        if (data.isNotEmpty()) throw Problem("Stream ended in the middle of an event.")
    }
}

/**
 * The first request body is the point after which the server could have seen a turn.
 * Cancellation can race OkHttp's writer. Claiming the unsent draft also blocks a late write.
 */
class TurnDispatch {
    private enum class State { Pending, Writing, Cancelled }
    private val state = java.util.concurrent.atomic.AtomicReference(State.Pending)

    internal fun begin() {
        requireSafe(state.compareAndSet(State.Pending, State.Writing), "The message was stopped before sending.")
    }

    fun reclaimUnsent() = state.compareAndSet(State.Pending, State.Cancelled)
}
