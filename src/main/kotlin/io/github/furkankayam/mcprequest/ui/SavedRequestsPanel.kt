package io.github.furkankayam.mcprequest.ui

import com.intellij.icons.AllIcons
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonShortcuts
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.actionSystem.ShortcutSet
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.ui.ColoredTreeCellRenderer
import com.intellij.ui.DoubleClickListener
import com.intellij.ui.PopupHandler
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.TreeUIHelper
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.treeStructure.Tree
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.tree.TreeUtil
import io.github.furkankayam.mcprequest.core.TransportType
import io.github.furkankayam.mcprequest.store.Folders
import io.github.furkankayam.mcprequest.store.RequestStore
import io.github.furkankayam.mcprequest.store.SavedRequest
import io.github.furkankayam.mcprequest.store.StoreListener
import java.awt.BorderLayout
import java.awt.event.KeyEvent
import java.awt.event.MouseEvent
import javax.swing.Icon
import javax.swing.JPanel
import javax.swing.JTree
import javax.swing.KeyStroke
import javax.swing.tree.DefaultMutableTreeNode
import javax.swing.tree.DefaultTreeModel
import javax.swing.tree.TreePath
import javax.swing.tree.TreeSelectionModel

/** The saved requests in their folders. */
class SavedRequestsPanel(private val project: Project, private val open: (SavedRequest) -> Unit) :
    JPanel(BorderLayout()), Disposable {
    private data class Folder(val path: String)

    private val store = RequestStore.getInstance()
    private val root = DefaultMutableTreeNode()
    private val model = DefaultTreeModel(root)
    private val tree = Tree(model).apply {
        isRootVisible = false
        showsRootHandles = true
        selectionModel.selectionMode = TreeSelectionModel.SINGLE_TREE_SELECTION
        emptyText.text = "No saved requests yet"
        cellRenderer = object : ColoredTreeCellRenderer() {
            override fun customizeCellRenderer(
                tree: JTree, value: Any, selected: Boolean, expanded: Boolean, leaf: Boolean, row: Int, hasFocus: Boolean,
            ) {
                when (val item = (value as DefaultMutableTreeNode).userObject) {
                    is Folder -> {
                        icon = AllIcons.Nodes.Folder
                        append(Folders.name(item.path))
                    }
                    is SavedRequest -> {
                        icon = if (item.transport == TransportType.HTTP) AllIcons.General.Web else AllIcons.Debugger.Console
                        append(item.name)
                        val address = if (item.transport == TransportType.HTTP) item.url else item.command
                        append("  $address", SimpleTextAttributes.GRAYED_ATTRIBUTES)
                    }
                }
            }
        }
    }

    @Volatile
    private var disposed = false

    val actions: List<AnAction> = listOf(
        action("Open", AllIcons.Actions.MenuOpen, { selected is SavedRequest }) { openSelected() },
        action("New Folder…", AllIcons.Actions.NewFolder) { newFolder() },
        action("Rename or Move…", AllIcons.Actions.Edit, { selected != null }, CommonShortcuts.getRename()) { edit() },
        action("Delete…", AllIcons.General.Remove, { selected != null }, CommonShortcuts.getDelete()) { delete() },
    )

    init {
        add(JBScrollPane(tree).apply { border = JBUI.Borders.empty() }, BorderLayout.CENTER)
        object : DoubleClickListener() {
            override fun onDoubleClick(event: MouseEvent): Boolean {
                if (selected !is SavedRequest || tree.getPathForLocation(event.x, event.y) == null) return false
                openSelected()
                return true
            }
        }.installOn(tree)
        tree.registerKeyboardAction({ openSelected() }, KeyStroke.getKeyStroke(KeyEvent.VK_ENTER, 0), WHEN_FOCUSED)
        PopupHandler.installPopupMenu(tree, DefaultActionGroup(actions), "McpSavedRequests")
        TreeUIHelper.getInstance().installTreeSpeedSearch(tree)
        ApplicationManager.getApplication().messageBus.connect(this).subscribe(RequestStore.CHANGES, object : StoreListener {
            override fun requestsChanged() =
                ApplicationManager.getApplication().invokeLater({ if (!disposed) refresh() }, { disposed })
        })
        refresh()
    }

    private fun action(
        text: String, icon: Icon, enabled: () -> Boolean = { true }, shortcut: ShortcutSet? = null, perform: () -> Unit,
    ): AnAction = object : DumbAwareAction(text, null, icon) {
        override fun getActionUpdateThread() = ActionUpdateThread.EDT
        override fun update(e: AnActionEvent) {
            e.presentation.isEnabled = enabled()
        }
        override fun actionPerformed(e: AnActionEvent) = perform()
    }.also { if (shortcut != null) it.registerCustomShortcutSet(shortcut, tree) }

    /** A [Folder], a [SavedRequest] or null. */
    private val selected: Any? get() = (tree.selectionPath?.lastPathComponent as? DefaultMutableTreeNode)?.userObject

    private val selectedFolder: String
        get() = when (val item = selected) {
            is Folder -> item.path
            is SavedRequest -> item.folder
            else -> ""
        }

    /** Survives a refresh, unlike the nodes. */
    private fun identity(node: Any?): String? = when (val item = (node as? DefaultMutableTreeNode)?.userObject) {
        is Folder -> "folder ${item.path}"
        is SavedRequest -> "request ${item.id}"
        else -> null
    }

    private fun refresh() {
        val collapsed = nodes().filter { it.childCount > 0 && !tree.isExpanded(TreePath(it.path)) }.mapNotNull(::identity).toSet()
        val selection = identity(tree.selectionPath?.lastPathComponent)
        root.removeAllChildren()
        val folders = mutableMapOf("" to root)
        // Sorted by path, so a folder always comes after the one around it.
        for (path in store.folders()) {
            val node = DefaultMutableTreeNode(Folder(path))
            folders.getValue(Folders.parent(path)).add(node)
            folders[path] = node
        }
        store.requests().forEach { folders.getValue(it.folder).add(DefaultMutableTreeNode(it, false)) }
        model.reload()
        for (node in nodes()) {
            if (node.childCount > 0 && identity(node) !in collapsed) tree.expandPath(TreePath(node.path))
        }
        nodes().firstOrNull { selection != null && identity(it) == selection }?.let { tree.selectionPath = TreePath(it.path) }
    }

    private fun nodes(): List<DefaultMutableTreeNode> =
        root.preorderEnumeration().asSequence().filterIsInstance<DefaultMutableTreeNode>().filter { it !== root }.toList()

    private fun openSelected() {
        (selected as? SavedRequest)?.let(open)
    }

    private fun newFolder() {
        val dialog = PlaceDialog(project, "New Folder", "", selectedFolder, store.folders())
        if (dialog.showAndGet()) store.addFolder(dialog.path)
    }

    private fun edit() {
        when (val item = selected) {
            is SavedRequest -> {
                val dialog = PlaceDialog(project, "Rename or Move Request", item.name, item.folder, store.folders())
                if (dialog.showAndGet()) store.relocate(item.id, dialog.name, dialog.folder)
            }
            is Folder -> {
                val others = store.folders().filterNot { Folders.contains(item.path, it) }
                val dialog = PlaceDialog(project, "Rename or Move Folder", Folders.name(item.path), Folders.parent(item.path), others, item.path)
                if (dialog.showAndGet()) store.moveFolder(item.path, dialog.path)
            }
        }
    }

    private fun delete() {
        val item = selected ?: return
        val (question, work) = when (item) {
            is Folder -> {
                val count = store.requests().count { Folders.contains(item.path, it.folder) }
                val content = when (count) {
                    0 -> "It contains no requests."
                    1 -> "The request inside is deleted too."
                    else -> "The $count requests inside are deleted too."
                }
                "Delete the folder \"${item.path}\"? $content This cannot be undone." to { store.deleteFolder(item.path) }
            }
            is SavedRequest -> "Delete \"${item.name}\"? This cannot be undone." to { store.delete(item.id) }
            else -> return
        }
        val answer = Messages.showOkCancelDialog(project, question, "Delete", "Delete", "Cancel", Messages.getWarningIcon())
        if (answer == Messages.OK) offEdt(project, work)
    }

    /** What the tree shows, one indented line per row. */
    val rows: List<String>
        get() = nodes().map { node ->
            val text = when (val item = node.userObject) {
                is Folder -> Folders.name(item.path) + "/"
                is SavedRequest -> item.name
                else -> ""
            }
            "  ".repeat(node.level - 1) + text
        }

    fun select(requestName: String) {
        val node = nodes().first { (it.userObject as? SavedRequest)?.name == requestName }
        TreeUtil.selectNode(tree, node)
    }

    override fun dispose() {
        disposed = true
    }
}
