package io.github.furkankayam.mcprequest

import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.toolWindow.ToolWindowHeadlessManagerImpl
import com.intellij.util.execution.ParametersListUtil
import com.intellij.util.ui.UIUtil
import io.github.furkankayam.mcprequest.core.AuthConfig
import io.github.furkankayam.mcprequest.core.AuthType
import io.github.furkankayam.mcprequest.core.ImportedServer
import io.github.furkankayam.mcprequest.core.Json
import io.github.furkankayam.mcprequest.core.TransportType
import io.github.furkankayam.mcprequest.store.EnvironmentInfo
import io.github.furkankayam.mcprequest.store.KeyValue
import io.github.furkankayam.mcprequest.store.RequestSecrets
import io.github.furkankayam.mcprequest.store.RequestStore
import io.github.furkankayam.mcprequest.store.SavedRequest
import io.github.furkankayam.mcprequest.ui.EnvironmentsDialog
import io.github.furkankayam.mcprequest.ui.EnvironmentsEditor
import io.github.furkankayam.mcprequest.ui.PlaceDialog
import io.github.furkankayam.mcprequest.ui.SavedRequestsPanel
import io.github.furkankayam.mcprequest.ui.SamplingDialog
import io.github.furkankayam.mcprequest.ui.McpToolWindowFactory
import io.github.furkankayam.mcprequest.ui.ImportDialog
import io.github.furkankayam.mcprequest.ui.ElicitationDialog
import io.github.furkankayam.mcprequest.ui.RequestPanel
import io.github.furkankayam.mcprequest.ui.plainText
import io.github.furkankayam.mcprequest.ui.SchemaForm
import java.awt.Component
import javax.swing.JButton
import javax.swing.JComboBox
import javax.swing.JList
import javax.swing.JTabbedPane
import javax.swing.SwingUtilities
import javax.swing.text.JTextComponent
import org.junit.Assert.assertThrows

/** Drives the real panel against the fake server. */
class RequestPanelTest : BasePlatformTestCase() {
    private fun panel() = RequestPanel(project).also { Disposer.register(testRootDisposable, it) }

    private fun pumpUntil(what: String, condition: () -> Boolean) {
        val end = System.currentTimeMillis() + 20_000
        while (!condition()) {
            if (System.currentTimeMillis() > end) fail("Timed out waiting for $what")
            PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
            Thread.sleep(10)
        }
    }

    private fun connect(panel: RequestPanel) {
        panel.loadCapabilities()
        pumpUntil("connection (${panel.statusText}, ${panel.response.shownText})") { panel.isConnected }
    }

    private fun run(panel: RequestPanel): String {
        panel.run()
        pumpUntil("response") { !panel.response.shownStatus.startsWith("Running") }
        return panel.response.shownText
    }

    fun testHttpToolRoundTrip() {
        FakeHttpServer(stateless = true).use { server ->
            val panel = panel()
            panel.load(SavedRequest(url = server.url), RequestSecrets())
            connect(panel)
            assertTrue(panel.statusText, panel.statusText.startsWith("Connected to fake 2"))
            panel.choose(panel.offered.first { it.name == "add" })
            assertTrue(panel.messageText, "\"b\": 2" in panel.messageText)

            // Typing in the form updates the message, editing the message updates the form.
            val form = UIUtil.findComponentOfType(panel, SchemaForm::class.java)!!
            val first = UIUtil.uiTraverser(form).filter(JTextComponent::class.java).first { it.isEditable }!!
            first.text = "40"
            assertTrue(panel.messageText, "\"a\": 40" in panel.messageText)
            panel.messageText = panel.messageText.replace("40", "41").replace("\"b\": 2", "\"b\": 2, \"extra\": true")
            assertEquals("41", first.text)
            first.text = "42"
            assertTrue(panel.messageText, "\"extra\": true" in panel.messageText)

            assertEquals("44", run(panel))
            RequestStore.getInstance().saveEnvironments(listOf(KeyValue(true, "forty", "40")), emptyMap())
            first.text = "{{forty}}"
            assertTrue(panel.messageText, "\"a\": \"{{forty}}\"" in panel.messageText)
            assertEquals("42", run(panel))
            assertTrue(panel.response.shownStatus, panel.response.shownStatus.startsWith("Success"))
            assertTrue(panel.response.notifications.titles.toString(), "progress: adding" in panel.response.notifications.titles)
            assertTrue(panel.response.console.titles.any { it.startsWith("tools/call") })
            panel.disconnect()
            assertFalse(panel.isConnected)
        }
    }

    fun testStdioThroughTheRealLauncher() {
        val panel = panel()
        val command = ParametersListUtil.join(fakeStdioCommand("legacy"))
        panel.load(SavedRequest(transport = TransportType.STDIO, command = command), RequestSecrets(environment = listOf(KeyValue(true, "FAKE_ENV", "x"))))
        connect(panel)
        panel.choose(panel.offered.first { it.name == "review" })
        panel.messageText = """{"method":"prompts/get","params":{"name":"review","arguments":{"code":"x=1"}}}"""
        assertTrue("Review x=1" in run(panel))
        assertTrue("ready x" in panel.response.console.titles)
        panel.disconnect()
    }

    fun testSavedRequestKeepsSecretsOutOfTheSettingsFile() {
        val store = RequestStore.getInstance()
        val request = SavedRequest(name = "Mine", url = "https://x/mcp", message = "{}")
        val secrets = RequestSecrets(headers = listOf(KeyValue(true, "K", "s3cret")), auth = AuthConfig(AuthType.BEARER, token = "t0ken"))
        store.save(request, secrets)
        try {
            assertFalse(store.state.requests.any { "s3cret" in it || "t0ken" in it })
            assertEquals(request, store.requests().single { it.id == request.id })
            assertEquals(secrets, store.secrets(request.id))
            val panel = panel()
            panel.load(request, secrets)
            assertEquals(request, panel.snapshot())
            assertEquals(secrets, panel.secrets())
        } finally {
            store.delete(request.id)
        }
        assertEquals(RequestSecrets(), store.secrets(request.id))
    }

    fun testTheActiveEnvironmentReachesTheServer() {
        FakeHttpServer(stateless = true).use { server ->
            val store = RequestStore.getInstance()
            val dev = EnvironmentInfo(name = "Development")
            val prod = EnvironmentInfo(name = "Production")
            store.saveEnvironments(
                listOf(KeyValue(true, "base", server.base), KeyValue(true, "token", "from-globals")),
                mapOf(
                    dev to listOf(KeyValue(true, "token", "dev-token"), KeyValue(false, "base", "http://unused")),
                    prod to listOf(KeyValue(true, "token", "prod-token")),
                ),
            )
            assertFalse(store.state.environments.any { "token" in it })
            val panel = panel()
            panel.load(SavedRequest(url = "{{base}}/mcp"), RequestSecrets(auth = AuthConfig(AuthType.BEARER, token = "{{token}}")))
            fun sentToken(): String? {
                connect(panel)
                return server.requests.last().first["authorization"]
            }
            assertEquals("Bearer from-globals", sentToken())

            // A connection made for one environment is not used for another.
            store.activeEnvironment = dev
            pumpUntil("disconnect") { !panel.isConnected }
            assertEquals("Disconnected because the environment changed", panel.statusText)
            assertEquals("Bearer dev-token", sentToken())

            // Names do not matter to a connection, values do.
            store.saveEnvironments(store.globals(), mapOf(dev.copy(name = "Local") to store.variables(dev), prod to store.variables(prod)))
            PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
            assertTrue(panel.isConnected)
            assertEquals("Local", store.activeEnvironment?.name)

            // Deleting the active environment falls back to the globals.
            store.saveEnvironments(store.globals(), mapOf(prod to store.variables(prod)))
            pumpUntil("disconnect") { !panel.isConnected }
            assertNull(store.activeEnvironment)
            assertEquals(emptyList<KeyValue>(), store.variables(dev))
            assertEquals("Bearer from-globals", sentToken())
            panel.disconnect()
        }
    }

    fun testAnEnvironmentChangeLeavesOtherConnectionsAlone() {
        FakeHttpServer(stateless = true).use { server ->
            val panel = panel()
            panel.load(SavedRequest(url = server.url), RequestSecrets())
            connect(panel)
            val environment = EnvironmentInfo(name = "Dev")
            RequestStore.getInstance().saveEnvironments(emptyList(), mapOf(environment to listOf(KeyValue(true, "a", "b"))))
            RequestStore.getInstance().activeEnvironment = environment
            PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
            assertTrue(panel.isConnected)
            panel.disconnect()
        }
    }

    fun testUndefinedVariablesAreNamed() {
        val panel = panel()
        panel.load(SavedRequest(url = "{{nowhere}}/mcp"), RequestSecrets())
        panel.loadCapabilities()
        pumpUntil("failure") { panel.statusText == "Could not connect" }
        assertTrue(panel.response.shownText, "{{nowhere}}" in panel.response.shownText && "no environment is selected" in panel.response.shownText)
    }

    fun testEnvironmentsEditor() {
        val dev = EnvironmentInfo(name = "Dev")
        val editor = EnvironmentsEditor(listOf(KeyValue(true, "g", "1")), mapOf(dev to listOf(KeyValue(true, "token", "d"))), dev)
        assertEquals("d", editor.variables.single().value)
        editor.variables = listOf(KeyValue(true, "token", "d2"))
        editor.duplicate()
        editor.variables = listOf(KeyValue(true, "token", "copy"))
        editor.select(null)
        assertEquals("1", editor.variables.single().value)
        editor.variables = listOf(KeyValue(true, "g", "2"))
        assertEquals("2", editor.globals.single().value)
        assertEquals(mapOf("Dev" to "d2", "Dev Copy" to "copy"), editor.environments.entries.associate { it.key.name to it.value.single().value })
        assertNull(editor.problem())
        editor.add("Dev", emptyList())
        assertTrue(editor.problem()!!, "two environments" in editor.problem()!!)
    }

    fun testFolders() {
        val store = RequestStore.getInstance()
        val tree = SavedRequestsPanel(project) {}
        Disposer.register(testRootDisposable, tree)
        fun rows(): List<String> {
            PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
            return tree.rows
        }
        val forecast = SavedRequest(name = "Forecast", folder = "Weather/Public")
        val secrets = RequestSecrets(auth = AuthConfig(AuthType.BEARER, token = "t"))
        store.save(forecast, secrets)
        store.save(SavedRequest(name = "Loose"), RequestSecrets())
        store.addFolder(" Empty / Inner ")
        assertEquals(listOf("Empty/", "  Inner/", "Weather/", "  Public/", "    Forecast", "Loose"), rows())

        // An open tab follows, so saving it again does not bring the old place back.
        val panel = panel()
        var title = ""
        panel.onRename = { title = it }
        panel.load(forecast, secrets)
        store.moveFolder("Weather", "Empty/Climate")
        store.relocate(forecast.id, "Daily", "Empty/Climate/Public")
        assertEquals(listOf("Empty/", "  Climate/", "    Public/", "      Daily", "  Inner/", "Loose"), rows())
        assertEquals("Daily", title)
        assertEquals("Empty/Climate/Public", panel.folder)
        assertEquals(secrets, store.secrets(forecast.id))

        // A similar name is not the same folder.
        store.addFolder("Emptyish")
        assertThrows(IllegalArgumentException::class.java) { store.moveFolder("Empty", "Empty/Inner/Empty") }
        store.deleteFolder("Empty")
        assertEquals(listOf("Emptyish/", "Loose"), rows())
        assertEquals(RequestSecrets(), store.secrets(forecast.id))
    }

    fun testRequestsSavedBeforeFoldersExistedStillLoad() {
        val old = """{"id":"old","name":"Old","transport":"HTTP","url":"https://x/mcp"}"""
        RequestStore.getInstance().loadState(RequestStore.Data().apply { requests.add(old) })
        val request = RequestStore.getInstance().requests().single()
        assertEquals("", request.folder)
        assertEquals("https://x/mcp", request.url)
    }

    override fun tearDown() {
        try {
            val store = RequestStore.getInstance()
            store.requests().forEach { store.delete(it.id) }
            store.saveEnvironments(emptyList(), emptyMap())
            store.loadState(RequestStore.Data())
        } catch (e: Throwable) {
            addSuppressedException(e)
        } finally {
            super.tearDown()
        }
    }

    fun testFailuresAreShown() {
        FakeHttpServer(stateless = true, oauth = true).use { server ->
            val panel = panel()
            panel.load(SavedRequest(url = server.url), RequestSecrets())
            panel.loadCapabilities()
            pumpUntil("failure") { panel.statusText == "Could not connect" }
            assertTrue(panel.response.shownText, "HTTP 401" in panel.response.shownText && "Authorization tab" in panel.response.shownText)
        }
    }

    fun testImportSwitchesTransport() {
        val panel = panel()
        panel.load(ImportedServer("files", null, listOf("npx", "-y", "my pkg"), mapOf("A" to "b"), emptyMap(), null))
        val snapshot = panel.snapshot()
        assertEquals(TransportType.STDIO, snapshot.transport)
        assertEquals(listOf("npx", "-y", "my pkg"), ParametersListUtil.parse(snapshot.command))
        assertEquals("", snapshot.url)
        assertEquals("b", panel.secrets().environment.single().value)
    }

    fun testToolWindowOpensWithOneRequest() {
        val window = ToolWindowHeadlessManagerImpl.MockToolWindow(project)
        McpToolWindowFactory().createToolWindowContent(project, window)
        val content = window.contentManager.contents.single()
        assertTrue(content.component is RequestPanel)
        assertEquals("New MCP Request", content.displayName)
        window.contentManager.removeAllContents(true)
    }

    fun testEverythingFitsAtAnySize() {
        val panel = panel()
        val sizes = listOf(320 to 700, 420 to 900, 600 to 600, 800 to 500, 1200 to 300, 1400 to 900)
        // Twice, to also cover growing and shrinking back.
        for ((width, height) in sizes + sizes.reversed()) {
            panel.setSize(width, height)
            repeat(4) { layout(panel) }
            for (type in listOf(JButton::class.java, JTabbedPane::class.java, JTextComponent::class.java, JList::class.java)) {
                for (part in UIUtil.findComponentsOfType(panel, type).filter { shows(it, panel) && it.parent !is JComboBox<*> }) {
                    val bounds = SwingUtilities.convertRectangle(part.parent, part.bounds, panel)
                    val where = "${type.simpleName} at $bounds in ${width}x$height"
                    assertTrue(where, bounds.x >= 0 && bounds.maxX <= width)
                    assertTrue(where, bounds.width >= minOf(40, part.preferredSize.width) && bounds.height > 0)
                }
            }
        }
    }

    private fun shows(part: Component, root: Component): Boolean =
        generateSequence(part) { it.parent }.takeWhile { it !== root }.all { it.isVisible }

    fun testTextKeepsItsFontWhenTheThemeChanges() {
        val text = plainText("Daily weather forecast")
        SwingUtilities.updateComponentTreeUI(text)
        assertEquals(UIUtil.getLabelFont().family, text.font.family)
    }

    fun testDialogsOpen() {
        val schema = """{"type":"object","properties":{"name":{"type":"string"}},"required":["name"]}"""
        val dialogs = listOf(
            ElicitationDialog(project, "fake", Json.obj("message" to "Name?", "requestedSchema" to Json.parse(schema))),
            ElicitationDialog(project, "fake", Json.obj("mode" to "url", "url" to "https://example.com", "message" to "Go")),
            SamplingDialog(project, "fake", Json.obj("messages" to emptyList<String>())),
            ImportDialog(project),
            EnvironmentsDialog(project, listOf(KeyValue(true, "a", "b")), emptyMap(), null),
            PlaceDialog(project, "Save", "Name", "A/B", listOf("A", "A/B")).also { assertEquals("A/B/Name", it.path) },
        )
        dialogs.forEach { it.close(DialogWrapper.CANCEL_EXIT_CODE) }
    }
}
