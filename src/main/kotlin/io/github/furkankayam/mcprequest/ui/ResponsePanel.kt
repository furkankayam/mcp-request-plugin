package io.github.furkankayam.mcprequest.ui

import com.google.gson.JsonObject
import com.intellij.icons.AllIcons
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.util.text.StringUtil
import com.intellij.ui.CollectionListModel
import com.intellij.ui.ColoredListCellRenderer
import com.intellij.ui.DocumentAdapter
import com.intellij.ui.JBColor
import com.intellij.ui.JBSplitter
import com.intellij.ui.SearchTextField
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBList
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTabbedPane
import com.intellij.util.ui.JBUI
import io.github.furkankayam.mcprequest.core.Json
import io.github.furkankayam.mcprequest.core.arr
import io.github.furkankayam.mcprequest.core.bool
import io.github.furkankayam.mcprequest.core.obj
import io.github.furkankayam.mcprequest.core.objects
import io.github.furkankayam.mcprequest.core.str
import java.awt.BorderLayout
import java.awt.FlowLayout
import java.io.ByteArrayInputStream
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.util.Base64
import javax.imageio.ImageIO
import javax.swing.BoxLayout
import javax.swing.Icon
import javax.swing.ImageIcon
import javax.swing.JButton
import javax.swing.JLabel
import javax.swing.JList
import javax.swing.JPanel
import javax.swing.ListSelectionModel
import javax.swing.event.DocumentEvent

/** The lower half of a request: response, notifications and console. */
class ResponsePanel(project: Project) : JPanel(BorderLayout()) {
    private val status = JBLabel("Load capabilities, pick a tool, resource or prompt, and click Run")
    private val view = ComboBox(arrayOf("Content", "JSON"))
    private val body = JsonEditor(project, viewer = true)
    private val images = JPanel(FlowLayout(FlowLayout.LEFT))
    private val imageScroll = JBScrollPane(images).apply { isVisible = false }
    private val tabs = JBTabbedPane()
    private var response: JsonObject? = null
    val notifications = EventLogPanel(project, "No notifications yet")
    val console = EventLogPanel(project, "Nothing sent yet")

    init {
        val header = JPanel(BorderLayout()).apply {
            border = JBUI.Borders.empty(4, 8)
            add(status, BorderLayout.CENTER)
            add(view, BorderLayout.EAST)
        }
        val responseTab = JPanel(BorderLayout()).apply {
            add(header, BorderLayout.NORTH)
            add(body, BorderLayout.CENTER)
            add(imageScroll, BorderLayout.SOUTH)
        }
        view.addActionListener { render() }
        tabs.addTab("Response", responseTab)
        tabs.addTab("Notifications", notifications)
        tabs.addTab("Console", console)
        notifications.onCountChange = { tabs.setTitleAt(1, if (it == 0) "Notifications" else "Notifications ($it)") }
        add(tabs, BorderLayout.CENTER)
    }

    val shownText: String get() = body.text
    val shownStatus: String get() = status.text

    fun showRunning(method: String) {
        setStatus(AllIcons.Actions.Refresh, "Running $method…", null)
    }

    fun showResponse(message: JsonObject, millis: Long) {
        response = message
        val size = StringUtil.formatFileSize(Json.compact.toJson(message).toByteArray().size.toLong())
        val failed = message.has("error")
        val toolError = message.obj("result")?.bool("isError") == true
        val label = if (failed) "Error ${message.obj("error")?.str("code").orEmpty()}" else if (toolError) "Tool error" else "Success"
        val good = !failed && !toolError
        setStatus(if (good) AllIcons.General.InspectionsOK else AllIcons.General.Error, "$label   $millis ms   $size", good)
        render()
        tabs.selectedIndex = 0
    }

    fun showFailure(text: String) {
        response = null
        setStatus(AllIcons.General.Error, "Failed", false)
        showImages(emptyList())
        body.show(text)
        tabs.selectedIndex = 0
    }

    private fun setStatus(icon: Icon, text: String, good: Boolean?) {
        status.icon = icon
        status.text = text
        status.foreground = when (good) {
            true -> JBColor(0x2E7D32, 0x6AAB73)
            false -> JBColor.RED
            null -> null
        }
    }

    private fun render() {
        val message = response ?: return
        val content = if (view.selectedIndex == 0) contentOf(message) else null
        showImages(content?.images.orEmpty())
        body.show(content?.text ?: Json.pretty(message))
    }

    private fun showImages(found: List<ImageIcon>) {
        images.removeAll()
        found.forEach { images.add(JLabel(it)) }
        imageScroll.isVisible = found.isNotEmpty()
        imageScroll.preferredSize = JBUI.size(200, 180)
        revalidate()
        repaint()
    }

    private class Content(val text: String, val images: List<ImageIcon>)

    /** The human-readable part of the well-known results, or null to fall back to the raw JSON. */
    private fun contentOf(message: JsonObject): Content? {
        val result = message.obj("result") ?: return null
        val images = mutableListOf<ImageIcon>()
        val blocks = result.arr("content")?.objects()?.map { describe(it, images) }
            ?: result.arr("contents")?.objects()?.map { describeResource(it, images) }
            ?: result.arr("messages")?.objects()?.map { entry ->
                "[${entry.str("role")}]\n" + entry.obj("content")?.let { describe(it, images) }.orEmpty()
            }
            ?: return null
        val parts = blocks.toMutableList()
        result.get("structuredContent")?.takeIf { blocks.isEmpty() }?.let { parts += Json.pretty(it) }
        return Content(parts.joinToString("\n\n"), images)
    }

    private fun describe(block: JsonObject, images: MutableList<ImageIcon>): String = when (block.str("type")) {
        "text" -> prettyIfJson(block.str("text").orEmpty())
        "image" -> binary(block.str("data"), block.str("mimeType"), images)
        "audio" -> binary(block.str("data"), block.str("mimeType"), null)
        "resource" -> block.obj("resource")?.let { describeResource(it, images) }.orEmpty()
        else -> Json.pretty(block)
    }

    private fun describeResource(resource: JsonObject, images: MutableList<ImageIcon>): String =
        resource.str("text")?.let(::prettyIfJson) ?: binary(resource.str("blob"), resource.str("mimeType"), images)

    private fun binary(data: String?, mimeType: String?, images: MutableList<ImageIcon>?): String {
        val bytes = runCatching { Base64.getMimeDecoder().decode(data.orEmpty()) }.getOrNull()
            ?: return "[invalid base64 data, $mimeType]"
        if (images != null) {
            runCatching { ImageIO.read(ByteArrayInputStream(bytes)) }.getOrNull()?.let { images += ImageIcon(it) }
        }
        return "[${mimeType ?: "binary"}, ${StringUtil.formatFileSize(bytes.size.toLong())}]"
    }

    private fun prettyIfJson(text: String): String {
        val start = text.trimStart().firstOrNull()
        if (start != '{' && start != '[') return text
        return runCatching { Json.pretty(Json.parse(text)) }.getOrDefault(text)
    }
}

/** A searchable list of messages with a detail view. */
class EventLogPanel(project: Project, emptyText: String) : JPanel(BorderLayout()) {
    class Entry(val icon: Icon, val title: String, val body: String) {
        val time: String = LocalTime.now().format(TIME)
        fun matches(query: String) = title.contains(query, ignoreCase = true) || body.contains(query, ignoreCase = true)
    }

    private val entries = ArrayDeque<Entry>()
    private val model = CollectionListModel<Entry>()
    private val list = JBList(model)
    private val search = SearchTextField(false)
    private val detail = JsonEditor(project, viewer = true)
    private val splitter = JBSplitter(false, 0.45f)
    var onCountChange: (Int) -> Unit = {}

    override fun doLayout() {
        splitter.setOrientationIfChanged(vertical = width < JBUI.scale(480) && height > JBUI.scale(200))
        super.doLayout()
    }

    init {
        list.selectionMode = ListSelectionModel.SINGLE_SELECTION
        list.emptyText.text = emptyText
        list.cellRenderer = object : ColoredListCellRenderer<Entry>() {
            override fun customizeCellRenderer(
                list: JList<out Entry>, value: Entry, index: Int, selected: Boolean, hasFocus: Boolean,
            ) {
                icon = value.icon
                append(value.time, SimpleTextAttributes.GRAYED_ATTRIBUTES)
                append("  " + StringUtil.shortenTextWithEllipsis(value.title.replace('\n', ' '), 200, 0))
            }
        }
        list.addListSelectionListener { if (!it.valueIsAdjusting) detail.show(list.selectedValue?.body.orEmpty()) }
        search.addDocumentListener(object : DocumentAdapter() {
            override fun textChanged(e: DocumentEvent) = refilter()
        })
        val header = JPanel(BorderLayout(JBUI.scale(8), 0)).apply {
            border = JBUI.Borders.empty(4, 8)
            add(search, BorderLayout.CENTER)
            add(JButton("Clear").apply { addActionListener { clear() } }, BorderLayout.EAST)
        }
        splitter.apply {
            setHonorComponentsMinimumSize(false)
            firstComponent = JBScrollPane(list)
            secondComponent = detail
        }
        add(header, BorderLayout.NORTH)
        add(splitter, BorderLayout.CENTER)
    }

    val titles: List<String> get() = entries.map { it.title }

    fun add(icon: Icon, title: String, body: String) {
        val entry = Entry(icon, title, body)
        val follow = list.isSelectionEmpty || list.selectedIndex == model.size - 1
        entries += entry
        if (entries.size > MAX_ENTRIES) model.remove(entries.removeFirst())
        if (entry.matches(search.text)) {
            model.add(entry)
            if (follow) list.ensureIndexIsVisible(model.size - 1)
        }
        onCountChange(entries.size)
    }

    fun clear() {
        entries.clear()
        model.removeAll()
        onCountChange(0)
    }

    private fun refilter() {
        val selected = list.selectedValue
        model.replaceAll(entries.filter { it.matches(search.text) })
        if (selected != null) list.setSelectedValue(selected, true)
    }

    private companion object {
        const val MAX_ENTRIES = 2000
        val TIME: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm:ss.SSS")
    }
}
