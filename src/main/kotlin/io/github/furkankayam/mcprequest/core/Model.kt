package io.github.furkankayam.mcprequest.core

import com.google.gson.JsonObject

enum class TransportType { STDIO, HTTP }

enum class ProtocolMode(val label: String) {
    AUTO("Auto"),
    STATELESS("Stateless (2026-07-28)"),
    LEGACY("Legacy (2025-11-25 and earlier)");

    override fun toString() = label
}

object ProtocolVersions {
    const val STATELESS = "2026-07-28"
    const val LATEST_LEGACY = "2025-11-25"
    val LEGACY = listOf(LATEST_LEGACY, "2025-06-18", "2025-03-26", "2024-11-05")
}

/** Everything needed to open a connection, with variables already resolved. */
data class ServerConfig(
    val transport: TransportType,
    val url: String = "",
    val command: List<String> = emptyList(),
    val headers: List<Pair<String, String>> = emptyList(),
    val environment: Map<String, String> = emptyMap(),
    val workingDirectory: String? = null,
    val protocol: ProtocolMode = ProtocolMode.AUTO,
    val strictSsl: Boolean = true,
    /** 0 waits forever. */
    val requestTimeoutMs: Long = 0,
    val logLevel: String? = null,
    /** Absolute paths or file URIs exposed through roots/list. */
    val roots: List<String> = emptyList(),
)

enum class LogLevel { INFO, WARNING, ERROR, STDERR }

/** Callbacks arrive on background threads. */
interface McpListener {
    fun onTraffic(outgoing: Boolean, message: JsonObject) {}
    fun onLog(level: LogLevel, text: String) {}
    fun onNotification(message: JsonObject) {}

    /** Blocks until the user answers; throws [RequestDeclinedException] when they refuse. */
    fun onElicitation(params: JsonObject): JsonObject
    fun onSampling(params: JsonObject): JsonObject
    fun onClosed(reason: String) {}
}

open class McpException(message: String, cause: Throwable? = null) : Exception(message, cause)
class McpCancelledException : McpException("Cancelled")
class McpTimeoutException(method: String, ms: Long, hint: String? = null) : McpException(
    "No response to $method within " + (if (ms % 1000 == 0L) "${ms / 1000} seconds" else "$ms ms") + hint?.let { "\n\n$it" }.orEmpty())
class ConnectionClosedException(message: String, cause: Throwable? = null) : McpException(message, cause)
class RequestDeclinedException(message: String) : McpException(message)

class HttpStatusException(val status: Int, body: String, val wwwAuthenticate: List<String>, detail: String? = null) :
    McpException("HTTP $status" + (detail ?: body.trim().take(500)).let { if (it.isEmpty()) "" else ": $it" }) {
    /** The JSON-RPC error carried by the body, if there is one. */
    val rpcError: JsonObject? = Json.parseObjectOrNull(body)?.takeIf { it.obj("error") != null }
}
