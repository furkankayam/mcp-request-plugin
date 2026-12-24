package io.github.furkankayam.mcprequest.core

import com.google.gson.JsonObject
import java.nio.file.Path
import java.util.concurrent.CancellationException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicLong
import javax.net.ssl.SSLContext

/** Lets the caller abort a blocking session call from another thread. */
class CancelToken {
    @Volatile
    var isCancelled = false
        private set
    private var future: CompletableFuture<*>? = null

    @Synchronized
    fun cancel() {
        isCancelled = true
        future?.cancel(true)
    }

    @Synchronized
    internal fun attach(current: CompletableFuture<*>) {
        future = current
        if (isCancelled) current.cancel(true)
    }
}

/**
 * A connection to one MCP server. Calls block, so run them on a background thread.
 *
 * Speaks the stateless protocol (2026-07-28: no handshake, metadata on every request, server questions embedded in
 * results) and the legacy one (initialize handshake, server-initiated requests), and picks between them in AUTO mode.
 */
class McpSession(
    private val config: ServerConfig,
    private val launcher: ProcessLauncher,
    private val listener: McpListener,
    private val sslContext: SSLContext? = null,
    /** How long the server may stay silent where the protocol can go on without its answer. */
    private val probeTimeoutMs: Long = if (config.transport == TransportType.HTTP) 15_000 else 10_000,
) : AutoCloseable {
    private val nextId = AtomicLong(1)
    private val executor = daemonExecutor("mcp-session")
    private val tools = ConcurrentHashMap<String, JsonObject>()
    private val resourceSubscriptions = ConcurrentHashMap<String, CompletableFuture<JsonObject>>()

    @Volatile
    private var transport: Transport? = null

    @Volatile
    private var closed = false

    @Volatile
    private var connected = false

    @Volatile
    var isStateless = false
        private set

    @Volatile
    var protocolVersion: String = ""
        private set
    var serverInfo: JsonObject = JsonObject()
        private set
    var capabilities: JsonObject = JsonObject()
        private set
    var instructions: String? = null
        private set

    // region Connecting

    fun connect(cancel: CancelToken = CancelToken()) {
        openTransport()
        when (config.protocol) {
            ProtocolMode.LEGACY -> initialize(cancel, null)
            ProtocolMode.STATELESS -> {
                val (message, probe) = discover()
                val response = await(probe, message, handshakeTimeout(), cancel)
                if (!acceptDiscovery(response)) {
                    throw McpException("The server does not support the stateless protocol: ${describeError(response)}")
                }
            }
            ProtocolMode.AUTO -> negotiate(cancel)
        }
        connected = true
        val era = if (isStateless) "stateless" else "legacy"
        listener.onLog(LogLevel.INFO, "Connected with protocol $protocolVersion ($era)")
        if (isStateless) listenForListChanges()
    }

    private fun openTransport() {
        val handler = Handler()
        val created = when (config.transport) {
            TransportType.HTTP -> HttpTransport(config, sslContext, handler, sendTimeoutMs = probeTimeoutMs)
            TransportType.STDIO -> {
                if (config.command.isEmpty()) throw McpException("Enter the command that starts the server")
                listener.onLog(LogLevel.INFO, "Starting ${config.command.first()}")
                StdioTransport(launcher.launch(config), handler)
            }
        }
        handler.owner = created
        transport = created
        if (closed) {
            created.close()
            throw McpCancelledException()
        }
    }

    private fun discover(): Pair<JsonObject, CompletableFuture<JsonObject>> {
        isStateless = true
        protocolVersion = ProtocolVersions.STATELESS
        val message = prepare("server/discover", JsonObject())
        return message to dispatch(message)
    }

    private fun negotiate(cancel: CancelToken) {
        val (message, probe) = discover()
        var lateProbe: CompletableFuture<JsonObject>? = null
        try {
            // Some legacy servers ignore requests that arrive before initialize, so do not wait forever.
            cancel.attach(probe)
            if (!finishes(probe, probeTimeoutMs)) lateProbe = probe
            else if (acceptDiscovery(await(probe, message, 0, cancel))) return
        } catch (e: ConnectionClosedException) {
            // The server, or a gateway in front of it, may drop what it does not understand.
            if (closed || cancel.isCancelled) throw e
            restart()
        } catch (e: HttpStatusException) {
            if (e.status == 401 || e.status == 403) throw e
        }
        listener.onLog(LogLevel.INFO, "Server does not speak the stateless protocol, falling back to initialize")
        try {
            initialize(cancel, lateProbe)
        } catch (e: ConnectionClosedException) {
            // A server that starts slowly may only now have read the probe and quit because of it.
            if (closed || lateProbe == null) throw e
            restart()
            initialize(cancel, null)
        }
        // Over HTTP this frees the connection that still waits for the probe's answer.
        if (config.transport == TransportType.HTTP) lateProbe?.cancel(true)
    }

    private fun finishes(future: CompletableFuture<*>, timeoutMs: Long): Boolean = try {
        future.get(timeoutMs, TimeUnit.MILLISECONDS)
        true
    } catch (_: TimeoutException) {
        false
    } catch (_: ExecutionException) {
        true
    } catch (_: CancellationException) {
        true
    }

    /** A few legacy servers quit on an unexpected first message. This gives them a clean start. */
    private fun restart() {
        transport?.close()
        openTransport()
    }

    /** Returns false when the server should be treated as legacy. */
    private fun acceptDiscovery(response: JsonObject): Boolean {
        val result = response.obj("result")
        if (result != null) {
            if (ProtocolVersions.STATELESS !in result.arr("supportedVersions")?.strings().orEmpty()) return false
            isStateless = true
            protocolVersion = ProtocolVersions.STATELESS
            capabilities = result.obj("capabilities") ?: JsonObject()
            serverInfo = result.obj("_meta")?.obj("$META/serverInfo") ?: JsonObject()
            instructions = result.str("instructions")
            return true
        }
        val error = response.obj("error") ?: return false
        return when (error.long("code")?.toInt()) {
            UNSUPPORTED_VERSION -> {
                val supported = error.obj("data")?.arr("supported")?.strings().orEmpty()
                if (supported.none { it in ProtocolVersions.LEGACY }) {
                    throw McpException("No common protocol version. The server supports: ${supported.joinToString()}")
                }
                false
            }
            HEADER_MISMATCH, MISSING_CAPABILITY -> throw McpException(describeError(response))
            else -> false
        }
    }

    private fun initialize(cancel: CancelToken, lateProbe: CompletableFuture<JsonObject>?) {
        isStateless = false
        protocolVersion = ProtocolVersions.LATEST_LEGACY
        val params = Json.obj(
            "protocolVersion" to ProtocolVersions.LATEST_LEGACY,
            "capabilities" to clientCapabilities(),
            "clientInfo" to clientInfo(),
        )
        val response = call("initialize", params, cancel, handshakeTimeout())
        val result = response.obj("result")
        if (result == null) {
            // The probe was merely slow: the server is a stateless one after all.
            val late = lateProbe?.let { runCatching { it.get(2, TimeUnit.SECONDS) }.getOrNull() }
            if (late != null && acceptDiscovery(late)) return
            throw McpException("Initialize failed: ${describeError(response)}")
        }
        val version = result.str("protocolVersion").orEmpty()
        if (version !in ProtocolVersions.LEGACY) {
            throw McpException("The server chose an unknown protocol version: \"$version\"")
        }
        protocolVersion = version
        capabilities = result.obj("capabilities") ?: JsonObject()
        serverInfo = result.obj("serverInfo") ?: JsonObject()
        instructions = result.str("instructions")
        try {
            notify("notifications/initialized", null)
        } catch (e: McpTimeoutException) {
            listener.onLog(LogLevel.WARNING, "${e.message}. Going on without it.")
        }
        (transport as? HttpTransport)?.openLegacyStream(legacyHeaders())
        val level = config.logLevel
        if (level != null && capabilities.has("logging")) {
            call("logging/setLevel", Json.obj("level" to level), cancel, handshakeTimeout())
        }
    }

    /** Also applies without a timeout in the settings. Starting a process may include downloading the server. */
    private fun handshakeTimeout() = when {
        config.requestTimeoutMs > 0 -> config.requestTimeoutMs
        config.transport == TransportType.HTTP -> 30_000
        else -> 120_000
    }

    // endregion
    // region Server features

    fun listTools(cancel: CancelToken = CancelToken()): List<JsonObject> {
        val all = list("tools", "tools/list", "tools", cancel)
        val usable = if (!isStateless || config.transport != TransportType.HTTP) all else all.filter { tool ->
            runCatching { McpHeaders.paramHeaders(tool) }.onFailure {
                listener.onLog(LogLevel.WARNING, "Tool \"${tool.str("name")}\" is hidden, its definition is invalid: ${it.message}")
            }.isSuccess
        }
        tools.clear()
        usable.forEach { tool -> tool.str("name")?.let { tools[it] = tool } }
        return usable
    }

    fun listResources(cancel: CancelToken = CancelToken()): List<JsonObject> =
        list("resources", "resources/list", "resources", cancel)

    fun listResourceTemplates(cancel: CancelToken = CancelToken()): List<JsonObject> = try {
        list("resources", "resources/templates/list", "resourceTemplates", cancel)
    } catch (e: McpCancelledException) {
        throw e
    } catch (e: McpException) {
        // Plenty of servers offer resources but never implemented templates.
        listener.onLog(LogLevel.WARNING, "Resource templates are unavailable: ${e.message}")
        emptyList()
    }

    fun listPrompts(cancel: CancelToken = CancelToken()): List<JsonObject> =
        list("prompts", "prompts/list", "prompts", cancel)

    private fun list(capability: String, method: String, field: String, cancel: CancelToken): List<JsonObject> {
        if (!capabilities.has(capability)) return emptyList()
        val items = mutableListOf<JsonObject>()
        val seen = mutableSetOf<String>()
        var cursor: String? = null
        do {
            val params = JsonObject()
            cursor?.let { params.addProperty("cursor", it) }
            val response = call(method, params, cancel, handshakeTimeout())
            val result = response.obj("result") ?: throw McpException("$method failed: ${describeError(response)}")
            items += result.arr(field)?.objects().orEmpty()
            cursor = result.str("nextCursor")
        } while (cursor != null && seen.add(cursor))
        return items
    }

    /**
     * Sends the message written by the user (`method` and `params`) and returns the whole JSON-RPC response.
     * Questions the server asks on the way are routed to the listener.
     */
    fun send(message: JsonObject, cancel: CancelToken = CancelToken()): JsonObject {
        val method = message.str("method")?.takeIf { it.isNotBlank() } ?: throw McpException("The message needs a \"method\"")
        if (message.has("params") && message.obj("params") == null) throw McpException("\"params\" must be an object")
        val original = message.obj("params")?.deepCopy() ?: JsonObject()
        if (method.startsWith("notifications/")) {
            notify(method, original)
            return Json.obj("result" to JsonObject())
        }
        var response = call(method, original, cancel, config.requestTimeoutMs)
        if (response.errorCode() == HEADER_MISMATCH && method == "tools/call") {
            // The schema may have changed since it was listed; refresh it once and retry.
            listTools(cancel)
            response = call(method, original, cancel, config.requestTimeoutMs)
        }
        var rounds = 0
        while (true) {
            val result = response.obj("result") ?: return response
            if (!isStateless || result.str("resultType") != "input_required") return response
            if (++rounds > MAX_INPUT_ROUNDS) {
                throw McpException("The server asked for more input $MAX_INPUT_ROUNDS times, giving up")
            }
            val retry = original.deepCopy()
            val questions = result.obj("inputRequests")
            if (questions != null) {
                val answers = JsonObject()
                for ((key, value) in questions.entrySet()) {
                    val question = value as? JsonObject ?: throw McpException("Malformed input request \"$key\"")
                    if (cancel.isCancelled) throw McpCancelledException()
                    answers.add(key, answer(question.str("method").orEmpty(), question.obj("params") ?: JsonObject()))
                }
                retry.add("inputResponses", answers)
            } else {
                Thread.sleep(500)
            }
            result.get("requestState")?.let { retry.add("requestState", it) }
            response = call(method, retry, cancel, config.requestTimeoutMs)
        }
    }

    fun isSubscribed(uri: String): Boolean = resourceSubscriptions.containsKey(uri)

    fun subscribe(uri: String) {
        if (isStateless) {
            val stream = listen(Json.obj("resourceSubscriptions" to listOf(uri)))
            resourceSubscriptions[uri] = stream
            stream.whenComplete { _, _ -> resourceSubscriptions.remove(uri, stream) }
        } else {
            val response = call("resources/subscribe", Json.obj("uri" to uri), CancelToken(), handshakeTimeout())
            if (response.has("error")) throw McpException("Subscribe failed: ${describeError(response)}")
            resourceSubscriptions[uri] = CompletableFuture()
        }
    }

    fun unsubscribe(uri: String) {
        val stream = resourceSubscriptions.remove(uri) ?: return
        if (isStateless) stream.cancel(true)
        else call("resources/unsubscribe", Json.obj("uri" to uri), CancelToken(), handshakeTimeout())
    }

    private fun listenForListChanges() {
        val filter = JsonObject()
        for (feature in listOf("tools", "prompts", "resources")) {
            if (capabilities.obj(feature)?.bool("listChanged") == true) filter.addProperty("${feature}ListChanged", true)
        }
        if (filter.size() > 0) listen(filter)
    }

    /** Opens a long-lived notification stream; it ends when the returned future is cancelled. */
    private fun listen(filter: JsonObject): CompletableFuture<JsonObject> {
        val message = prepare("subscriptions/listen", Json.obj("notifications" to filter))
        val future = dispatch(message)
        future.whenComplete { response, error ->
            when {
                closed -> {}
                future.isCancelled -> cancelOnServer(message)
                error != null -> listener.onLog(LogLevel.WARNING, "Notification stream ended: ${error.message}")
                response.has("error") ->
                    listener.onLog(LogLevel.WARNING, "Notification stream refused: ${describeError(response)}")
            }
        }
        return future
    }

    // endregion
    // region Messaging

    private fun call(method: String, params: JsonObject, cancel: CancelToken, timeoutMs: Long): JsonObject {
        val message = prepare(method, params)
        return await(dispatch(message), message, timeoutMs, cancel)
    }

    private fun prepare(method: String, params: JsonObject): JsonObject {
        val id = nextId.getAndIncrement()
        val body = params.deepCopy()
        val meta = body.obj("_meta") ?: JsonObject()
        if (method == "tools/call" && !meta.has("progressToken")) meta.addProperty("progressToken", id)
        if (isStateless) {
            meta.addProperty("$META/protocolVersion", protocolVersion)
            meta.add("$META/clientInfo", clientInfo())
            meta.add("$META/clientCapabilities", clientCapabilities())
            if (config.logLevel != null && !meta.has("$META/logLevel")) meta.addProperty("$META/logLevel", config.logLevel)
        }
        if (meta.size() > 0) body.add("_meta", meta)
        return Json.obj("jsonrpc" to "2.0", "id" to id, "method" to method, "params" to body)
    }

    private fun dispatch(message: JsonObject): CompletableFuture<JsonObject> {
        val headers = if (isStateless) {
            val tool = message.obj("params")?.str("name")?.let { tools[it] }
            McpHeaders.forRequest(message, protocolVersion, tool)
        } else if (message.str("method") == "initialize") emptyMap() else legacyHeaders()
        return requireTransport().request(message, headers)
    }

    private fun await(
        future: CompletableFuture<JsonObject>, message: JsonObject, timeoutMs: Long, cancel: CancelToken,
    ): JsonObject {
        cancel.attach(future)
        try {
            return if (timeoutMs > 0) future.get(timeoutMs, TimeUnit.MILLISECONDS) else future.get()
        } catch (_: TimeoutException) {
            future.cancel(true)
            cancelOnServer(message)
            val hint = if (connected) null else (transport as? HttpTransport)?.routeHint
            throw McpTimeoutException(message.str("method").orEmpty(), timeoutMs, hint)
        } catch (_: CancellationException) {
            cancelOnServer(message)
            throw McpCancelledException()
        } catch (e: ExecutionException) {
            val cause = e.cause ?: e
            // Servers send protocol errors with a 4xx status; the JSON-RPC body is what matters.
            (cause as? HttpStatusException)?.takeIf { it.status != 401 }?.rpcError?.let {
                listener.onTraffic(false, it)
                return it
            }
            throw cause
        }
    }

    /** On stateless HTTP closing the response stream is the cancellation, so nothing is sent there. */
    private fun cancelOnServer(message: JsonObject) {
        if (message.str("method") == "initialize" || (isStateless && config.transport == TransportType.HTTP)) return
        val params = Json.obj("requestId" to message.get("id"), "reason" to "Cancelled by the user")
        runCatching { executor.execute { runCatching { notify("notifications/cancelled", params) } } }
    }

    private fun notify(method: String, params: JsonObject?) {
        val message = Json.obj("jsonrpc" to "2.0", "method" to method)
        params?.let { message.add("params", it) }
        val headers = if (isStateless) McpHeaders.forRequest(message, protocolVersion, null) else legacyHeaders()
        requireTransport().send(message, headers)
    }

    private fun requireTransport() =
        transport?.takeUnless { closed } ?: throw ConnectionClosedException("Not connected")

    private fun legacyHeaders() = mapOf("MCP-Protocol-Version" to protocolVersion)

    private fun clientInfo() = Json.obj("name" to "mcp-request-intellij", "version" to "0.1.0")

    private fun clientCapabilities() = Json.obj(
        "elicitation" to Json.obj("form" to JsonObject(), "url" to JsonObject()),
        "sampling" to JsonObject(),
        "roots" to JsonObject(),
    )

    // endregion
    // region Server-initiated messages

    private fun answer(method: String, params: JsonObject): JsonObject = when (method) {
        "elicitation/create" -> listener.onElicitation(params)
        "sampling/createMessage" -> listener.onSampling(params)
        "roots/list" -> Json.obj("roots" to config.roots.map { root ->
            val uri = if (root.startsWith("file:")) root else Path.of(root).toUri().toString()
            Json.obj("uri" to uri, "name" to uri.trimEnd('/').substringAfterLast('/'))
        })
        "ping" -> JsonObject()
        else -> throw UnsupportedOperationException("Method not found: $method")
    }

    private inner class Handler : TransportHandler {
        @Volatile
        var owner: Transport? = null

        override fun onTraffic(outgoing: Boolean, message: JsonObject) = listener.onTraffic(outgoing, message)
        override fun onLog(level: LogLevel, text: String) = listener.onLog(level, text)

        override fun onClosed(reason: String) {
            if (connected && !closed && owner === transport) listener.onClosed(reason)
        }

        override fun onMessage(message: JsonObject) {
            if (!message.has("id")) {
                listener.onNotification(message)
                return
            }
            if (isStateless) {
                val method = message.str("method")
                listener.onLog(LogLevel.WARNING, "Ignored a server request, which the stateless protocol does not allow: $method")
                return
            }
            // Answering may take the user a while; the reader thread has to keep going.
            executor.execute {
                val reply = Json.obj("jsonrpc" to "2.0", "id" to message.get("id"))
                try {
                    reply.add("result", answer(message.str("method").orEmpty(), message.obj("params") ?: JsonObject()))
                } catch (e: RequestDeclinedException) {
                    reply.add("error", Json.obj("code" to -1, "message" to e.message))
                } catch (e: UnsupportedOperationException) {
                    reply.add("error", Json.obj("code" to -32601, "message" to e.message))
                } catch (e: Exception) {
                    reply.add("error", Json.obj("code" to -32603, "message" to (e.message ?: "Internal error")))
                }
                runCatching { requireTransport().send(reply, legacyHeaders()) }
                    .onFailure { if (!closed) listener.onLog(LogLevel.ERROR, "Could not answer the server: ${it.message}") }
            }
        }
    }

    // endregion

    override fun close() {
        if (closed) return
        closed = true
        transport?.close()
        executor.shutdownNow()
    }

    companion object {
        private const val META = "io.modelcontextprotocol"
        private const val HEADER_MISMATCH = -32020
        private const val MISSING_CAPABILITY = -32021
        private const val UNSUPPORTED_VERSION = -32022
        private const val MAX_INPUT_ROUNDS = 25

        private fun JsonObject.errorCode(): Int? = obj("error")?.long("code")?.toInt()

        fun describeError(response: JsonObject): String {
            val error = response.obj("error") ?: return "unexpected answer"
            return "${error.str("message") ?: "unknown error"} (${error.str("code") ?: "no code"})"
        }
    }
}
