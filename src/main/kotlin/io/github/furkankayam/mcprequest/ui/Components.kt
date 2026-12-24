package io.github.furkankayam.mcprequest.ui

import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.editor.ex.EditorEx
import com.intellij.openapi.fileTypes.FileTypeManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Splitter
import com.intellij.openapi.util.text.StringUtil
import com.intellij.ui.EditorTextField
import com.intellij.ui.ToolbarDecorator
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.table.JBTable
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import io.github.furkankayam.mcprequest.store.KeyValue
import java.awt.BorderLayout
import java.awt.Dimension
import java.awt.LayoutManager
import java.awt.Rectangle
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.Scrollable
import javax.swing.table.AbstractTableModel

/** A multi-line JSON editor or viewer with highlighting when the JSON plugin is around. */
class JsonEditor(project: Project, private val viewer: Boolean) : EditorTextField(
    EditorFactory.getInstance().createDocument(""),
    project,
    FileTypeManager.getInstance().getFileTypeByExtension("json"),
    viewer,
    false,
) {
    override fun createEditor(): EditorEx = super.createEditor().apply {
        setVerticalScrollbarVisible(true)
        setHorizontalScrollbarVisible(true)
        settings.isUseSoftWraps = viewer
        settings.isLineNumbersShown = true
        settings.isFoldingOutlineShown = true
        setBorder(JBUI.Borders.empty())
    }

    /** Never larger than what the surrounding layout offers, no matter how long the text is. */
    override fun getPreferredSize(): Dimension = JBUI.size(200, 120)
    override fun getMinimumSize(): Dimension = JBUI.size(80, 60)

    fun show(content: String) {
        val limited = if (content.length <= MAX_SHOWN) content
        else content.take(MAX_SHOWN) + "\n… (${content.length - MAX_SHOWN} more characters not shown)"
        text = StringUtil.convertLineSeparators(limited)
        setCaretPosition(0)
    }

    private companion object {
        const val MAX_SHOWN = 2_000_000
    }
}

/** Turns only when needed, because every turn starts another layout pass. */
fun Splitter.setOrientationIfChanged(vertical: Boolean) {
    if (orientation != vertical) orientation = vertical
}

/** As wide as the visible area, so content reflows to the available width and only ever scrolls vertically. */
open class WidthTrackingPanel(layout: LayoutManager) : JPanel(layout), Scrollable {
    override fun getPreferredScrollableViewportSize(): Dimension = preferredSize
    override fun getScrollableUnitIncrement(visible: Rectangle, orientation: Int, direction: Int) = JBUI.scale(16)
    override fun getScrollableBlockIncrement(visible: Rectangle, orientation: Int, direction: Int) = visible.height
    override fun getScrollableTracksViewportWidth() = true
    override fun getScrollableTracksViewportHeight() = (parent?.height ?: 0) > preferredSize.height
}

fun scrollable(content: JComponent): JComponent =
    JBScrollPane(WidthTrackingPanel(BorderLayout()).apply { add(content, BorderLayout.CENTER) })
        .apply { border = JBUI.Borders.empty() }

/** Read-only text that wraps. A text area, so markup coming from a server is never interpreted. */
fun plainText(content: String = "", muted: Boolean = false): JBTextArea = object : JBTextArea(content) {
    /** Also runs when the theme changes, which would otherwise bring back the monospaced font of text areas. */
    override fun updateUI() {
        super.updateUI()
        font = UIUtil.getLabelFont()
    }
}.apply {
    isEditable = false
    isOpaque = false
    lineWrap = true
    wrapStyleWord = true
    border = JBUI.Borders.empty()
    if (muted) foreground = UIUtil.getContextHelpForeground()
}

/** The enabled/key/value table used for headers, environment and variables. */
class KeyValuePanel : JPanel(BorderLayout()) {
    private val rows = mutableListOf<KeyValue>()
    private val model = object : AbstractTableModel() {
        override fun getRowCount() = rows.size
        override fun getColumnCount() = 3
        override fun getColumnName(column: Int) = listOf("", "Key", "Value")[column]
        override fun getColumnClass(column: Int): Class<*> =
            if (column == 0) java.lang.Boolean::class.java else String::class.java
        override fun isCellEditable(row: Int, column: Int) = true
        override fun getValueAt(row: Int, column: Int): Any = rows[row].let { listOf(it.enabled, it.key, it.value)[column] }
        override fun setValueAt(value: Any?, row: Int, column: Int) {
            // The row may be gone when editing stops because of its removal.
            val current = rows.getOrNull(row) ?: return
            rows[row] = when (column) {
                0 -> current.copy(enabled = value as Boolean)
                1 -> current.copy(key = value.toString().trim())
                else -> current.copy(value = value.toString())
            }
            fireTableRowsUpdated(row, row)
        }
    }
    private val table = JBTable(model).apply {
        putClientProperty("terminateEditOnFocusLost", true)
        columnModel.getColumn(0).maxWidth = JBUI.scale(32)
        columnModel.getColumn(1).preferredWidth = JBUI.scale(160)
        columnModel.getColumn(2).preferredWidth = JBUI.scale(360)
        emptyText.text = "No entries"
    }

    init {
        val decorated = ToolbarDecorator.createDecorator(table)
            .setAddAction {
                table.cellEditor?.stopCellEditing()
                rows += KeyValue()
                model.fireTableRowsInserted(rows.lastIndex, rows.lastIndex)
                table.changeSelection(rows.lastIndex, 1, false, false)
                table.editCellAt(rows.lastIndex, 1)
                table.editorComponent?.requestFocusInWindow()
            }
            .setRemoveAction {
                table.cellEditor?.cancelCellEditing()
                table.selectedRows.sortedDescending().forEach(rows::removeAt)
                model.fireTableDataChanged()
            }
            .disableUpDownActions()
            .createPanel()
        add(decorated, BorderLayout.CENTER)
    }

    var values: List<KeyValue>
        get() {
            table.cellEditor?.stopCellEditing()
            return rows.filter { it.key.isNotEmpty() || it.value.isNotEmpty() }
        }
        set(value) {
            table.cellEditor?.cancelCellEditing()
            rows.clear()
            rows += value
            model.fireTableDataChanged()
        }

    val component: JComponent get() = this
}
