package io.github.furkankayam.mcprequest.ui

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonPrimitive
import com.intellij.openapi.ui.ComboBox
import com.intellij.ui.DocumentAdapter
import com.intellij.ui.SimpleListCellRenderer
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.components.JBTextField
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import io.github.furkankayam.mcprequest.core.FieldKind
import io.github.furkankayam.mcprequest.core.FieldOption
import io.github.furkankayam.mcprequest.core.SchemaField
import java.awt.GridBagConstraints
import java.awt.GridBagLayout
import javax.swing.BoxLayout
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.event.DocumentEvent
import javax.swing.text.JTextComponent

/** Inputs generated from a JSON schema. */
class SchemaForm(private val fields: List<SchemaField>, private val onChange: () -> Unit = {}) : WidthTrackingPanel(GridBagLayout()) {
    private class Input(
        val field: SchemaField,
        val component: JComponent,
        val read: () -> JsonElement?,
        val write: (JsonElement?) -> Unit,
    )

    private var updating = false
    private val inputs = fields.map(::createInput)

    init {
        border = JBUI.Borders.empty(8)
        val at = GridBagConstraints().apply {
            gridx = 0
            weightx = 1.0
            fill = GridBagConstraints.HORIZONTAL
            anchor = GridBagConstraints.NORTHWEST
        }
        for (input in inputs) {
            val name = input.field.title + if (input.field.required) " *" else ""
            at.insets = JBUI.insetsTop(6)
            add(JBLabel().apply {
                putClientProperty("html.disable", true)
                text = name
                font = JBFont.label().asBold()
                labelFor = input.component
            }, at)
            if (input.field.description.isNotBlank()) {
                at.insets = JBUI.insetsTop(2)
                add(plainText(input.field.description, muted = true), at)
            }
            at.insets = JBUI.insetsTop(3)
            add(input.component, at)
        }
        at.weighty = 1.0
        add(JPanel().apply { isOpaque = false }, at)
    }

    /** The filled in values. Fields that cannot be parsed are left out; see [errors]. */
    fun values(): JsonObject = JsonObject().apply {
        inputs.forEach { input -> runCatching(input.read).getOrNull()?.let { add(input.field.name, it) } }
    }

    fun errors(includeMissing: Boolean = false): List<String> = inputs.mapNotNull { input ->
        val result = runCatching(input.read)
        result.exceptionOrNull()?.message
            ?: if (includeMissing && input.field.required && result.getOrNull() == null) "${input.field.title} is required" else null
    }

    /** Fills the form without reporting a change. Inputs that already hold the value keep their text and caret. */
    fun setValues(values: JsonObject) {
        updating = true
        try {
            inputs.forEach { input ->
                val value = values.get(input.field.name)
                if (runCatching(input.read).getOrNull() != value) input.write(value)
            }
        } finally {
            updating = false
        }
    }

    private fun changed() {
        if (!updating) onChange()
    }

    private fun createInput(field: SchemaField): Input = when (field.kind) {
        FieldKind.BOOLEAN -> choice(field, listOf(true, false).map { FieldOption(it.toString(), JsonPrimitive(it)) })
        FieldKind.ENUM -> choice(field, field.options)
        FieldKind.MULTI_ENUM -> multiChoice(field)
        FieldKind.JSON -> {
            val area = JBTextArea(4, 20).apply {
                font = JBUI.Fonts.create("Monospaced", UIUtil.getLabelFont().size)
                emptyText.text = "JSON"
            }
            text(field, area, JBScrollPane(area))
        }
        else -> JBTextField().let { text(field, it, it) }
    }

    private fun text(field: SchemaField, input: JTextComponent, component: JComponent): Input {
        input.document.addDocumentListener(object : DocumentAdapter() {
            override fun textChanged(e: DocumentEvent) {
                val error = runCatching { field.parse(input.text) }.exceptionOrNull()
                input.putClientProperty("JComponent.outline", if (error == null) null else "error")
                input.toolTipText = error?.message
                input.repaint()
                changed()
            }
        })
        return Input(field, component, { field.parse(input.text) }, { input.text = field.format(it) })
    }

    private fun choice(field: SchemaField, options: List<FieldOption>): Input {
        val combo = ComboBox((listOf<FieldOption?>(null) + options).toTypedArray())
        combo.renderer = SimpleListCellRenderer.create("(not set)") { it?.label }
        combo.addActionListener { changed() }
        return Input(field, combo, { (combo.selectedItem as? FieldOption)?.value }, { value ->
            combo.selectedItem = options.firstOrNull { it.value == value }
        })
    }

    private fun multiChoice(field: SchemaField): Input {
        val boxes = field.options.associateWith { option ->
            JBCheckBox().apply {
                putClientProperty("html.disable", true)
                text = option.label
                addActionListener { changed() }
            }
        }
        val panel = JPanel().apply { layout = BoxLayout(this, BoxLayout.Y_AXIS) }
        boxes.values.forEach(panel::add)
        val read = {
            val chosen = JsonArray()
            boxes.forEach { (option, box) -> if (box.isSelected) chosen.add(option.value) }
            chosen.takeUnless { it.isEmpty }
        }
        return Input(field, panel, read) { value ->
            val chosen = (value as? JsonArray)?.toSet().orEmpty()
            boxes.forEach { (option, box) -> box.isSelected = option.value in chosen }
        }
    }
}
