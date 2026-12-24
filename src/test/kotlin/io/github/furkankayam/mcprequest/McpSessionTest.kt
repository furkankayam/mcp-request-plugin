package io.github.furkankayam.mcprequest

import com.google.gson.JsonObject
import com.intellij.openapi.application.PathManager
import io.github.furkankayam.mcprequest.core.CancelToken
import io.github.furkankayam.mcprequest.core.HttpStatusException
import io.github.furkankayam.mcprequest.core.Json
import io.github.furkankayam.mcprequest.core.LogLevel
import io.github.furkankayam.mcprequest.core.McpCancelledException
import io.github.furkankayam.mcprequest.core.McpException
import io.github.furkankayam.mcprequest.core.McpListener
import io.github.furkankayam.mcprequest.core.McpSession
import io.github.furkankayam.mcprequest.core.McpTimeoutException
import io.github.furkankayam.mcprequest.core.OAuthClient
import io.github.furkankayam.mcprequest.core.ProcessLauncher
import io.github.furkankayam.mcprequest.core.ProtocolMode
import io.github.furkankayam.mcprequest.core.RequestDeclinedException
import io.github.furkankayam.mcprequest.core.ServerConfig
import io.github.furkankayam.mcprequest.core.TransportType
import io.github.furkankayam.mcprequest.core.arr
import io.github.furkankayam.mcprequest.core.obj
import io.github.furkankayam.mcprequest.core.objects
import io.github.furkankayam.mcprequest.core.str
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ProxySelector
import java.net.ServerSocket
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class RecordingListener(private val declineSampling: Boolean = false) : McpListener {
    val notifications = CopyOnWriteArrayList<String>()
    val logs = CopyOnWriteArrayList<String>()
    val closed = CopyOnWriteArrayList<String>()
    override fun onNotification(message: JsonObject) { notifications += message.str("method")!! }
    override fun onLog(level: LogLevel, text: String) { logs += text }
    override fun onClosed(reason: String) { closed += reason }
    override fun onElicitation(params: JsonObject) =
        Json.obj("action" to "accept", "content" to Json.obj("name" to "Furkan"))
    override fun onSampling(params: JsonObject): JsonObject {
        if (declineSampling) throw RequestDeclinedException("no")
        return Json.obj("role" to "assistant", "content" to Json.obj("type" to "text", "text" to "Ankara"), "model" to "m")
    }
}

/** A command line that runs [FakeStdioServer] in its own JVM. */
fun fakeStdioCommand(mode: String): List<String> {
    val classes = listOf(FakeStdioServer::class.java, McpSession::class.java, JsonObject::class.java, Unit::class.java)
    val classPath = classes.map { PathManager.getJarPathForClass(it)!! }.distinct().joinToString(File.pathSeparator)
    val java = File(System.getProperty("java.home"), "bin/java").path
    return listOf(java, "-cp", classPath, FakeStdioServer::class.java.name, mode)
}

fun call(tool: String, vararg arguments: Pair<String, Any?>) =
    Json.obj("method" to "tools/call", "params" to Json.obj("name" to tool, "arguments" to Json.obj(*arguments)))

fun textOf(response: JsonObject): String? = response.obj("result")?.arr("content")?.objects()?.first()?.str("text")

fun waitUntil(what: String, condition: () -> Boolean) {
    val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
    while (!condition()) {
        if (System.nanoTime() > end) throw AssertionError("Timed out waiting for $what")
        Thread.sleep(20)
    }
}

class McpSessionTest {
    private val launcher = ProcessLauncher { config ->
        ProcessBuilder(config.command).apply { environment().putAll(config.environment) }.start()
    }

    private fun http(server: FakeHttpServer, protocol: ProtocolMode = ProtocolMode.AUTO, timeout: Long = 0) =
        ServerConfig(TransportType.HTTP, url = server.url, protocol = protocol, requestTimeoutMs = timeout,
            headers = listOf("X-Custom" to "yes"))

    private fun stdio(mode: String) = ServerConfig(
        TransportType.STDIO, command = fakeStdioCommand(mode), environment = mapOf("FAKE_ENV" to "çalışıyor"))

    private fun exerciseEverything(session: McpSession, listener: RecordingListener, expectedTools: Int) {
        assertEquals("fake", session.serverInfo.str("name"))
        assertEquals(expectedTools, session.listTools().size)
        assertEquals("file:///a.txt", session.listResources().single().str("uri"))
        assertEquals("any", session.listResourceTemplates().single().str("name"))
        assertEquals("review", session.listPrompts().single().str("name"))
        assertEquals("5", textOf(session.send(call("add", "a" to 3, "b" to 2))))
        assertTrue("notifications/progress" in listener.notifications)
        assertEquals("Hi Furkan (accept)", textOf(session.send(call("ask_name"))))
        assertEquals("Model said Ankara", textOf(session.send(call("ask_model"))))
        val unknown = session.send(Json.obj("method" to "no/such/method"))
        assertEquals("-32601", unknown.obj("error")?.str("code"))
    }

    @Test
    fun `auto mode uses the stateless protocol over http`(): Unit = FakeHttpServer(stateless = true).use { server ->
        val listener = RecordingListener()
        McpSession(http(server), launcher, listener).use { session ->
            session.connect()
            assertTrue(session.isStateless)
            // broken_header has an invalid annotation and must be hidden.
            exerciseEverything(session, listener, expectedTools = 5)
            assertTrue(listener.logs.any { "broken_header" in it })

            session.send(call("greet", "region" to "Şişli"))
            val (headers, message) = server.requests.last()
            assertEquals("2026-07-28", headers["mcp-protocol-version"])
            assertEquals("tools/call", headers["mcp-method"])
            assertEquals("greet", headers["mcp-name"])
            assertEquals("=?base64?xZ5pxZ9saQ==?=", headers["mcp-param-region"])
            assertEquals("yes", headers["x-custom"])
            assertNull(headers["mcp-session-id"])
            assertEquals("2026-07-28", message.obj("params")?.obj("_meta")?.str("$META/protocolVersion"))
            assertFalse(server.requests.any { it.second.str("method") == "initialize" })
        }
    }

    @Test
    fun `auto mode falls back to a legacy http session`(): Unit = FakeHttpServer(stateless = false).use { server ->
        val listener = RecordingListener()
        McpSession(http(server), launcher, listener).use { session ->
            session.connect()
            assertFalse(session.isStateless)
            assertEquals("2025-06-18", session.protocolVersion)
            exerciseEverything(session, listener, expectedTools = 6)
            val headers = server.requests.last().first
            assertEquals("s1", headers["mcp-session-id"])
            assertEquals("2025-06-18", headers["mcp-protocol-version"])
            assertNull(headers["mcp-method"])
        }
        assertTrue("DELETE" in server.httpMethods)
    }

    @Test(timeout = 20_000)
    fun `an http server that ignores the probe is still reached`(): Unit =
        FakeHttpServer(stateless = false, mute = setOf("server/discover")).use { server ->
            McpSession(http(server), launcher, RecordingListener(), probeTimeoutMs = 300).use { session ->
                session.connect()
                assertFalse(session.isStateless)
                assertEquals(6, session.listTools().size)
            }
        }

    @Test(timeout = 20_000)
    fun `an http server that never confirms a notification is still reached`(): Unit =
        FakeHttpServer(stateless = false, mute = setOf("notifications/initialized")).use { server ->
            McpSession(http(server), launcher, RecordingListener(), probeTimeoutMs = 300).use { session ->
                session.connect()
                assertEquals(6, session.listTools().size)
            }
        }

    @Test(timeout = 20_000)
    fun `an http server that drops the probe is still reached`(): Unit =
        FakeHttpServer(stateless = false, dropped = setOf("server/discover")).use { server ->
            McpSession(http(server), launcher, RecordingListener()).use { session ->
                session.connect()
                assertEquals(6, session.listTools().size)
            }
        }

    @Test(timeout = 20_000)
    fun `an unreachable server is explained together with the proxy`() {
        val before = ProxySelector.getDefault()
        ServerSocket(0, 5, InetAddress.getLoopbackAddress()).use { silentProxy ->
            ProxySelector.setDefault(ProxySelector.of(InetSocketAddress(silentProxy.inetAddress, silentProxy.localPort)))
            try {
                val config = ServerConfig(TransportType.HTTP, url = "http://mcp.invalid/mcp", requestTimeoutMs = 300)
                val error = assertThrows(McpTimeoutException::class.java) {
                    McpSession(config, launcher, RecordingListener(), probeTimeoutMs = 300).use { it.connect() }
                }
                assertTrue(error.message, "initialize" in error.message!! && ":${silentProxy.localPort}" in error.message!!)
            } finally {
                ProxySelector.setDefault(before)
            }
        }
        FakeHttpServer(stateless = false, dropped = setOf("server/discover", "initialize")).use { server ->
            val error = assertThrows(McpException::class.java) {
                McpSession(http(server), launcher, RecordingListener()).use { it.connect() }
            }
            assertTrue(error.message, "closed before the server answered" in error.message!! && "without a proxy" in error.message!!)
        }
    }

    @Test
    fun `declined sampling reaches a legacy server as an error`(): Unit = FakeHttpServer(stateless = false).use { server ->
        McpSession(http(server, ProtocolMode.LEGACY), launcher, RecordingListener(declineSampling = true)).use { session ->
            session.connect()
            session.send(call("ask_model"))
            assertTrue(server.requests.any { it.second.obj("error")?.str("code") == "-1" })
            assertFalse(server.requests.any { it.second.str("method") == "server/discover" })
        }
    }

    @Test
    fun `stateless mode refuses a legacy server`(): Unit = FakeHttpServer(stateless = false).use { server ->
        McpSession(http(server, ProtocolMode.STATELESS), launcher, RecordingListener()).use { session ->
            assertThrows(McpException::class.java) { session.connect() }
        }
    }

    @Test
    fun `cancelling and timing out close the stream`(): Unit = FakeHttpServer(stateless = true).use { server ->
        McpSession(http(server), launcher, RecordingListener()).use { session ->
            session.connect()
            val cancel = CancelToken()
            thread { Thread.sleep(300); cancel.cancel() }
            assertThrows(McpCancelledException::class.java) { session.send(call("slow"), cancel) }
            server.cancelledStreams.get(10, TimeUnit.SECONDS)
        }
        McpSession(http(server, timeout = 1000), launcher, RecordingListener()).use { session ->
            session.connect()
            assertThrows(McpTimeoutException::class.java) { session.send(call("slow")) }
        }
    }

    @Test
    fun `list changes and resource updates arrive on listen streams`(): Unit = FakeHttpServer(stateless = true).use { server ->
        val listener = RecordingListener()
        McpSession(http(server), launcher, listener).use { session ->
            session.connect()
            waitUntil("listen stream") { server.listenStreams.size == 1 }
            server.event(server.listenStreams[0], Json.obj("jsonrpc" to "2.0", "method" to "notifications/tools/list_changed"))
            waitUntil("notification") { "notifications/tools/list_changed" in listener.notifications }
            session.subscribe("file:///a.txt")
            waitUntil("resource stream") { server.listenStreams.size == 2 }
            assertTrue(session.isSubscribed("file:///a.txt"))
            session.unsubscribe("file:///a.txt")
            assertFalse(session.isSubscribed("file:///a.txt"))
        }
    }

    @Test
    fun `stdio works with stateless and legacy servers`() = exerciseStdio(probeTimeoutMs = 5000)

    /** No server is up within a millisecond, so every probe is answered (or fatal) only after the fallback began. */
    @Test
    fun `stdio works with servers that start slowly`() = exerciseStdio(probeTimeoutMs = 1)

    private fun exerciseStdio(probeTimeoutMs: Long) {
        for (mode in listOf("stateless", "legacy", "silent", "fragile")) {
            val listener = RecordingListener()
            val processes = mutableListOf<Process>()
            val recording = ProcessLauncher { launcher.launch(it).also(processes::add) }
            McpSession(stdio(mode), recording, listener, probeTimeoutMs = probeTimeoutMs).use { session ->
                session.connect()
                assertEquals(mode, mode == "stateless", session.isStateless)
                exerciseEverything(session, listener, expectedTools = 6)
                assertTrue(mode, "ready çalışıyor" in listener.logs)
            }
            assertTrue("$mode left a process behind", processes.none { it.isAlive })
            assertTrue(listener.closed.isEmpty())
        }
    }

    @Test
    fun `a dying server is reported`() {
        val listener = RecordingListener()
        var process: Process? = null
        McpSession(stdio("legacy"), { launcher.launch(it).also { p -> process = p } }, listener).use { session ->
            session.connect()
            process!!.destroyForcibly()
            waitUntil("close event") { listener.closed.isNotEmpty() }
            assertThrows(McpException::class.java) { session.listTools() }
        }
    }

    @Test
    fun `oauth obtains and refreshes a token`(): Unit = FakeHttpServer(stateless = true, oauth = true).use { server ->
        McpSession(http(server), launcher, RecordingListener()).use { session ->
            assertEquals(401, assertThrows(HttpStatusException::class.java) { session.connect() }.status)
        }
        val approved = CompletableFuture<Map<String, String>>()
        val client = OAuthClient(true, null, { address -> thread { approved.complete(server.approve(address)) } }, {})
        val tokens = client.authorize(server.url, "", "", "")
        assertEquals("token-1", tokens.accessToken)
        assertEquals("registered", tokens.clientId)
        val query = approved.get(10, TimeUnit.SECONDS)
        assertEquals("read write", query["scope"])
        assertEquals(server.url, query["resource"])
        assertEquals(server.url, server.tokenRequests.last()["resource"])
        assertTrue(tokens.isFor(server.url))
        assertFalse(tokens.isFor("https://elsewhere.example/mcp"))
        assertEquals("token-2", client.refresh(tokens).accessToken)

        val authorized = http(server).copy(headers = listOf("Authorization" to "Bearer ${tokens.accessToken}"))
        McpSession(authorized, launcher, RecordingListener()).use { it.connect() }
    }

    @Test
    fun `oauth rejects an answer from another issuer`(): Unit = FakeHttpServer(stateless = true, oauth = true).use { server ->
        val client = OAuthClient(true, null, { address -> thread { server.approve(address, issuer = "https://evil.example") } }, {})
        assertThrows(McpException::class.java) { client.authorize(server.url, "", "", "") }
        assertTrue(server.tokenRequests.isEmpty())
    }
}
