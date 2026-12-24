package io.github.furkankayam.mcprequest.ui

import com.google.gson.JsonObject
import com.intellij.ide.BrowserUtil
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.ValidationInfo
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.components.JBTextField
import com.intellij.util.ui.FormBuilder
import com.intellij.util.ui.JBUI
import io.github.furkankayam.mcprequest.core.ConfigImport
import io.github.furkankayam.mcprequest.core.ImportedServer
import io.github.furkankayam.mcprequest.core.Json
import io.github.furkankayam.mcprequest.core.RequestDeclinedException
import io.github.furkankayam.mcprequest.core.SchemaFields
import io.github.furkankayam.mcprequest.core.arr
import io.github.furkankayam.mcprequest.core.obj
import io.github.furkankayam.mcprequest.core.objects
import io.github.furkankayam.mcprequest.core.str
import io.github.furkankayam.mcprequest.store.Folders
import java.awt.BorderLayout
import java.awt.event.ActionEvent
import javax.swing.Action
import javax.swing.JComponent
import javax.swing.JPanel

/** The server asks the user for data (form mode) or to visit a page (url mode). */
class ElicitationDialog(project: Project, private val serverName: String, private val params: JsonObject) :
    DialogWrapper(project) {
    private val url = params.str("url").takeIf { params.str("mode") == "url" }
    private val form = SchemaForm(SchemaFields.fromSchema(params.obj("requestedSchema")))

    // Must exist before init() below, which asks for the actions.
    private val decline = object : DialogWrapperAction("Decline") {
        override fun doAction(e: ActionEvent) = close(DECLINED)
    }

    init {
        title = "Elicitation"
        setOKButtonText(if (url == null) "Accept" else "Open in Browser")
        form.setValues(SchemaFields.defaults(SchemaFields.fromSchema(params.obj("requestedSchema"))))
        init()
    }

    override fun createCenterPanel(): JComponent {
        val panel = JPanel(BorderLayout(0, JBUI.scale(8)))
        val header = FormBuilder.createFormBuilder()
            .addComponent(plainText("$serverName asks:", muted = true))
            .addComponent(plainText(params.str("message").orEmpty()))
            .panel
        panel.add(header, BorderLayout.NORTH)
        panel.add(if (url != null) plainText(url) else JBScrollPane(form).apply { border = JBUI.Borders.empty() }, BorderLayout.CENTER)
        panel.preferredSize = JBUI.size(480, if (url != null) 140 else 360)
        return panel
    }

    override fun createActions(): Array<Action> = arrayOf(okAction, decline, cancelAction)

    override fun doValidate(): ValidationInfo? = when {
        url != null -> if (isWebUrl(url)) null else ValidationInfo("Only http and https addresses can be opened")
        else -> form.errors(includeMissing = true).firstOrNull()?.let { ValidationInfo(it) }
    }

    fun ask(): JsonObject {
        show()
        return when (exitCode) {
            OK_EXIT_CODE -> {
                val answer = Json.obj("action" to "accept")
                if (url != null) BrowserUtil.browse(url) else answer.add("content", form.values())
                answer
            }
            DECLINED -> Json.obj("action" to "decline")
            else -> Json.obj("action" to "cancel")
        }
    }

    private companion object {
        const val DECLINED = NEXT_USER_EXIT_CODE
    }
}

internal fun isWebUrl(url: String) =
    url.startsWith("https://", ignoreCase = true) || url.startsWith("http://", ignoreCase = true)

/** The server asks for a model completion; the user plays the model. */
class SamplingDialog(project: Project, private val serverName: String, private val params: JsonObject) :
    DialogWrapper(project) {
    private val request = JsonEditor(project, viewer = true)
    private val model = JBTextField("mock-model")
    private val answer = JBTextArea(8, 50).apply { lineWrap = true; wrapStyleWord = true }

    init {
        title = "Sampling"
        setOKButtonText("Approve")
        setCancelButtonText("Deny")
        init()
        request.show(Json.pretty(params))
    }

    override fun createCenterPanel(): JComponent {
        val lastMessage = params.arr("messages")?.objects()?.lastOrNull()?.obj("content")?.str("text")
        val header = FormBuilder.createFormBuilder()
            .addComponent(plainText("$serverName wants a model to answer. Write the reply it should receive.", muted = true))
            .addComponent(plainText(lastMessage.orEmpty()))
            .panel
        val reply = FormBuilder.createFormBuilder()
            .addLabeledComponent("Model:", model)
            .addLabeledComponent("Reply:", JBScrollPane(answer), true)
            .panel
        return JPanel(BorderLayout(0, JBUI.scale(8))).apply {
            add(header, BorderLayout.NORTH)
            add(request, BorderLayout.CENTER)
            add(reply, BorderLayout.SOUTH)
            preferredSize = JBUI.size(560, 460)
        }
    }

    override fun getPreferredFocusedComponent(): JComponent = answer

    fun ask(): JsonObject {
        if (!showAndGet()) throw RequestDeclinedException("The user denied the sampling request")
        return Json.obj(
            "role" to "assistant",
            "content" to Json.obj("type" to "text", "text" to answer.text),
            "model" to model.text,
            "stopReason" to "endTurn",
        )
    }
}

class ImportDialog(project: Project) : DialogWrapper(project) {
    private val input = JsonEditor(project, viewer = false)
    var servers: List<ImportedServer> = emptyList()
        private set

    init {
        title = "Import MCP Server Configuration"
        setOKButtonText("Import")
        init()
    }

    override fun createCenterPanel(): JComponent = JPanel(BorderLayout(0, JBUI.scale(8))).apply {
        add(JBLabel("Paste the server's JSON configuration, for example the content of mcp.json:"), BorderLayout.NORTH)
        add(input, BorderLayout.CENTER)
        preferredSize = JBUI.size(560, 320)
    }

    override fun getPreferredFocusedComponent(): JComponent = input

    override fun doValidate(): ValidationInfo? = try {
        servers = ConfigImport.parse(input.text)
        null
    } catch (e: IllegalArgumentException) {
        ValidationInfo(e.message ?: "Invalid configuration", input)
    }
}

/** Asks for a name and the folder around it, for requests as well as for folders. */
class PlaceDialog(
    project: Project,
    title: String,
    name: String,
    folder: String,
    folders: List<String>,
    /** The folder being moved, which cannot end up inside itself. */
    private val moving: String? = null,
) : DialogWrapper(project) {
    private val nameField = JBTextField(name, 30)
    private val folderBox = ComboBox((listOf("") + folders).toTypedArray()).apply {
        isEditable = true
        selectedItem = folder
    }

    val name: String get() = nameField.text.trim()
    val folder: String get() = Folders.normalize(folderBox.editor.item?.toString().orEmpty())

    /** For folders, whose name may itself contain "/" to create several at once. */
    val path: String get() = Folders.child(folder, name)

    init {
        this.title = title
        init()
    }

    override fun createCenterPanel(): JComponent = FormBuilder.createFormBuilder()
        .addLabeledComponent("Name:", nameField)
        .addLabeledComponent("Folder:", folderBox)
        .addTooltip("Leave empty for the top level. Use / for folders inside folders.")
        .panel

    override fun getPreferredFocusedComponent(): JComponent = nameField

    override fun doValidate(): ValidationInfo? = when {
        name.isEmpty() -> ValidationInfo("Enter a name", nameField)
        moving != null && Folders.contains(moving, folder) -> ValidationInfo("A folder cannot be moved into itself", folderBox)
        moving != null && path != moving && Folders.contains(moving, path) -> ValidationInfo("A folder cannot be moved into itself", nameField)
        else -> null
    }
}
