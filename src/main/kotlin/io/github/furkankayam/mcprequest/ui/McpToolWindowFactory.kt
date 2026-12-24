package io.github.furkankayam.mcprequest.ui

import com.intellij.icons.AllIcons
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowFactory
import com.intellij.openapi.wm.ToolWindowManager
import com.intellij.ui.content.Content
import com.intellij.ui.content.ContentFactory
import com.intellij.util.concurrency.AppExecutorUtil
import io.github.furkankayam.mcprequest.store.RequestStore
import io.github.furkankayam.mcprequest.store.SavedRequest
import javax.swing.Icon

private const val REQUESTS = "MCP Request"
private const val SAVED = "MCP Saved Requests"

class McpToolWindowFactory : ToolWindowFactory, DumbAware {
    override fun createToolWindowContent(project: Project, toolWindow: ToolWindow) {
        val tabs = RequestTabs(project, toolWindow)
        toolWindow.setTitleActions(listOf(
            action("New MCP Request", AllIcons.General.Add) { tabs.open() },
            action("Save Request…", AllIcons.Actions.MenuSaveall) { tabs.save() },
            action("Saved Requests", AllIcons.Nodes.Folder) {
                ToolWindowManager.getInstance(project).getToolWindow(SAVED)?.activate(null)
            },
            action("Import JSON Configuration…", AllIcons.ToolbarDecorator.Import) { tabs.import() },
            action("Environments…", AllIcons.General.Settings) { editEnvironments(project) },
        ))
        tabs.open()
    }

    private fun action(text: String, icon: Icon, perform: (AnActionEvent) -> Unit) = object : DumbAwareAction(text, null, icon) {
        override fun getActionUpdateThread() = ActionUpdateThread.EDT
        override fun actionPerformed(e: AnActionEvent) = perform(e)
    }
}

/** The folder tree. Opens its requests in the other tool window. */
class SavedRequestsToolWindowFactory : ToolWindowFactory, DumbAware {
    override fun createToolWindowContent(project: Project, toolWindow: ToolWindow) {
        val panel = SavedRequestsPanel(project) { request ->
            val requests = ToolWindowManager.getInstance(project).getToolWindow(REQUESTS) ?: return@SavedRequestsPanel
            // Activating it for the first time also creates its content.
            requests.activate { RequestTabs(project, requests).openSaved(request) }
        }
        val content = ContentFactory.getInstance().createContent(panel, null, false)
        content.setDisposer(panel)
        toolWindow.contentManager.addContent(content)
        toolWindow.setTitleActions(panel.actions)
    }
}

/** The open requests, one tool window tab each. */
private class RequestTabs(private val project: Project, toolWindow: ToolWindow) {
    private val manager = toolWindow.contentManager
    private val current: RequestPanel? get() = manager.selectedContent?.component as? RequestPanel

    fun open(): RequestPanel {
        val panel = RequestPanel(project)
        val content: Content = ContentFactory.getInstance().createContent(panel, panel.requestName, false)
        content.isCloseable = true
        content.setDisposer(panel)
        panel.onRename = { content.displayName = it }
        manager.addContent(content)
        manager.setSelectedContent(content, true)
        return panel
    }

    private fun reuseOrOpen(): RequestPanel = current?.takeIf { it.isBlank } ?: open()

    fun save() {
        val panel = current ?: return
        val dialog = PlaceDialog(project, "Save MCP Request", panel.requestName, panel.folder, RequestStore.getInstance().folders())
        if (dialog.showAndGet()) panel.save(dialog.name, dialog.folder)
    }

    fun openSaved(request: SavedRequest) {
        manager.contents.firstOrNull { (it.component as? RequestPanel)?.savedId == request.id }?.let {
            manager.setSelectedContent(it, true)
            return
        }
        offEdt(project, { RequestStore.getInstance().secrets(request.id) }) { reuseOrOpen().load(request, it) }
    }

    fun import() {
        val dialog = ImportDialog(project)
        if (dialog.showAndGet()) dialog.servers.forEach { reuseOrOpen().load(it) }
    }
}

/** The password store may block, so it is never touched on the EDT. */
internal fun <T> offEdt(project: Project, work: () -> T, then: (T) -> Unit = {}) =
    AppExecutorUtil.getAppExecutorService().execute {
        val result = runCatching(work)
        ApplicationManager.getApplication().invokeLater({
            result.onSuccess(then).onFailure {
                logger<RequestStore>().warn(it)
                Messages.showErrorDialog(project, it.message ?: it.toString(), "MCP Request")
            }
        }, ModalityState.nonModal(), project.disposed)
    }
