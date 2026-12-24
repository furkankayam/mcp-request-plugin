package io.github.furkankayam.mcprequest.ui

import com.google.gson.JsonObject
import com.intellij.ui.CollectionListModel
import com.intellij.ui.ColoredListCellRenderer
import com.intellij.ui.DocumentAdapter
import com.intellij.ui.SearchTextField
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.components.JBList
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTabbedPane
import com.intellij.util.ui.JBUI
import io.github.furkankayam.mcprequest.core.Json
import io.github.furkankayam.mcprequest.core.SchemaField
import io.github.furkankayam.mcprequest.core.SchemaFields
import io.github.furkankayam.mcprequest.core.UriTemplate
import io.github.furkankayam.mcprequest.core.obj
import io.github.furkankayam.mcprequest.core.str
import java.awt.BorderLayout
import javax.swing.JList
import javax.swing.JPanel
import javax.swing.ListSelectionModel
import javax.swing.event.DocumentEvent

enum class CapabilityKind(val tab: Int) { TOOL(0), RESOURCE(1), TEMPLATE(1), PROMPT(2) }

/** A tool, resource, resource template or prompt offered by the server. */
data class Capability(val kind: CapabilityKind, val definition: JsonObject) {
    val name: String get() = definition.str("name").orEmpty()
    val title: String get() = definition.str("title") ?: definition.obj("annotations")?.str("title") ?: name
    val description: String get() = definition.str("description").orEmpty()
    val uri: String? get() = definition.str("uri")
    val template: String get() = definition.str("uriTemplate").orEmpty()

    val fields: List<SchemaField> by lazy {
        when (kind) {
            CapabilityKind.TOOL -> SchemaFields.fromSchema(definition.obj("inputSchema"))
            CapabilityKind.PROMPT -> SchemaFields.fromPrompt(definition)
            CapabilityKind.TEMPLATE -> SchemaFields.fromTemplate(template)
            CapabilityKind.RESOURCE -> emptyList()
        }.map { it.copy(acceptsVariables = true) }
    }

    /** The JSON-RPC message that uses this capability with the given form values. */
    fun message(values: JsonObject): JsonObject = when (kind) {
        CapabilityKind.TOOL ->
            Json.obj("method" to "tools/call", "params" to Json.obj("name" to name, "arguments" to values))
        CapabilityKind.PROMPT ->
            Json.obj("method" to "prompts/get", "params" to Json.obj("name" to name, "arguments" to values))
        CapabilityKind.RESOURCE ->
            Json.obj("method" to "resources/read", "params" to Json.obj("uri" to uri))
        CapabilityKind.TEMPLATE -> {
            val texts = values.entrySet().associate { it.key to it.value.asString }
            Json.obj("method" to "resources/read", "params" to Json.obj("uri" to UriTemplate.expand(template, texts)))
        }
    }

    fun matches(query: String) = listOfNotNull(name, title, description, uri, template).any { it.contains(query, ignoreCase = true) }
}

/** Searchable Tools / Resources / Prompts tabs. */
class CapabilityPanel(private val onSelect: (Capability) -> Unit) : JPanel(BorderLayout()) {
    private val search = SearchTextField(false).apply { textEditor.emptyText.text = "Search tools, prompts, and resources" }
    private val tabs = JBTabbedPane()
    private val names = listOf("Tools", "Resources", "Prompts")
    private val models = names.map { CollectionListModel<Capability>() }
    private val lists = models.map { JBList(it) }
    private var all: List<Capability> = emptyList()
    private var updating = false

    init {
        names.forEachIndexed { index, name ->
            val list = lists[index]
            list.selectionMode = ListSelectionModel.SINGLE_SELECTION
            list.emptyText.text = "No ${name.lowercase()}"
            list.cellRenderer = Renderer()
            list.addListSelectionListener { event ->
                val value = list.selectedValue
                if (!event.valueIsAdjusting && !updating && value != null) {
                    lists.forEach { if (it !== list) it.clearSelection() }
                    onSelect(value)
                }
            }
            tabs.addTab(name, JBScrollPane(list))
        }
        search.addDocumentListener(object : DocumentAdapter() {
            override fun textChanged(e: DocumentEvent) = refresh()
        })
        add(JPanel(BorderLayout()).apply {
            border = JBUI.Borders.empty(4)
            add(search, BorderLayout.CENTER)
        }, BorderLayout.NORTH)
        add(tabs, BorderLayout.CENTER)
    }

    val capabilities: List<Capability> get() = all

    fun show(capabilities: List<Capability>) {
        all = capabilities
        refresh()
    }

    fun select(capability: Capability) {
        tabs.selectedIndex = capability.kind.tab
        lists[capability.kind.tab].setSelectedValue(capability, true)
    }

    private fun refresh() {
        updating = true
        try {
            names.forEachIndexed { index, name ->
                val ofTab = all.filter { it.kind.tab == index }
                val shown = ofTab.filter { it.matches(search.text.trim()) }
                val selected = lists[index].selectedValue
                models[index].replaceAll(shown)
                if (selected in shown) lists[index].setSelectedValue(selected, false)
                tabs.setTitleAt(index, if (all.isEmpty()) name else "$name (${shown.size})")
            }
        } finally {
            updating = false
        }
    }

    private class Renderer : ColoredListCellRenderer<Capability>() {
        override fun customizeCellRenderer(
            list: JList<out Capability>, value: Capability, index: Int, selected: Boolean, hasFocus: Boolean,
        ) {
            append(value.title, SimpleTextAttributes.REGULAR_BOLD_ATTRIBUTES)
            val detail = value.uri ?: value.template.ifEmpty { value.description.lineSequence().firstOrNull().orEmpty() }
            if (detail.isNotEmpty()) append("  " + detail.take(200), SimpleTextAttributes.GRAYED_ATTRIBUTES)
        }
    }
}
