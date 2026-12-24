package io.github.furkankayam.mcprequest

import com.google.gson.JsonObject
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import io.github.furkankayam.mcprequest.core.Json
import io.github.furkankayam.mcprequest.core.OAuthClient
import io.github.furkankayam.mcprequest.core.arr
import io.github.furkankayam.mcprequest.core.obj
import io.github.furkankayam.mcprequest.core.str
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

const val META = "io.modelcontextprotocol"

/**
 * A small MCP server used by the tests. [ask] performs a server-initiated request and only works in the legacy era;
 * [emit] sends a notification tied to the current request.
 */
class FakeLogic(private val stateless: Boolean) {
    private val tools = listOf(
        tool("add", """{"type":"object","properties":{"a":{"type":"integer"},"b":{"type":"integer","default":2}},"required":["a"]}"""),
        tool("greet", """{"type":"object","properties":{"region":{"type":"string","x-mcp-header":"Region"}}}"""),
        tool("ask_name", """{"type":"object"}"""),
        tool("ask_model", """{"type":"object"}"""),
        tool("slow", """{"type":"object"}"""),
        tool("broken_header", """{"type":"object","properties":{"x":{"type":"number","x-mcp-header":"X"}}}"""),
    )

    private fun tool(name: String, schema: String) =
        Json.obj("name" to name, "description" to "The $name tool", "inputSchema" to Json.parse(schema))

    fun handle(message: JsonObject, emit: (JsonObject) -> Unit, ask: (String, JsonObject) -> JsonObject): JsonObject {
        val id = message.get("id")
        val params = message.obj("params") ?: JsonObject()
        fun ok(result: JsonObject): JsonObject {
            if (stateless && !result.has("resultType")) result.addProperty("resultType", "complete")
            return Json.obj("jsonrpc" to "2.0", "id" to id, "result" to result)
        }
        fun fail(code: Int, text: String) =
            Json.obj("jsonrpc" to "2.0", "id" to id, "error" to Json.obj("code" to code, "message" to text))
        fun text(value: String) = ok(Json.obj("content" to listOf(Json.obj("type" to "text", "text" to value))))

        if (stateless && params.obj("_meta")?.str("$META/protocolVersion") != "2026-07-28") return fail(-32602, "missing _meta")
        val capabilities = Json.parse("""{"tools":{"listChanged":true},"resources":{"subscribe":true},"prompts":{}}""")
        return when (message.str("method")) {
            "server/discover" -> if (!stateless) fail(-32601, "Method not found") else ok(Json.obj(
                "supportedVersions" to listOf("2026-07-28"),
                "capabilities" to capabilities,
                "_meta" to Json.obj("$META/serverInfo" to Json.obj("name" to "fake", "version" to "2")),
            ))
            "initialize" -> if (stateless) fail(-32601, "Method not found") else ok(Json.obj(
                "protocolVersion" to "2025-06-18",
                "capabilities" to capabilities,
                "serverInfo" to Json.obj("name" to "fake", "version" to "1"),
            ))
            "tools/list" -> if (params.has("cursor")) ok(Json.obj("tools" to tools.drop(2)))
            else ok(Json.obj("tools" to tools.take(2), "nextCursor" to "page2"))
            "resources/list" -> ok(Json.obj("resources" to listOf(Json.obj("uri" to "file:///a.txt", "name" to "a"))))
            "resources/templates/list" -> ok(Json.obj("resourceTemplates" to listOf(Json.obj("uriTemplate" to "file:///{name}", "name" to "any"))))
            "resources/read" -> ok(Json.obj("contents" to listOf(Json.obj("uri" to params.str("uri"), "text" to "content of ${params.str("uri")}"))))
            "resources/subscribe", "resources/unsubscribe" -> ok(JsonObject())
            "prompts/list" -> ok(Json.parse("""{"prompts":[{"name":"review","arguments":[{"name":"code","required":true}]}]}""") as JsonObject)
            "prompts/get" -> ok(Json.obj("messages" to listOf(Json.obj(
                "role" to "user", "content" to Json.obj("type" to "text", "text" to "Review ${params.obj("arguments")?.str("code")}")))))
            "tools/call" -> when (params.str("name")) {
                "add" -> {
                    emit(Json.obj("jsonrpc" to "2.0", "method" to "notifications/progress", "params" to Json.obj(
                        "progressToken" to params.obj("_meta")?.get("progressToken"), "progress" to 1, "message" to "adding")))
                    val arguments = params.obj("arguments")!!
                    text((arguments.get("a").asInt + arguments.get("b").asInt).toString())
                }
                "greet" -> text("hello")
                "ask_name" -> question(params, ask, "elicitation/create", """{"mode":"form","message":"Name?","requestedSchema":{"type":"object","properties":{"name":{"type":"string"}},"required":["name"]}}""",
                    ::ok) { text("Hi ${it.obj("content")?.str("name")} (${it.str("action")})") }
                "ask_model" -> question(params, ask, "sampling/createMessage", """{"messages":[{"role":"user","content":{"type":"text","text":"Capital?"}}],"maxTokens":5}""",
                    ::ok) { text("Model said ${it.obj("content")?.str("text")}") }
                "slow" -> {
                    Thread.sleep(30_000)
                    text("done")
                }
                else -> fail(-32602, "Unknown tool")
            }
            else -> fail(-32601, "Method not found")
        }
    }

    private fun question(
        params: JsonObject, ask: (String, JsonObject) -> JsonObject, method: String, body: String,
        ok: (JsonObject) -> JsonObject, finish: (JsonObject) -> JsonObject,
    ): JsonObject {
        val request = Json.parse(body) as JsonObject
        if (!stateless) return finish(ask(method, request))
        val answer = params.obj("inputResponses")?.obj("q") ?: return ok(Json.obj(
            "resultType" to "input_required",
            "inputRequests" to Json.obj("q" to Json.obj("method" to method, "params" to request)),
            "requestState" to "opaque",
        ))
        check(params.str("requestState") == "opaque")
        return finish(answer)
    }
}

/** The fake server behind Streamable HTTP, optionally protected by OAuth. It never answers the [mute] methods and
 * closes the connection on the [dropped] ones. */
class FakeHttpServer(
    private val stateless: Boolean,
    private val oauth: Boolean = false,
    private val mute: Set<String> = emptySet(),
    private val dropped: Set<String> = emptySet(),
) : AutoCloseable {
    private val logic = FakeLogic(stateless)
    private val waiting = ConcurrentHashMap<String, CompletableFuture<JsonObject>>()
    private val executor = Executors.newCachedThreadPool { Thread(it).apply { isDaemon = true } }
    private val server = HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0)
    private var nextQuestion = 100
    private var challenge = ""
    val base = "http://127.0.0.1:${server.address.port}"
    val url = "$base/mcp"
    val requests = CopyOnWriteArrayList<Pair<Map<String, String>, JsonObject>>()
    val httpMethods = CopyOnWriteArrayList<String>()
    val cancelledStreams = CompletableFuture<Unit>()
    val listenStreams = CopyOnWriteArrayList<HttpExchange>()
    val tokenRequests = CopyOnWriteArrayList<Map<String, String>>()

    init {
        server.executor = executor
        server.createContext("/mcp", ::mcp)
        if (oauth) oauthRoutes()
        server.start()
    }

    private fun mcp(exchange: HttpExchange) {
        httpMethods += exchange.requestMethod
        if (oauth && exchange.requestHeaders.getFirst("Authorization") !in setOf("Bearer token-1", "Bearer token-2")) {
            exchange.responseHeaders.add("WWW-Authenticate",
                "Bearer error=\"invalid_token\", resource_metadata=\"$base/meta/resource\", scope=\"read write\"")
            return reply(exchange, 401, "")
        }
        if (exchange.requestMethod != "POST") return reply(exchange, if (exchange.requestMethod == "DELETE") 200 else 405, "")
        val message = Json.parseObject(exchange.requestBody.readBytes().toString(Charsets.UTF_8))
        val headers = exchange.requestHeaders.entries.associate { it.key.lowercase() to it.value.first() }
        requests += headers to message
        val method = message.str("method")
        if (method in mute) return
        if (method in dropped) return exchange.close()
        if (!stateless) {
            // What the official legacy SDKs do with a request that has no session.
            if (method != "initialize" && headers["mcp-session-id"] != "s1") return reply(exchange, 400, "Bad Request: no session")
            exchange.responseHeaders.add("Mcp-Session-Id", "s1")
        } else if (method != headers["mcp-method"]) {
            return reply(exchange, 400, """{"jsonrpc":"2.0","id":${message.get("id")},"error":{"code":-32020,"message":"Header mismatch"}}""")
        }
        if (method == null) {
            waiting.remove(message.str("id"))?.complete(message.obj("result") ?: message)
            return reply(exchange, 202, "")
        }
        if (!message.has("id")) return reply(exchange, 202, "")
        if (method == "subscriptions/listen") {
            stream(exchange)
            event(exchange, Json.obj("jsonrpc" to "2.0", "method" to "notifications/subscriptions/acknowledged", "params" to JsonObject()))
            // Published last, because from here on the test writes to the stream too.
            listenStreams += exchange
            return
        }
        if (method != "tools/call") {
            val answer = logic.handle(message, {}, { _, _ -> error("not here") })
            return reply(exchange, if (stateless && answer.has("error")) 404 else 200, Json.compact.toJson(answer))
        }
        stream(exchange)
        if (message.obj("params")?.str("name") == "slow") {
            runCatching {
                while (true) {
                    exchange.responseBody.write(":\n".toByteArray())
                    exchange.responseBody.flush()
                    Thread.sleep(50)
                }
            }
            cancelledStreams.complete(Unit)
            return
        }
        val answer = logic.handle(message, { event(exchange, it) }) { question, params ->
            val id = "q${nextQuestion++}"
            val reply = CompletableFuture<JsonObject>()
            waiting[id] = reply
            event(exchange, Json.obj("jsonrpc" to "2.0", "id" to id, "method" to question, "params" to params))
            reply.get(10, TimeUnit.SECONDS)
        }
        event(exchange, answer)
        exchange.close()
    }

    private fun oauthRoutes() {
        route("/meta/resource") { """{"resource":"$url","authorization_servers":["$base/auth"],"scopes_supported":["other"]}""" }
        route("/.well-known/oauth-authorization-server/auth") {
            """{"issuer":"$base/auth","authorization_endpoint":"$base/authorize","token_endpoint":"$base/token",
                "registration_endpoint":"$base/register","code_challenge_methods_supported":["S256"],
                "authorization_response_iss_parameter_supported":true}"""
        }
        route("/register") { """{"client_id":"registered"}""" }
        route("/token") { exchange ->
            val form = OAuthClient.parseQuery(exchange.requestBody.readBytes().toString(Charsets.UTF_8))
            tokenRequests += form
            if (form["grant_type"] == "refresh_token") """{"access_token":"token-2","token_type":"Bearer","expires_in":3600}"""
            else {
                check(OAuthClient.sha256(form["code_verifier"]!!) == challenge)
                """{"access_token":"token-1","token_type":"Bearer","expires_in":3600,"refresh_token":"r1"}"""
            }
        }
    }

    /** Plays the user's browser: approves and follows the redirect back to the client. */
    fun approve(address: java.net.URI, issuer: String = "$base/auth"): Map<String, String> {
        val query = OAuthClient.parseQuery(address.rawQuery)
        challenge = query["code_challenge"]!!
        val back = OAuthClient.form(mapOf("code" to "c1", "state" to query["state"]!!, "iss" to issuer))
        java.net.URI("${query["redirect_uri"]}?$back").toURL().readText()
        return query
    }

    private fun route(path: String, body: (HttpExchange) -> String) {
        server.createContext(path) { reply(it, 200, body(it)) }
    }

    private fun reply(exchange: HttpExchange, status: Int, body: String) {
        val bytes = body.toByteArray()
        exchange.responseHeaders.add("Content-Type", "application/json")
        exchange.sendResponseHeaders(status, if (bytes.isEmpty()) -1 else bytes.size.toLong())
        if (bytes.isNotEmpty()) exchange.responseBody.write(bytes)
        exchange.close()
    }

    private fun stream(exchange: HttpExchange) {
        exchange.responseHeaders.add("Content-Type", "text/event-stream")
        exchange.sendResponseHeaders(200, 0)
        exchange.responseBody.flush()
    }

    fun event(exchange: HttpExchange, message: JsonObject) {
        exchange.responseBody.write("event: message\ndata: ${Json.compact.toJson(message)}\n\n".toByteArray())
        exchange.responseBody.flush()
    }

    override fun close() {
        server.stop(0)
        executor.shutdownNow()
    }
}

/** The fake server as a process. Modes: stateless, legacy, silent (ignores the probe), fragile (dies on the probe). */
object FakeStdioServer {
    @JvmStatic
    fun main(args: Array<String>) {
        val mode = args[0]
        val logic = FakeLogic(mode == "stateless")
        val waiting = ConcurrentHashMap<String, CompletableFuture<JsonObject>>()
        val executor = Executors.newCachedThreadPool { Thread(it).apply { isDaemon = true } }
        val out = System.out.bufferedWriter(Charsets.UTF_8)
        fun write(message: JsonObject) = synchronized(out) {
            out.write(Json.compact.toJson(message) + "\n")
            out.flush()
        }
        java.io.PrintStream(System.err, true, Charsets.UTF_8).println("ready ${System.getenv("FAKE_ENV")}")
        for (line in System.`in`.bufferedReader(Charsets.UTF_8).lineSequence()) {
            val message = Json.parseObject(line)
            val method = message.str("method")
            if (method == "server/discover" && mode == "silent") continue
            if (method == "server/discover" && mode == "fragile") System.exit(3)
            if (method == null) waiting.remove(message.str("id"))?.complete(message.obj("result") ?: message)
            else if (message.has("id") && method != "subscriptions/listen") executor.execute {
                write(logic.handle(message, ::write) { question, params ->
                    val reply = CompletableFuture<JsonObject>()
                    waiting["q1"] = reply
                    write(Json.obj("jsonrpc" to "2.0", "id" to "q1", "method" to question, "params" to params))
                    reply.get(10, TimeUnit.SECONDS)
                })
            }
        }
    }
}
