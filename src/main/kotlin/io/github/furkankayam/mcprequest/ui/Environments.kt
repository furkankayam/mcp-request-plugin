package io.github.furkankayam.mcprequest.ui

import com.intellij.icons.AllIcons
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.ValidationInfo
import com.intellij.ui.CollectionListModel
import com.intellij.ui.ColoredListCellRenderer
import com.intellij.ui.DocumentAdapter
import com.intellij.ui.JBSplitter
import com.intellij.ui.ToolbarDecorator
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBList
import com.intellij.ui.components.JBTextField
import com.intellij.util.ui.JBUI
import io.github.furkankayam.mcprequest.store.EnvironmentInfo
import io.github.furkankayam.mcprequest.store.KeyValue
import io.github.furkankayam.mcprequest.store.RequestStore
import java.awt.BorderLayout
import javax.swing.JComponent
import javax.swing.JList
import javax.swing.JPanel
import javax.swing.ListSelectionModel
import javax.swing.event.DocumentEvent

/** Lets the user edit all environments, then saves them. */
fun editEnvironments(project: Project) {
    val store = RequestStore.getInstance()
    offEdt(project, { store.globals() to store.environments().associateWith(store::variables) }) { (globals, environments) ->
        val dialog = EnvironmentsDialog(project, globals, environments, store.activeEnvironment)
        if (dialog.showAndGet()) {
            val editor = dialog.editor
            val newGlobals = editor.globals
            val newEnvironments = editor.environments
            offEdt(project, { store.saveEnvironments(newGlobals, newEnvironments) })
        }
    }
}

/** The list of environments on the left, the variables of the selected one on the right. */
class EnvironmentsEditor(
    globals: List<KeyValue>,
    environments: Map<EnvironmentInfo, List<KeyValue>>,
    active: EnvironmentInfo?,
) : JPanel(BorderLayout(0, JBUI.scale(8))) {
    /** [info] is null for the globals. */
    private class Entry(var info: EnvironmentInfo?, var variables: List<KeyValue>)

    private val model = CollectionListModel(
        listOf(Entry(null, globals)) + environments.map { (info, variables) -> Entry(info, variables) },
    )
    private val list = JBList(model).apply {
        selectionMode = ListSelectionModel.SINGLE_SELECTION
        cellRenderer = object : ColoredListCellRenderer<Entry>() {
            override fun customizeCellRenderer(list: JList<out Entry>, value: Entry, index: Int, selected: Boolean, hasFocus: Boolean) {
                icon = if (value.info == null) AllIcons.General.Web else AllIcons.Nodes.Variable
                append(value.info?.name ?: GLOBALS)
            }
        }
    }
    private val nameField = JBTextField()
    private val table = KeyValuePanel()
    private var shown: Entry? = null

    init {
        val decorated = ToolbarDecorator.createDecorator(list)
            .setAddAction { add(freeName("New Environment"), emptyList()) }
            .setRemoveAction {
                val index = list.selectedIndex
                shown = null
                model.remove(index)
                list.selectedIndex = index.coerceAtMost(model.size - 1)
            }
            .setRemoveActionUpdater { list.selectedValue?.info != null }
            .disableUpDownActions()
            .addExtraAction(object : DumbAwareAction("Duplicate", null, AllIcons.Actions.Copy) {
                override fun getActionUpdateThread() = ActionUpdateThread.EDT
                override fun actionPerformed(e: AnActionEvent) = duplicate()
            })
            .createPanel()
        val right = JPanel(BorderLayout(0, JBUI.scale(8))).apply {
            add(JPanel(BorderLayout(JBUI.scale(8), 0)).apply {
                add(JBLabel("Name:"), BorderLayout.WEST)
                add(nameField, BorderLayout.CENTER)
            }, BorderLayout.NORTH)
            add(table, BorderLayout.CENTER)
        }
        add(plainText(
            "Write {{name}} anywhere in a request to use a variable. The selected environment overrides the globals. " +
                "Values are kept in the IDE's password store.", muted = true,
        ), BorderLayout.NORTH)
        add(JBSplitter(false, 0.32f).apply {
            firstComponent = decorated
            secondComponent = right
        }, BorderLayout.CENTER)

        list.addListSelectionListener { if (list.selectedValue !== shown) show(list.selectedValue) }
        nameField.document.addDocumentListener(object : DocumentAdapter() {
            override fun textChanged(e: DocumentEvent) {
                val entry = shown ?: return
                val info = entry.info ?: return
                entry.info = info.copy(name = nameField.text.trim())
                list.repaint()
            }
        })
        list.selectedIndex = model.items.indexOfFirst { it.info?.id == active?.id }.coerceAtLeast(0)
    }

    private fun show(entry: Entry?) {
        keepEdits()
        // While the fields are filled nothing is shown, so the listeners do not write to the wrong entry.
        shown = null
        nameField.text = if (entry == null) "" else entry.info?.name ?: GLOBALS
        nameField.isEnabled = entry?.info != null
        table.values = entry?.variables.orEmpty()
        shown = entry
    }

    private fun keepEdits() {
        shown?.variables = table.values
    }

    private fun freeName(wanted: String): String {
        val taken = model.items.mapNotNull { it.info?.name }
        return if (wanted !in taken) wanted else generateSequence(2) { it + 1 }.map { "$wanted $it" }.first { it !in taken }
    }

    fun add(name: String, variables: List<KeyValue>) {
        model.add(Entry(EnvironmentInfo(name = name), variables))
        list.selectedIndex = model.size - 1
        nameField.requestFocusInWindow()
        nameField.selectAll()
    }

    fun duplicate() {
        keepEdits()
        val entry = list.selectedValue ?: return
        add(freeName("${entry.info?.name ?: GLOBALS} Copy"), entry.variables)
    }

    fun select(environment: EnvironmentInfo?) {
        list.selectedIndex = model.items.indexOfFirst { it.info?.id == environment?.id }
    }

    /** The variables of the selected environment. */
    var variables: List<KeyValue> by table::values

    val globals: List<KeyValue>
        get() {
            keepEdits()
            return model.items.first { it.info == null }.variables
        }

    val environments: Map<EnvironmentInfo, List<KeyValue>>
        get() {
            keepEdits()
            return model.items.mapNotNull { entry -> entry.info?.let { it to entry.variables } }.toMap()
        }

    fun problem(): String? {
        val names = model.items.mapNotNull { it.info?.name }
        val twice = names.groupingBy { it }.eachCount().entries.firstOrNull { it.value > 1 }?.key
        return when {
            names.any { it.isEmpty() } -> "Every environment needs a name"
            twice != null -> "There are two environments named \"$twice\""
            else -> null
        }
    }

    private companion object {
        const val GLOBALS = "Globals"
    }
}

class EnvironmentsDialog(
    project: Project,
    globals: List<KeyValue>,
    environments: Map<EnvironmentInfo, List<KeyValue>>,
    active: EnvironmentInfo?,
) : DialogWrapper(project) {
    val editor = EnvironmentsEditor(globals, environments, active)

    init {
        title = "MCP Environments"
        setOKButtonText("Save")
        init()
    }

    override fun createCenterPanel(): JComponent = editor.apply { preferredSize = JBUI.size(720, 400) }

    override fun doValidate(): ValidationInfo? = editor.problem()?.let { ValidationInfo(it) }
}
