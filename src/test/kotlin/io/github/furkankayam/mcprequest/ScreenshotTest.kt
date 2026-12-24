package io.github.furkankayam.mcprequest

import com.intellij.ide.ui.laf.UiThemeProviderListManager
import com.intellij.ide.ui.laf.darcula.DarculaLaf
import com.intellij.openapi.editor.colors.EditorColorsManager
import com.intellij.openapi.editor.colors.impl.EditorColorsSchemeImpl
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.IconLoader
import com.intellij.openapi.util.JDOMUtil
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.ui.IconManager
import com.intellij.ui.JBColor
import com.intellij.ui.components.JBList
import com.intellij.ui.components.JBTabbedPane
import com.intellij.ui.icons.CoreIconManager
import com.intellij.util.ui.UIUtil
import com.sun.net.httpserver.HttpServer
import io.github.furkankayam.mcprequest.core.AuthConfig
import io.github.furkankayam.mcprequest.core.AuthType
import io.github.furkankayam.mcprequest.core.Json
import io.github.furkankayam.mcprequest.core.str
import io.github.furkankayam.mcprequest.core.TransportType
import io.github.furkankayam.mcprequest.store.EnvironmentInfo
import io.github.furkankayam.mcprequest.store.KeyValue
import io.github.furkankayam.mcprequest.store.RequestSecrets
import io.github.furkankayam.mcprequest.store.RequestStore
import io.github.furkankayam.mcprequest.store.SavedRequest
import io.github.furkankayam.mcprequest.ui.EnvironmentsEditor
import io.github.furkankayam.mcprequest.ui.RequestPanel
import io.github.furkankayam.mcprequest.ui.SavedRequestsPanel
import java.awt.Component
import java.awt.Container
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import javax.imageio.ImageIO
import javax.swing.JComponent
import javax.swing.SwingUtilities
import javax.swing.UIManager

/** Draws the README pictures from the real panel, connected to a small demo server. Skipped unless asked for. */
class ScreenshotTest : BasePlatformTestCase() {
    override fun setUp() {
        // Before anything loads AllIcons, which would otherwise keep the empty icons that tests use.
        if (System.getProperty("screenshots") != null) {
            IconManager.activate(CoreIconManager())
            IconLoader.activate()
        }
        super.setUp()
    }

    fun testDraw() {
        val target = System.getProperty("screenshots") ?: return
        val previous = UIManager.getLookAndFeel()
        val colors = EditorColorsManager.getInstance()
        val previousScheme = colors.globalScheme
        val server = demoServer()
        try {
            useTheme(dark = true, emptyList())
            val store = RequestStore.getInstance()
            val development = EnvironmentInfo(name = "Development")
            val variables = listOf(
                KeyValue(true, "baseUrl", "http://127.0.0.1:${server.address.port}"),
                KeyValue(true, "token", "dev-1234"),
                KeyValue(true, "city", "Istanbul"),
            )
            val production = listOf(KeyValue(true, "baseUrl", "https://weather.example.com"), KeyValue(true, "token", "prod-5678"))
            store.saveEnvironments(emptyList(), mapOf(
                development to variables, EnvironmentInfo(name = "Staging") to production, EnvironmentInfo(name = "Production") to production,
            ))
            store.activeEnvironment = development
            val url = "{{baseUrl}}/mcp"
            for ((folder, name) in listOf("Weather" to "Daily forecast", "Weather" to "Compare cities", "Weather/Alerts" to "Active alerts", "" to "Scratch")) {
                store.save(SavedRequest(name = name, folder = folder, url = url), RequestSecrets())
            }
            store.save(SavedRequest(name = "Read a file", folder = "Local tools", transport = TransportType.STDIO, command = "npx -y my-server"), RequestSecrets())
            val saved = SavedRequestsPanel(project) {}
            Disposer.register(testRootDisposable, saved)
            saved.select("Daily forecast")
            val editor = EnvironmentsEditor(emptyList(), store.environments().associateWith(store::variables), development)
            val panel = RequestPanel(project)
            Disposer.register(testRootDisposable, panel)
            panel.load(
                SavedRequest(url = url),
                RequestSecrets(auth = AuthConfig(AuthType.OAUTH2)),
            )
            panel.addNotify()
            panel.loadCapabilities()
            pump { panel.isConnected }
            panel.choose(panel.offered.first { it.name == "get_forecast" })
            panel.messageText = Json.pretty(call("get_forecast", "city" to "{{city}}", "days" to 3, "units" to "celsius"))
            panel.run()
            pump { panel.response.shownStatus.startsWith("Success") }

            val tabs = UIUtil.findComponentsOfType(panel, JBTabbedPane::class.java)
            fun open(title: String) =
                tabs.first { it.indexOfTab(title) >= 0 }.let { it.selectedIndex = it.indexOfTab(title) }
            // One panel for both themes, the way it happens when the user switches the theme of a running IDE.
            for (dark in listOf(true, false)) {
                useTheme(dark, listOf(panel, saved, editor))
                fun shot(name: String, width: Int = 1100, height: Int = 680, what: JComponent = panel) =
                    draw(what, File(target, "$name-${if (dark) "dark" else "light"}.png"), width, height)
                open("Message")
                open("Arguments")
                open("Response")
                shot("overview")
                shot("narrow", 420, 860)
                shot("strip", 1300, 340)
                open("Message (JSON)")
                open("Console")
                val log = UIUtil.findComponentOfType(panel.response.console, JBList::class.java)!!
                log.selectedIndex = log.model.size - 1
                // The first drawing gives the list its size, which scrolling to the selected row depends on.
                shot("console")
                log.ensureIndexIsVisible(log.selectedIndex)
                shot("console")
                open("Authorization")
                open("Response")
                shot("authorization")
                shot("environments", 760, 330, editor)
                shot("folders", 420, 260, saved)
            }
            panel.disconnect()
            panel.removeNotify()
        } finally {
            server.stop(0)
            RequestStore.getInstance().run {
                requests().forEach { delete(it.id) }
                saveEnvironments(emptyList(), emptyMap())
                loadState(RequestStore.Data())
            }
            colors.setGlobalScheme(previousScheme)
            JBColor.setDark(false)
            UIManager.setLookAndFeel(previous)
            IconLoader.deactivate()
        }
    }

    private fun useTheme(dark: Boolean, shown: List<JComponent>) {
        UIManager.setLookAndFeel(DarculaLaf())
        val themes = UiThemeProviderListManager.getInstance()
        val theme = checkNotNull(themes.findThemeById(if (dark) "ExperimentalDark" else "ExperimentalLight")) {
            "Themes: " + themes.getLaFs().joinToString { it.id }
        }
        theme.installTheme(UIManager.getLookAndFeelDefaults())
        JBColor.setDark(dark)
        IconLoader.setUseDarkIcons(dark)
        val colors = EditorColorsManager.getInstance()
        // Tests only register the classic schemes, so the one that belongs to the theme is read from its file.
        val file = "/themes/expUI/expUI_${if (dark) "dark" else "light"}Scheme.xml"
        val scheme = EditorColorsSchemeImpl(colors.getScheme(if (dark) "Darcula" else "Default"))
        scheme.readExternal(JDOMUtil.load(DarculaLaf::class.java.getResourceAsStream(file)!!))
        colors.setGlobalScheme(scheme)
        shown.forEach(SwingUtilities::updateComponentTreeUI)
    }

    private fun pump(condition: () -> Boolean) {
        val end = System.currentTimeMillis() + 20_000
        while (!condition()) {
            assertTrue("Timed out", System.currentTimeMillis() < end)
            PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
            Thread.sleep(10)
        }
    }

    private fun draw(panel: JComponent, file: File, width: Int, height: Int) {
        panel.setSize(width, height)
        repeat(4) {
            layout(panel)
            PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
        }
        val image = BufferedImage(width * 2, height * 2, BufferedImage.TYPE_INT_RGB)
        val graphics = image.createGraphics()
        graphics.scale(2.0, 2.0)
        graphics.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
        graphics.setRenderingHint(RenderingHints.KEY_FRACTIONALMETRICS, RenderingHints.VALUE_FRACTIONALMETRICS_OFF)
        panel.paint(graphics)
        graphics.dispose()
        file.parentFile.mkdirs()
        ImageIO.write(image, "png", file)
    }

    private fun demoServer(): HttpServer {
        val answers = mapOf(
            "server/discover" to """{"supportedVersions":["2026-07-28"],"capabilities":{"tools":{},"resources":{},"prompts":{}},
                "_meta":{"$META/serverInfo":{"name":"weather-demo","version":"1.4.0"}}}""",
            "tools/list" to """{"tools":[
                {"name":"get_forecast","description":"Daily weather forecast for a city","inputSchema":{"type":"object","required":["city"],"properties":{
                  "city":{"type":"string","description":"City name"},
                  "days":{"type":"integer","description":"How many days, 1 to 7","default":3},
                  "units":{"type":"string","enum":["celsius","fahrenheit"]}}}},
                {"name":"get_alerts","description":"Active weather alerts","inputSchema":{"type":"object"}},
                {"name":"compare_cities","description":"Compare the weather of two cities","inputSchema":{"type":"object"}},
                {"name":"search_stations","description":"Find weather stations nearby","inputSchema":{"type":"object"}}]}""",
            "resources/list" to """{"resources":[{"uri":"weather://stations","name":"stations"}]}""",
            "resources/templates/list" to """{"resourceTemplates":[{"uriTemplate":"weather://city/{name}","name":"city"}]}""",
            "prompts/list" to """{"prompts":[{"name":"plan_trip","description":"Plan a trip around the weather"}]}""",
        )
        val forecast = """{"city":"Istanbul","units":"celsius","days":[{"day":"Mon","high":12,"low":7,"sky":"cloudy"},
            {"day":"Tue","high":14,"low":8,"sky":"sunny"},{"day":"Wed","high":11,"low":6,"sky":"rain"}]}"""
        val server = HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0)
        server.createContext("/mcp") { exchange ->
            val message = Json.parseObject(exchange.requestBody.readBytes().toString(Charsets.UTF_8))
            val result = answers[message.str("method")]?.let(Json::parseObject)
                ?: Json.obj("content" to listOf(Json.obj("type" to "text", "text" to forecast)))
            val answer = Json.obj("jsonrpc" to "2.0", "id" to message.get("id"), "result" to result)
            val body = Json.compact.toJson(answer).toByteArray()
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.start()
        return server
    }
}

/** Lays out a tree that is not on screen. */
fun layout(component: Component) {
    component.doLayout()
    if (component is Container) component.components.forEach(::layout)
}
