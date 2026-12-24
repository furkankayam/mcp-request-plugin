package io.github.furkankayam.mcprequest.core

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonPrimitive
import java.io.IOException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

interface TransportHandler {
    /** A notification or a server-initiated request. */
    fun onMessage(message: JsonObject)
    fun onTraffic(outgoing: Boolean, message: JsonObject)
    fun onLog(level: LogLevel, text: String)
    fun onClosed(reason: String)
}

interface Transport : AutoCloseable {
    /** Sends a request. Cancelling the future releases the resources held for it. */
    fun request(message: JsonObject, headers: Map<String, String>): CompletableFuture<JsonObject>

    /** Sends a notification or a response. */
    fun send(message: JsonObject, headers: Map<String, String>)
}

internal fun daemonExecutor(name: String): ExecutorService =
    Executors.newCachedThreadPool { Thread(it, name).apply { isDaemon = true } }

internal fun idKey(id: JsonElement?): String? = (id as? JsonPrimitive)?.asString

internal val JsonObject.isResponse: Boolean get() = !has("method") && (has("result") || has("error"))

fun interface ProcessLauncher {
    fun launch(config: ServerConfig): Process
}

/** Newline-delimited JSON-RPC over the standard streams of a child process. */
class StdioTransport(private val process: Process, private val handler: TransportHandler) : Transport {
    private val pending = ConcurrentHashMap<String, CompletableFuture<JsonObject>>()
    private val writer = process.outputStream.bufferedWriter(Charsets.UTF_8)
    private val closing = AtomicBoolean()

    @Volatile
    private var closedReason: String? = null

    init {
        thread(isDaemon = true, name = "mcp-stdio-stderr") {
            runCatching {
                process.errorStream.bufferedReader(Charsets.UTF_8).forEachLine { handler.onLog(LogLevel.STDERR, it) }
            }
        }
        thread(isDaemon = true, name = "mcp-stdio-stdout") {
            runCatching { process.inputStream.bufferedReader(Charsets.UTF_8).forEachLine(::receive) }
            finish()
        }
    }

    private fun receive(line: String) {
        if (line.isBlank()) return
        val message = Json.parseObjectOrNull(line)
        if (message == null) {
            handler.onLog(LogLevel.WARNING, "Server wrote something to stdout that is not a JSON-RPC message: $line")
            return
        }
        handler.onTraffic(false, message)
        if (message.isResponse) {
            pending.remove(idKey(message.get("id")).orEmpty())?.complete(message)
                ?: handler.onLog(LogLevel.WARNING, "Response for an unknown or cancelled request (id ${message.get("id")})")
        } else {
            handler.onMessage(message)
        }
    }

    private fun finish() {
        val exited = process.waitFor(2, TimeUnit.SECONDS)
        val reason = if (exited) "Server process exited with code ${process.exitValue()}" else "Server closed its output"
        closedReason = reason
        pending.keys.toList().forEach { pending.remove(it)?.completeExceptionally(ConnectionClosedException(reason)) }
        if (!closing.get()) handler.onClosed(reason)
    }

    override fun request(message: JsonObject, headers: Map<String, String>): CompletableFuture<JsonObject> {
        val key = idKey(message.get("id"))!!
        val future = CompletableFuture<JsonObject>()
        pending[key] = future
        future.whenComplete { _, _ -> pending.remove(key) }
        try {
            send(message, headers)
        } catch (e: McpException) {
            future.completeExceptionally(e)
        }
        // The reader may have finished between the check in send() and the registration above.
        closedReason?.let { future.completeExceptionally(ConnectionClosedException(it)) }
        return future
    }

    override fun send(message: JsonObject, headers: Map<String, String>) {
        closedReason?.let { throw ConnectionClosedException(it) }
        handler.onTraffic(true, message)
        try {
            synchronized(writer) {
                writer.write(Json.compact.toJson(message))
                writer.write("\n")
                writer.flush()
            }
        } catch (e: IOException) {
            throw ConnectionClosedException(closedReason ?: "Cannot write to the server process: ${e.message}")
        }
    }

    override fun close() {
        if (!closing.compareAndSet(false, true)) return
        // Launchers such as npx.cmd start the real server as a grandchild, so remember the whole tree.
        val tree = process.descendants().toList()
        // Closing the raw stream, because the writer's lock may be held by a blocked write.
        runCatching { process.outputStream.close() }
        if (!process.waitFor(2, TimeUnit.SECONDS)) process.destroy()
        tree.forEach { if (it.isAlive) it.destroy() }
        if (!process.waitFor(2, TimeUnit.SECONDS)) process.destroyForcibly()
        tree.forEach { if (it.isAlive) it.destroyForcibly() }
    }
}
