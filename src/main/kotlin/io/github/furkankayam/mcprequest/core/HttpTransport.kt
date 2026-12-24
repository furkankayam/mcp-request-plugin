package io.github.furkankayam.mcprequest.core

import com.google.gson.JsonObject
import java.io.IOException
import java.io.InputStream
import java.net.ConnectException
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.Socket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpConnectTimeoutException
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.net.http.HttpTimeoutException
import java.nio.channels.UnresolvedAddressException
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException
import java.util.concurrent.ConcurrentHashMap
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLException
import javax.net.ssl.X509ExtendedTrustManager

/** Streamable HTTP. Handles both the sessionful (legacy) and the stateless flavour. */
class HttpTransport(
    private val config: ServerConfig,
    sslContext: SSLContext?,
    private val handler: TransportHandler,
    private val sendTimeoutMs: Long = 10_000,
) : Transport {
    private val endpoint: URI = parseHttpUri(config.url)
    private val executor = daemonExecutor("mcp-http")
    private val client: HttpClient = newHttpClient(config.strictSsl, sslContext)
    private val openStreams = ConcurrentHashMap.newKeySet<InputStream>()

    /** Set by a legacy server in its initialize response. */
    @Volatile
    private var sessionId: String? = null

    @Volatile
    private var closed = false

    @Volatile
    private var lastHeaders: Map<String, String> = emptyMap()

    /** The proxy the IDE's settings choose for this server. */
    private val proxy: String? = runCatching {
        ProxySelector.getDefault()?.select(endpoint)?.firstOrNull()?.takeIf { it.type() != Proxy.Type.DIRECT }?.address()
    }.getOrNull()?.let { if (it is InetSocketAddress) "${it.hostString}:${it.port}" else it.toString() }

    /** Tells which way requests go, as that is the usual reason why a healthy server cannot be reached. */
    val routeHint: String = if (proxy != null) {
        "The request went through the proxy $proxy from the IDE's settings. If the server is on your internal network, " +
            "add its host to \"No proxy for\" in Settings > Appearance & Behavior > System Settings > HTTP Proxy."
    } else "The IDE connected directly, without a proxy. Check the URL and that you are on the right network or VPN."

    init {
        handler.onLog(LogLevel.INFO, "Connecting to ${endpoint.scheme}://${endpoint.authority} " +
            if (proxy != null) "through the proxy $proxy" else "without a proxy")
    }

    private fun builder(headers: Map<String, String>): HttpRequest.Builder {
        val builder = HttpRequest.newBuilder(endpoint)
        for ((name, value) in config.headers) {
            try {
                builder.header(name, value)
            } catch (e: IllegalArgumentException) {
                throw McpException("Header \"$name\" cannot be sent: ${e.message}")
            }
        }
        headers.forEach { (name, value) -> builder.setHeader(name, value) }
        sessionId?.let { builder.setHeader("Mcp-Session-Id", it) }
        return builder
    }

    private fun post(message: JsonObject, headers: Map<String, String>): HttpRequest.Builder = builder(headers)
        .setHeader("Content-Type", "application/json")
        .setHeader("Accept", "application/json, text/event-stream")
        .POST(HttpRequest.BodyPublishers.ofString(Json.compact.toJson(message)))

    override fun request(message: JsonObject, headers: Map<String, String>): CompletableFuture<JsonObject> {
        lastHeaders = headers
        val result = CompletableFuture<JsonObject>()
        val request = try {
            post(message, headers).build()
        } catch (e: McpException) {
            return CompletableFuture.failedFuture(e)
        }
        handler.onTraffic(true, message)
        val call = client.sendAsync(request, HttpResponse.BodyHandlers.ofInputStream())
        // Closing the response stream is how a stateless client cancels a request.
        result.whenComplete { _, _ ->
            if (!call.isDone) call.cancel(true)
            else runCatching { call.join().body().close() }
        }
        executor.execute {
            try {
                val response = call.join()
                if (message.str("method") == "initialize") {
                    response.headers().firstValue("Mcp-Session-Id").ifPresent { sessionId = it }
                }
                result.complete(readResponse(response, idKey(message.get("id"))!!, headers))
            } catch (e: Throwable) {
                result.completeExceptionally(translate(e))
            }
        }
        return result
    }

    private fun readResponse(response: HttpResponse<InputStream>, id: String, headers: Map<String, String>): JsonObject {
        checkStatus(response)
        if (!response.isEventStream()) {
            val text = track(response.body()) { it.readBytes().toString(Charsets.UTF_8) }
            val message = Json.parseObjectOrNull(text)
                ?: throw McpException("The server did not answer with a JSON-RPC message: ${text.trim().take(300)}")
            handler.onTraffic(false, message)
            return message
        }
        val sse = SseReader(response.body())
        return track(response.body()) { findResponse(sse, id) }
            ?: resume(sse, id, headers)
            ?: throw ConnectionClosedException("The server closed the stream before answering")
    }

    /** Legacy servers may drop the stream mid-request and expect the client to resume it with GET. */
    private fun resume(first: SseReader, id: String, headers: Map<String, String>): JsonObject? {
        if (headers["MCP-Protocol-Version"] == ProtocolVersions.STATELESS) return null
        var lastEventId = first.lastEventId ?: return null
        var retryMs = first.retryMs ?: 1000
        var idleAttempts = 0
        while (!closed && idleAttempts < 5) {
            Thread.sleep(retryMs.coerceIn(0, 30_000))
            val response = get(headers, lastEventId)
            checkStatus(response)
            val sse = SseReader(response.body())
            track(response.body()) { findResponse(sse, id) }?.let { return it }
            idleAttempts = if (sse.lastEventId != null && sse.lastEventId != lastEventId) 0 else idleAttempts + 1
            lastEventId = sse.lastEventId ?: lastEventId
            retryMs = sse.retryMs ?: retryMs
        }
        return null
    }

    private fun findResponse(sse: SseReader, id: String): JsonObject? {
        while (true) {
            val data = sse.next() ?: return null
            if (data.isBlank()) continue
            val message = Json.parseObjectOrNull(data)
            if (message == null) {
                handler.onLog(LogLevel.WARNING, "Ignored an SSE event that is not a JSON-RPC message: $data")
                continue
            }
            handler.onTraffic(false, message)
            if (!message.isResponse) handler.onMessage(message)
            else if (idKey(message.get("id")) == id || message.get("id")?.isJsonNull != false) return message
        }
    }

    override fun send(message: JsonObject, headers: Map<String, String>) {
        // Nothing useful comes back, so a server that never confirms must not block the caller.
        val request = post(message, headers).timeout(Duration.ofMillis(sendTimeoutMs)).build()
        handler.onTraffic(true, message)
        try {
            val response = client.send(request, HttpResponse.BodyHandlers.ofInputStream())
            checkStatus(response)
            response.body().close()
        } catch (e: HttpTimeoutException) {
            throw if (e is HttpConnectTimeoutException) translate(e)
            else McpTimeoutException(message.str("method") ?: "the answer", sendTimeoutMs)
        } catch (e: IOException) {
            throw translate(e)
        }
    }

    private fun get(headers: Map<String, String>, lastEventId: String?): HttpResponse<InputStream> {
        val request = builder(headers).setHeader("Accept", "text/event-stream").GET()
        lastEventId?.let { request.setHeader("Last-Event-ID", it) }
        return client.send(request.build(), HttpResponse.BodyHandlers.ofInputStream())
    }

    /** Listens on the optional GET stream legacy servers use for unsolicited messages. */
    fun openLegacyStream(headers: Map<String, String>) {
        executor.execute {
            var lastEventId: String? = null
            var failures = 0
            while (!closed && failures < 5) {
                var retryMs = 1000L
                try {
                    val response = get(headers, lastEventId)
                    if (response.statusCode() != 200 || !response.isEventStream()) {
                        response.body().close()
                        if (response.statusCode() != 405) {
                            handler.onLog(LogLevel.INFO, "No server notification stream (HTTP ${response.statusCode()})")
                        }
                        return@execute
                    }
                    val sse = SseReader(response.body())
                    track(response.body()) {
                        while (true) {
                            val data = sse.next() ?: break
                            failures = 0
                            val message = Json.parseObjectOrNull(data) ?: continue
                            handler.onTraffic(false, message)
                            if (!message.isResponse) handler.onMessage(message)
                        }
                    }
                    lastEventId = sse.lastEventId ?: lastEventId
                    retryMs = sse.retryMs ?: retryMs
                    failures++
                } catch (_: IOException) {
                    failures++
                } catch (_: InterruptedException) {
                    return@execute
                }
                if (!closed) runCatching { Thread.sleep(retryMs.coerceIn(100, 30_000)) }
            }
        }
    }

    private fun checkStatus(response: HttpResponse<InputStream>) {
        val status = response.statusCode()
        if (status in 200..299) return
        val body = response.body().use { String(it.readNBytes(64 * 1024), Charsets.UTF_8) }
        // Redirects are not followed: that would hand the Authorization header to another address.
        val detail = if (status in 300..399) {
            val target = response.headers().firstValue("Location").orElse("an unknown address")
            "the server redirects to $target. Use that URL instead."
        } else null
        throw HttpStatusException(status, body, response.headers().allValues("WWW-Authenticate"), detail)
    }

    private fun <T> track(stream: InputStream, block: (InputStream) -> T): T {
        openStreams += stream
        try {
            return stream.use(block)
        } finally {
            openStreams -= stream
        }
    }

    private fun translate(error: Throwable): Throwable {
        val cause = if (error is CompletionException) error.cause ?: error else error
        return when {
            cause is McpException -> cause
            closed -> ConnectionClosedException("Disconnected")
            cause is HttpConnectTimeoutException -> unreachable("no answer within ${CONNECT_TIMEOUT.seconds} seconds", cause)
            cause is ConnectException && generateSequence<Throwable>(cause) { it.cause }.any { it is UnresolvedAddressException } ->
                unreachable("the host name cannot be found", cause)
            cause is ConnectException -> unreachable(cause.message ?: "the connection was refused", cause)
            cause is SSLException -> McpException(cause.message ?: "SSL error", cause)
            cause is IOException -> ConnectionClosedException(
                "The connection was closed before the server answered (${cause.message ?: cause.javaClass.simpleName})\n\n$routeHint", cause)
            else -> cause
        }
    }

    private fun unreachable(reason: String, cause: Throwable) =
        McpException("Cannot connect to ${endpoint.scheme}://${endpoint.authority}: $reason\n\n$routeHint", cause)

    override fun close() {
        if (closed) return
        closed = true
        openStreams.toList().forEach { runCatching { it.close() } }
        if (sessionId != null) {
            runCatching {
                val request = builder(lastHeaders).timeout(Duration.ofSeconds(3)).DELETE().build()
                client.send(request, HttpResponse.BodyHandlers.discarding())
            }
        }
        executor.shutdownNow()
        client.shutdownNow()
    }
}

private fun HttpResponse<*>.isEventStream() =
    headers().firstValue("Content-Type").orElse("").trim().startsWith("text/event-stream", ignoreCase = true)

/** Pulls the data of one server-sent event at a time. */
internal class SseReader(stream: InputStream) {
    private val reader = stream.bufferedReader(Charsets.UTF_8)
    var lastEventId: String? = null
        private set
    var retryMs: Long? = null
        private set

    fun next(): String? {
        val data = StringBuilder()
        var hasData = false
        while (true) {
            val line = reader.readLine() ?: return null
            if (line.isEmpty()) {
                if (hasData) return data.toString()
                continue
            }
            val value = line.substringAfter(':', "").removePrefix(" ")
            when (line.substringBefore(':')) {
                "data" -> {
                    if (hasData) data.append('\n')
                    data.append(value)
                    hasData = true
                }
                "id" -> lastEventId = value
                "retry" -> value.toLongOrNull()?.let { retryMs = it }
            }
        }
    }
}

internal fun parseHttpUri(url: String): URI {
    val uri = runCatching { URI(url.trim()) }.getOrNull()
    if (uri == null || uri.scheme?.lowercase() !in setOf("http", "https") || uri.host == null) {
        throw McpException("Enter a valid http:// or https:// URL")
    }
    return uri
}

private val CONNECT_TIMEOUT: Duration = Duration.ofSeconds(10)

internal fun newHttpClient(strictSsl: Boolean, sslContext: SSLContext?, followRedirects: Boolean = false): HttpClient {
    val builder = HttpClient.newBuilder()
        .version(HttpClient.Version.HTTP_1_1)
        .connectTimeout(CONNECT_TIMEOUT)
        .followRedirects(if (followRedirects) HttpClient.Redirect.NORMAL else HttpClient.Redirect.NEVER)
    if (!strictSsl) {
        builder.sslContext(SSLContext.getInstance("TLS").apply { init(null, arrayOf(TrustEverything), SecureRandom()) })
    } else if (sslContext != null) {
        builder.sslContext(sslContext)
    }
    return builder.build()
}

/** Used only when the user turns "Strict SSL" off. Being an extended manager, it also skips host name checks. */
private object TrustEverything : X509ExtendedTrustManager() {
    override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
    override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
    override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?, socket: Socket?) {}
    override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?, socket: Socket?) {}
    override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?, engine: SSLEngine?) {}
    override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?, engine: SSLEngine?) {}
    override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
}
