package io.github.furkankayam.mcprequest.ui

import com.google.gson.JsonObject
import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.execution.configurations.PathEnvironmentVariableUtil
import com.intellij.icons.AllIcons
import com.intellij.ide.BrowserUtil
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.editor.event.DocumentEvent
import com.intellij.openapi.editor.event.DocumentListener
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.util.SystemInfo
import com.intellij.ui.CollectionComboBoxModel
import com.intellij.ui.JBSplitter
import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTabbedPane
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.components.JBTextField
import com.intellij.util.concurrency.AppExecutorUtil
import com.intellij.util.execution.ParametersListUtil
import com.intellij.util.net.ssl.CertificateManager
import com.intellij.util.ui.FormBuilder
import com.intellij.util.ui.JBUI
import io.github.furkankayam.mcprequest.core.AuthType
import io.github.furkankayam.mcprequest.core.CancelToken
import io.github.furkankayam.mcprequest.core.HttpStatusException
import io.github.furkankayam.mcprequest.core.ImportedServer
import io.github.furkankayam.mcprequest.core.Json
import io.github.furkankayam.mcprequest.core.LogLevel
import io.github.furkankayam.mcprequest.core.McpCancelledException
import io.github.furkankayam.mcprequest.core.McpException
import io.github.furkankayam.mcprequest.core.McpListener
import io.github.furkankayam.mcprequest.core.McpSession
import io.github.furkankayam.mcprequest.core.OAuthClient
import io.github.furkankayam.mcprequest.core.OAuthTokens
import io.github.furkankayam.mcprequest.core.ProcessLauncher
import io.github.furkankayam.mcprequest.core.ProtocolMode
import io.github.furkankayam.mcprequest.core.SchemaFields
import io.github.furkankayam.mcprequest.core.ServerConfig
import io.github.furkankayam.mcprequest.core.TransportType
import io.github.furkankayam.mcprequest.core.Variables
import io.github.furkankayam.mcprequest.core.obj
import io.github.furkankayam.mcprequest.core.str
import io.github.furkankayam.mcprequest.store.KeyValue
import io.github.furkankayam.mcprequest.store.RequestSecrets
import io.github.furkankayam.mcprequest.store.EnvironmentInfo
import io.github.furkankayam.mcprequest.store.RequestStore
import io.github.furkankayam.mcprequest.store.StoreListener
import io.github.furkankayam.mcprequest.store.SavedRequest
import java.awt.BorderLayout
import java.awt.FlowLayout
import java.io.File
import javax.net.ssl.SSLContext
import javax.swing.JButton
import javax.swing.JPanel
import javax.swing.SwingUtilities

/** One MCP request tab: connection settings on top, message in the middle, response below. */
class RequestPanel(private val project: Project) : JPanel(BorderLayout()), Disposable {
    private enum class State { DISCONNECTED, CONNECTING, CONNECTED }

    private val transport = ComboBox(TransportType.entries.toTypedArray())
    private val address = JBTextField()
    private val connectButton = JButton()
    private val runButton = JButton("Run", AllIcons.Actions.Execute)
    private val status = JBLabel()
    private val activeEnvironment = ComboBox<EnvironmentInfo>().apply { setMinimumAndPreferredWidth(JBUI.scale(170)) }
    private val environmentBar = JPanel(BorderLayout(JBUI.scale(6), 0)).apply {
        add(activeEnvironment, BorderLayout.CENTER)
        add(ActionLink("Edit") { editEnvironments(project) }, BorderLayout.EAST)
    }
    private val statusBar = JPanel(BorderLayout(JBUI.scale(8), JBUI.scale(4)))

    private val capabilities = CapabilityPanel(::select)
    private val description = plainText(muted = true)
    private val formHolder = JPanel(BorderLayout())
    private val messageEditor = JsonEditor(project, viewer = false)
    private val messageError = JBLabel().apply { foreground = JBUI.CurrentTheme.Label.errorForeground() }
    private val argumentTabs = JBTabbedPane()
    private val subscribeButton = JButton("Subscribe").apply { isVisible = false }

    private val configTabs = JBTabbedPane()
    private val auth = AuthPanel(::requestToken)
    private val headers = KeyValuePanel()
    private val environment = KeyValuePanel()
    private val protocol = ComboBox(ProtocolMode.entries.toTypedArray())
    private val strictSsl = JBCheckBox("Verify the server's SSL certificate", true)
    private val timeout = JBTextField("0")
    private val logLevel = ComboBox(arrayOf("", "debug", "info", "notice", "warning", "error", "critical", "alert", "emergency"))
    private val workingDirectory = JBTextField().apply { emptyText.text = project.basePath ?: "" }
    private val roots = JBTextArea(3, 40).apply { emptyText.text = "One folder per line. Empty: nothing is shared." }
    private val settingsHolder = JPanel(BorderLayout())
    val response = ResponsePanel(project)

    private var saved = SavedRequest()
    private var urlText = ""
    private var commandText = ""
    private var shownTransport = TransportType.HTTP
    private var state = State.DISCONNECTED
    private var running = false
    private var session: McpSession? = null
    private var cancel = CancelToken()
    private var selected: Capability? = null
    private var form: SchemaForm? = null
    private var syncing = false

    @Volatile
    private var disposed = false

    /** Called with the new title when the request is saved or loaded. */
    var onRename: (String) -> Unit = {}

    private val buttons = JPanel(FlowLayout(FlowLayout.RIGHT, JBUI.scale(4), 0)).apply {
        add(connectButton)
        add(runButton)
    }
    private val bar = JPanel(BorderLayout(JBUI.scale(4), JBUI.scale(4)))
    private val mainSplitter = JBSplitter(true, "McpRequest.vertical", 0.58f)
    private val messageSplitter = JBSplitter(false, "McpRequest.horizontal", 0.4f)

    init {
        bar.apply {
            border = JBUI.Borders.empty(6, 8, 2, 8)
            add(transport, BorderLayout.WEST)
            add(address, BorderLayout.CENTER)
            add(buttons, BorderLayout.EAST)
        }
        val top = JPanel(BorderLayout()).apply {
            add(bar, BorderLayout.CENTER)
            add(statusBar.apply {
                border = JBUI.Borders.empty(0, 10, 4, 14)
                add(status, BorderLayout.CENTER)
                add(environmentBar, BorderLayout.EAST)
            }, BorderLayout.SOUTH)
        }
        add(top, BorderLayout.NORTH)
        add(mainSplitter.apply {
            setHonorComponentsMinimumSize(false)
            firstComponent = configTabs
            secondComponent = response
        }, BorderLayout.CENTER)

        val formTab = JPanel(BorderLayout()).apply {
            val head = JPanel(BorderLayout()).apply {
                border = JBUI.Borders.empty(8, 8, 0, 8)
                add(description, BorderLayout.CENTER)
                add(subscribeButton, BorderLayout.EAST)
            }
            add(head, BorderLayout.NORTH)
            add(formHolder, BorderLayout.CENTER)
        }
        argumentTabs.addTab("Arguments", formTab)
        argumentTabs.addTab("Message (JSON)", JPanel(BorderLayout()).apply {
            add(messageEditor, BorderLayout.CENTER)
            add(messageError, BorderLayout.SOUTH)
        })
        configTabs.addTab("Message", messageSplitter.apply {
            setHonorComponentsMinimumSize(false)
            firstComponent = capabilities
            secondComponent = argumentTabs
        })

        showEnvironments()
        activeEnvironment.addActionListener {
            if (!syncing) RequestStore.getInstance().activeEnvironment = activeEnvironment.item?.takeIf { it != NO_ENVIRONMENT }
        }
        ApplicationManager.getApplication().messageBus.connect(this).subscribe(RequestStore.CHANGES, object : StoreListener {
            override fun requestsChanged() = ui { followStore() }
            override fun environmentsChanged(valuesChanged: Boolean) = ui {
                showEnvironments()
                if (valuesChanged) environmentChanged()
            }
        })

        transport.addActionListener { transportChanged() }
        connectButton.addActionListener { if (state == State.DISCONNECTED) loadCapabilities() else disconnect() }
        runButton.addActionListener { if (running) cancel.cancel() else run() }
        address.addActionListener { if (state == State.DISCONNECTED) loadCapabilities() }
        subscribeButton.addActionListener { toggleSubscription() }
        messageEditor.addDocumentListener(object : DocumentListener {
            override fun documentChanged(event: DocumentEvent) = messageEdited()
        })
        transport.selectedItem = TransportType.HTTP
        transportChanged()
        showForm(null)
        updateState()
    }

    // region Layout

    /** Tool windows can be a wide strip, a narrow column or anything between, so the parts are arranged to fit. */
    override fun doLayout() {
        val narrow = width < JBUI.scale(NARROW)
        val strip = height < JBUI.scale(SHORT) && width >= JBUI.scale(WIDE)
        // A narrow window gives the address a row of its own.
        val side = if (narrow) BorderLayout.SOUTH else BorderLayout.EAST
        for ((parent, part) in listOf(bar to buttons, statusBar to environmentBar)) {
            if ((parent.layout as BorderLayout).getConstraints(part) != side) {
                parent.remove(part)
                parent.add(part, side)
            }
        }
        // In a wide strip the response sits next to the message, not below it.
        mainSplitter.setOrientationIfChanged(vertical = !strip)
        val messageWidth = if (strip) width / 2 else width
        messageSplitter.setOrientationIfChanged(vertical = messageWidth < JBUI.scale(STACK_MESSAGE) && !strip)
        super.doLayout()
    }

    // endregion
    // region Request data

    private fun transportChanged() {
        if (shownTransport == TransportType.HTTP) urlText = address.text else commandText = address.text
        showTransport(transport.selectedItem as TransportType)
    }

    private fun showTransport(type: TransportType) {
        shownTransport = type
        val http = type == TransportType.HTTP
        address.text = if (http) urlText else commandText
        address.emptyText.text = if (http) "https://example.com/mcp" else "npx -y @modelcontextprotocol/server-everything"
        while (configTabs.tabCount > 1) configTabs.removeTabAt(1)
        if (http) {
            configTabs.addTab("Authorization", scrollable(auth))
            configTabs.addTab("Headers", headers)
        } else {
            configTabs.addTab("Process Environment", environment)
        }
        settingsHolder.removeAll()
        settingsHolder.add(FormBuilder.createFormBuilder().apply {
            addLabeledComponent("MCP protocol version:", protocol)
            if (http) addLabeledComponent("Strict SSL:", strictSsl) else addLabeledComponent("Working directory:", workingDirectory)
            addLabeledComponent("Request timeout (ms, 0 = none):", timeout)
            addLabeledComponent("Server log level:", logLevel)
            addLabeledComponent("Roots:", JBScrollPane(roots), true)
            addComponentFillVertically(JPanel(), 0)
        }.panel.apply { border = JBUI.Borders.empty(8) })
        configTabs.addTab("Settings", scrollable(settingsHolder))
        // Tabs of the other transport are not part of the window, so they missed any theme change since.
        for (index in 1 until configTabs.tabCount) SwingUtilities.updateComponentTreeUI(configTabs.getComponentAt(index))
    }

    val isBlank: Boolean get() = address.text.isBlank() && state == State.DISCONNECTED

    val savedId: String get() = saved.id

    val requestName: String get() = saved.name

    val folder: String get() = saved.folder

    fun snapshot(name: String = saved.name, folder: String = saved.folder): SavedRequest {
        val http = shownTransport == TransportType.HTTP
        return saved.copy(
            name = name,
            folder = folder,
            transport = shownTransport,
            url = if (http) address.text else urlText,
            command = if (http) commandText else address.text,
            workingDirectory = workingDirectory.text,
            protocol = protocol.selectedItem as ProtocolMode,
            strictSsl = strictSsl.isSelected,
            timeoutMs = timeout.text.trim().toLongOrNull()?.coerceAtLeast(0) ?: 0,
            logLevel = logLevel.selectedItem as String,
            roots = roots.text,
            message = messageEditor.text,
        )
    }

    fun secrets() = RequestSecrets(headers.values, environment.values, auth.config)

    fun load(request: SavedRequest, secrets: RequestSecrets) {
        disconnect()
        saved = request
        urlText = request.url
        commandText = request.command
        // Set directly: going through the listener would store the old address first.
        shownTransport = request.transport
        address.text = if (request.transport == TransportType.HTTP) urlText else commandText
        transport.selectedItem = request.transport
        showTransport(request.transport)
        workingDirectory.text = request.workingDirectory
        protocol.selectedItem = request.protocol
        strictSsl.isSelected = request.strictSsl
        timeout.text = request.timeoutMs.toString()
        logLevel.selectedItem = request.logLevel
        roots.text = request.roots
        headers.values = secrets.headers
        environment.values = secrets.environment
        auth.config = secrets.auth
        selected = null
        capabilities.show(emptyList())
        showForm(null)
        messageEditor.text = request.message
        onRename(request.name)
    }

    fun load(server: ImportedServer) {
        val request = SavedRequest(
            name = server.name,
            transport = if (server.url != null) TransportType.HTTP else TransportType.STDIO,
            url = server.url.orEmpty(),
            command = ParametersListUtil.join(server.command),
            workingDirectory = server.workingDirectory.orEmpty(),
        )
        load(request, RequestSecrets(
            headers = server.headers.map { KeyValue(true, it.key, it.value) },
            environment = server.environment.map { KeyValue(true, it.key, it.value) },
        ))
    }

    fun save(name: String, folder: String) {
        saved = snapshot(name, folder)
        val request = saved
        val secrets = secrets()
        onRename(name)
        background {
            try {
                RequestStore.getInstance().save(request, secrets)
                ui { setStatus("Saved \"$name\"") }
            } catch (e: Exception) {
                ui { setStatus("Could not save: ${e.message}", error = true) }
            }
        }
    }

    /** The request may be renamed or moved in the folder tree while it is open here. */
    private fun followStore() {
        val stored = RequestStore.getInstance().requests().firstOrNull { it.id == saved.id } ?: return
        if (stored.name == saved.name && stored.folder == saved.folder) return
        saved = saved.copy(name = stored.name, folder = stored.folder)
        onRename(stored.name)
    }

    // endregion
    // region Environment

    private fun showEnvironments() {
        val store = RequestStore.getInstance()
        syncing = true
        try {
            activeEnvironment.model = CollectionComboBoxModel(listOf(NO_ENVIRONMENT) + store.environments(), store.activeEnvironment ?: NO_ENVIRONMENT)
        } finally {
            syncing = false
        }
    }

    /**
     * Address, headers and authorization were resolved when the connection was made. Going on would send messages for
     * the new environment to the server of the old one. Variables in the message are filled in for each call anyway.
     */
    private fun environmentChanged() {
        if (state == State.DISCONNECTED) return
        val usesVariables = "{{" in Json.compact.toJson(snapshot().copy(message = "")) || "{{" in Json.compact.toJson(secrets())
        if (!usesVariables) return
        disconnect()
        setStatus("Disconnected because the environment changed")
    }

    // endregion
    // region Message

    private fun select(capability: Capability) {
        selected = capability
        showForm(capability)
        val values = SchemaFields.defaults(capability.fields)
        form?.setValues(values)
        writeMessage(capability.message(values))
        updateSubscribeButton()
    }

    private fun showForm(capability: Capability?) {
        formHolder.removeAll()
        form = null
        description.text = when {
            capability == null -> "Load capabilities and choose a tool, resource or prompt, or write the message as JSON."
            capability.fields.isEmpty() -> capability.description.ifBlank { capability.title } + "\n\nThis takes no arguments."
            else -> capability.description
        }
        if (capability != null && capability.fields.isNotEmpty()) {
            val created = SchemaForm(capability.fields, ::formEdited)
            form = created
            formHolder.add(JBScrollPane(created).apply { border = JBUI.Borders.empty() }, BorderLayout.CENTER)
        }
        subscribeButton.isVisible = false
        formHolder.revalidate()
        formHolder.repaint()
    }

    private fun formEdited() {
        val capability = selected ?: return
        val values = form?.values() ?: return
        val fresh = capability.message(values)
        val current = Json.parseObjectOrNull(messageEditor.text)
        val arguments = current?.obj("params")?.obj("arguments")
        if (current != null && arguments != null && targets(current, capability)) {
            // Keep whatever the user added by hand next to the known arguments.
            capability.fields.forEach { arguments.remove(it.name) }
            values.entrySet().forEach { (key, value) -> arguments.add(key, value) }
            writeMessage(current)
        } else {
            writeMessage(fresh)
        }
    }

    private fun writeMessage(message: JsonObject) {
        syncing = true
        try {
            messageEditor.show(Json.pretty(message))
            messageError.text = ""
        } finally {
            syncing = false
        }
        updateSubscribeButton()
    }

    private fun messageEdited() {
        if (syncing) return
        val parsed = runCatching { Json.parseObject(messageEditor.text) }
        messageError.text = if (messageEditor.text.isBlank()) "" else parsed.exceptionOrNull()?.message.orEmpty()
        val message = parsed.getOrNull() ?: return
        val capability = selected ?: return
        if (targets(message, capability)) message.obj("params")?.obj("arguments")?.let { form?.setValues(it) }
    }

    private fun targets(message: JsonObject, capability: Capability): Boolean {
        val method = when (capability.kind) {
            CapabilityKind.TOOL -> "tools/call"
            CapabilityKind.PROMPT -> "prompts/get"
            else -> return false
        }
        return message.str("method") == method && message.obj("params")?.str("name") == capability.name
    }

    // endregion
    // region Connection

    /** Reads the UI on the EDT and returns a function that finishes the work, slow parts included, off it. */
    private fun prepareConfig(variables: Variables, request: SavedRequest, secrets: RequestSecrets): Pair<ServerConfig, OAuthTokens?> {
        val http = request.transport == TransportType.HTTP
        var authorization = secrets.auth.resolve(variables)
        val url = variables.resolve(request.url.trim())
        var tokens = authorization.oauth
        if (http && authorization.type == AuthType.OAUTH2 && tokens != null) {
            // A token belongs to the server it was issued for.
            if (!tokens.isFor(url)) tokens = null
            else if (tokens.isExpired() && tokens.refreshToken != null) {
                tokens = runCatching { oauth(request).refresh(tokens!!) }
                    .onFailure { log(LogLevel.WARNING, "Could not refresh the access token: ${it.message}") }
                    .getOrNull()
            }
            authorization = authorization.copy(oauth = tokens)
        }
        val allHeaders = secrets.headers.filter { it.enabled && it.key.isNotBlank() }
            .map { variables.resolve(it.key) to variables.resolve(it.value) }
        val authHeader = authorization.header()
        val config = ServerConfig(
            transport = request.transport,
            url = if (http) authorization.applyToUrl(url) else "",
            command = if (http) emptyList() else ParametersListUtil.parse(variables.resolve(request.command.trim())),
            headers = allHeaders.filter { authHeader == null || !it.first.equals(authHeader.first, ignoreCase = true) } + listOfNotNull(authHeader),
            environment = secrets.environment.filter { it.enabled && it.key.isNotBlank() }
                .associate { variables.resolve(it.key) to variables.resolve(it.value) },
            workingDirectory = variables.resolve(request.workingDirectory.trim()).ifEmpty { project.basePath },
            protocol = request.protocol,
            strictSsl = request.strictSsl,
            requestTimeoutMs = request.timeoutMs,
            logLevel = request.logLevel.ifEmpty { null },
            roots = request.roots.lines().map { variables.resolve(it.trim()) }.filter { it.isNotEmpty() },
        )
        return config to tokens
    }

    fun loadCapabilities(then: () -> Unit = {}) {
        if (state != State.DISCONNECTED) return
        if (address.text.isBlank()) {
            setStatus(if (shownTransport == TransportType.HTTP) "Enter the server URL" else "Enter the server command", error = true)
            address.requestFocusInWindow()
            return
        }
        val request = snapshot()
        val secrets = secrets()
        val token = CancelToken()
        cancel = token
        state = State.CONNECTING
        updateState()
        setStatus("Connecting…")
        background {
            var created: McpSession? = null
            var missing = emptySet<String>()
            try {
                val variables = loadVariables()
                val (config, tokens) = prepareConfig(variables, request, secrets)
                missing = variables.missing
                warnAboutMissing(variables)
                val listener = Listener()
                created = McpSession(config, LAUNCHER, listener, sslContext(request))
                listener.session = created
                ui { if (cancel === token) session = created }
                if (token.isCancelled) throw McpCancelledException()
                created.connect(token)
                val found = fetchCapabilities(created, token)
                val connected = created
                ui {
                    if (cancel !== token || token.isCancelled) {
                        background { connected.close() }
                        return@ui
                    }
                    if (tokens != null && request.transport == TransportType.HTTP) auth.tokens = tokens
                    state = State.CONNECTED
                    session = connected
                    showCapabilities(found)
                    updateState()
                    setStatus(describeServer(connected))
                    then()
                }
            } catch (e: Exception) {
                created?.close()
                ui { if (cancel === token) connectionFailed(e, request, secrets, missing, then) }
            }
        }
    }

    private fun connectionFailed(e: Exception, request: SavedRequest, secrets: RequestSecrets, missing: Set<String>, then: () -> Unit) {
        val tokenIsFresh = authorizing
        state = State.DISCONNECTED
        session = null
        updateState()
        if (e is McpCancelledException) {
            setStatus("Cancelled")
            return
        }
        val unauthorized = e is HttpStatusException && e.status == 401
        if (unauthorized && secrets.auth.type == AuthType.OAUTH2 && !tokenIsFresh) {
            requestToken { loadCapabilities(then) }
            return
        }
        val hint = when {
            missing.isNotEmpty() -> "\n\n" + describeMissing(missing)
            unauthorized -> "\n\nThe server requires authorization. Set it up in the Authorization tab; many servers use OAuth 2.1."
            else -> ""
        }
        log(LogLevel.ERROR, e.message ?: e.toString())
        setStatus("Could not connect", error = true)
        response.showFailure((e.message ?: e.toString()) + hint)
        if (unauthorized) configTabs.selectedIndex = configTabs.indexOfTab("Authorization")
    }

    private fun fetchCapabilities(from: McpSession, token: CancelToken): List<Capability> =
        from.listTools(token).map { Capability(CapabilityKind.TOOL, it) } +
            from.listResources(token).map { Capability(CapabilityKind.RESOURCE, it) } +
            from.listResourceTemplates(token).map { Capability(CapabilityKind.TEMPLATE, it) } +
            from.listPrompts(token).map { Capability(CapabilityKind.PROMPT, it) }

    private fun showCapabilities(found: List<Capability>) {
        capabilities.show(found)
        val current = selected
        if (current != null) {
            val updated = found.firstOrNull { it.kind == current.kind && it.name == current.name }
            if (updated != null && updated != current) capabilities.select(updated)
        } else {
            // Reconnect a saved message with the tool or prompt it was written for.
            val message = Json.parseObjectOrNull(messageEditor.text) ?: return
            val match = found.firstOrNull { targets(message, it) } ?: return
            capabilities.select(match)
            writeMessage(message)
            message.obj("params")?.obj("arguments")?.let { form?.setValues(it) }
        }
    }

    private fun describeServer(connected: McpSession): String {
        val name = connected.serverInfo.str("title") ?: connected.serverInfo.str("name") ?: "server"
        val version = connected.serverInfo.str("version")?.let { " $it" }.orEmpty()
        return "Connected to $name$version  •  MCP ${connected.protocolVersion}"
    }

    private fun reloadCapabilities() {
        val current = session ?: return
        background {
            try {
                val found = fetchCapabilities(current, CancelToken())
                ui { if (session === current) showCapabilities(found) }
            } catch (e: Exception) {
                log(LogLevel.WARNING, "Could not reload the server's lists: ${e.message}")
            }
        }
    }

    fun disconnect() {
        val current = session
        cancel.cancel()
        session = null
        if (state != State.DISCONNECTED) setStatus("Disconnected")
        state = State.DISCONNECTED
        running = false
        updateState()
        if (current != null) background { current.close() }
    }

    // endregion
    // region Running

    fun run() {
        if (running) return
        if (messageEditor.text.isBlank()) {
            if (state == State.DISCONNECTED) loadCapabilities() else setStatus("Choose a tool, resource or prompt first", error = true)
            return
        }
        val errors = form?.errors().orEmpty()
        if (errors.isNotEmpty()) {
            response.showFailure(errors.joinToString("\n"))
            return
        }
        val message = try {
            Json.parseObject(messageEditor.text)
        } catch (e: IllegalArgumentException) {
            response.showFailure(e.message.orEmpty())
            return
        }
        when (state) {
            State.DISCONNECTED -> loadCapabilities { run() }
            State.CONNECTING -> {}
            State.CONNECTED -> send(message)
        }
    }

    private fun send(message: JsonObject) {
        val current = session ?: return
        val token = CancelToken()
        cancel = token
        running = true
        updateState()
        response.showRunning(message.str("method").orEmpty())
        val fields = selected?.takeIf { targets(message, it) }?.fields.orEmpty()
        background {
            val result = runCatching {
                val variables = loadVariables()
                val resolved = variables.resolve(message) as JsonObject
                val written = message.obj("params")?.obj("arguments")
                if (written != null) SchemaFields.restoreTypes(fields, written, resolved.obj("params")!!.obj("arguments")!!)
                warnAboutMissing(variables)
                val start = System.nanoTime()
                current.send(resolved, token) to (System.nanoTime() - start) / 1_000_000
            }
            ui {
                if (cancel !== token) return@ui
                running = false
                updateState()
                result.onSuccess { (answer, millis) -> response.showResponse(answer, millis) }
                    .onFailure {
                        log(LogLevel.ERROR, it.message ?: it.toString())
                        response.showFailure(it.message ?: it.toString())
                    }
            }
        }
    }

    private fun toggleSubscription() {
        val current = session ?: return
        val uri = resourceUri() ?: return
        subscribeButton.isEnabled = false
        background {
            val result = runCatching { if (current.isSubscribed(uri)) current.unsubscribe(uri) else current.subscribe(uri) }
            ui {
                subscribeButton.isEnabled = true
                updateSubscribeButton()
                result.onFailure { setStatus(it.message.orEmpty(), error = true) }
            }
        }
    }

    private fun resourceUri(): String? =
        Json.parseObjectOrNull(messageEditor.text)?.takeIf { it.str("method") == "resources/read" }?.obj("params")?.str("uri")

    private fun updateSubscribeButton() {
        val current = session
        val uri = resourceUri()
        val supported = current?.capabilities?.obj("resources")?.get("subscribe")?.asBoolean == true
        subscribeButton.isVisible = supported && uri != null
        if (current != null && uri != null) subscribeButton.text = if (current.isSubscribed(uri)) "Unsubscribe" else "Subscribe"
    }

    // endregion
    // region OAuth

    private var authorizing = false

    private fun requestToken() = requestToken {}

    private fun requestToken(then: () -> Unit) {
        if (authorizing) {
            cancel.cancel()
            return
        }
        val request = snapshot()
        val secrets = secrets()
        val token = CancelToken()
        cancel = token
        authorizing = true
        auth.setBusy(true)
        setStatus("Waiting for authorization in the browser…")
        background {
            val result = runCatching {
                val variables = loadVariables()
                val config = secrets.auth.resolve(variables)
                oauth(request).authorize(variables.resolve(request.url.trim()), config.clientId, config.clientSecret, config.scope, token)
            }
            ui {
                auth.setBusy(false)
                result.onSuccess {
                    auth.tokens = it
                    setStatus("Access token received")
                    // Still marked as authorizing, so a server that rejects a fresh token cannot start a loop.
                    then()
                }.onFailure {
                    log(LogLevel.ERROR, it.message ?: it.toString())
                    setStatus("Authorization failed", error = true)
                    response.showFailure(it.message ?: it.toString())
                }
                if (state != State.CONNECTING) authorizing = false
            }
        }
    }

    private fun oauth(request: SavedRequest) =
        OAuthClient(request.strictSsl, sslContext(request), { BrowserUtil.browse(it) }, { log(LogLevel.INFO, it) })

    // endregion
    // region Helpers

    private fun sslContext(request: SavedRequest): SSLContext? =
        if (request.transport == TransportType.HTTP && request.strictSsl) CertificateManager.getInstance().sslContext else null

    private fun loadVariables() =
        Variables(RequestStore.getInstance().activeVariables())

    private fun warnAboutMissing(variables: Variables) {
        if (variables.missing.isNotEmpty()) log(LogLevel.WARNING, describeMissing(variables.missing))
    }

    private fun describeMissing(names: Set<String>): String {
        val environment = RequestStore.getInstance().activeEnvironment?.name?.let { "the environment \"$it\"" } ?: "the globals, and no environment is selected"
        return "Not defined in $environment: ${names.joinToString { "{{$it}}" }}"
    }

    private fun updateState() {
        connectButton.text = when (state) {
            State.DISCONNECTED -> "Load Capabilities"
            State.CONNECTING -> "Cancel"
            State.CONNECTED -> "Disconnect"
        }
        runButton.text = if (running) "Cancel" else "Run"
        runButton.icon = if (running) AllIcons.Actions.Suspend else AllIcons.Actions.Execute
        runButton.isEnabled = state != State.CONNECTING
        val editable = state == State.DISCONNECTED
        listOf(transport, address, protocol, strictSsl, timeout, logLevel, workingDirectory, roots).forEach { it.isEnabled = editable }
        if (state != State.CONNECTING) authorizing = false
        updateSubscribeButton()
    }

    val statusText: String get() = status.text
    val isConnected: Boolean get() = state == State.CONNECTED
    val offered: List<Capability> get() = capabilities.capabilities
    var messageText: String
        get() = messageEditor.text
        set(value) {
            messageEditor.text = value
        }

    fun choose(capability: Capability) = capabilities.select(capability)

    private fun setStatus(text: String, error: Boolean = false) {
        // The text may contain names sent by the server.
        status.putClientProperty("html.disable", true)
        status.text = text
        status.foreground = if (error) JBUI.CurrentTheme.Label.errorForeground() else JBUI.CurrentTheme.ContextHelp.FOREGROUND
    }

    private fun log(level: LogLevel, text: String) = ui {
        val icon = when (level) {
            LogLevel.INFO -> AllIcons.General.Information
            LogLevel.WARNING -> AllIcons.General.Warning
            LogLevel.ERROR -> AllIcons.General.Error
            LogLevel.STDERR -> AllIcons.Debugger.Console
        }
        response.console.add(icon, text, text)
    }

    private fun background(action: () -> Unit) = AppExecutorUtil.getAppExecutorService().execute(action)

    private fun ui(action: () -> Unit) =
        ApplicationManager.getApplication().invokeLater({ if (!disposed) action() }, { disposed })

    override fun dispose() {
        disposed = true
        cancel.cancel()
        session?.let { current -> background { current.close() } }
        session = null
    }

    private inner class Listener : McpListener {
        @Volatile
        var session: McpSession? = null

        private val serverName get() = session?.serverInfo?.str("name") ?: "The server"

        override fun onTraffic(outgoing: Boolean, message: JsonObject) {
            val id = message.get("id")?.toString()
            val what = message.str("method") ?: if (message.has("error")) "error" else "result"
            val title = if (id == null) what else "$what  #$id"
            val text = Json.pretty(message)
            ui {
                response.console.add(if (outgoing) AllIcons.General.ArrowUp else AllIcons.General.ArrowDown, title, text)
                // Shows what a slow connection is waiting for.
                if (outgoing && state == State.CONNECTING && this@RequestPanel.session === session) setStatus("Connecting… ($what)")
            }
        }

        override fun onLog(level: LogLevel, text: String) = log(level, text)

        override fun onNotification(message: JsonObject) {
            val method = message.str("method").orEmpty()
            val params = message.obj("params")
            val summary = params?.str("message") ?: params?.get("data")?.toString() ?: params?.str("uri")
            val title = method.removePrefix("notifications/") + if (summary == null) "" else ": $summary"
            val text = Json.pretty(message)
            ui {
                response.notifications.add(AllIcons.Toolwindows.Notifications, title, text)
                if (method.endsWith("/list_changed")) reloadCapabilities()
            }
        }

        override fun onElicitation(params: JsonObject) = ask { ElicitationDialog(project, serverName, params).ask() }
        override fun onSampling(params: JsonObject) = ask { SamplingDialog(project, serverName, params).ask() }

        private fun ask(question: () -> JsonObject): JsonObject {
            var result: Result<JsonObject>? = null
            ApplicationManager.getApplication().invokeAndWait {
                if (!disposed) result = runCatching(question)
            }
            return (result ?: throw McpCancelledException()).getOrThrow()
        }

        override fun onClosed(reason: String) {
            val closedSession = session
            log(LogLevel.ERROR, reason)
            ui {
                if (this@RequestPanel.session === closedSession) {
                    disconnect()
                    setStatus(reason, error = true)
                }
            }
        }
    }

    // endregion

    companion object {
        private val NO_ENVIRONMENT = EnvironmentInfo("", "No Environment")

        private const val NARROW = 560
        private const val STACK_MESSAGE = 620
        private const val WIDE = 900
        private const val SHORT = 460

        /** Uses the login shell environment on macOS and quotes arguments correctly for .cmd files on Windows. */
        val LAUNCHER = ProcessLauncher { config ->
            val line = GeneralCommandLine(config.command)
                .withParentEnvironmentType(GeneralCommandLine.ParentEnvironmentType.CONSOLE)
                .withEnvironment(config.environment)
                .withCharset(Charsets.UTF_8)
            config.workingDirectory?.let(::File)?.takeIf { it.isDirectory }?.let { line.withWorkingDirectory(it.toPath()) }
            if (SystemInfo.isWindows) line.exePath = findOnWindows(line.exePath)
            try {
                line.createProcess()
            } catch (e: com.intellij.execution.ExecutionException) {
                throw McpException("Cannot start \"${config.command.first()}\": ${e.message}", e)
            }
        }

        /** Windows itself only finds .exe files, yet npx, uvx and friends are often .cmd scripts. */
        private fun findOnWindows(name: String): String {
            if (File(name).isAbsolute || '.' in File(name).name) return name
            val extensions = System.getenv("PATHEXT")?.split(';')?.filter { it.isNotBlank() } ?: listOf(".exe", ".cmd", ".bat")
            return extensions.firstNotNullOfOrNull { PathEnvironmentVariableUtil.findInPath(name + it.lowercase()) }?.path ?: name
        }
    }
}
