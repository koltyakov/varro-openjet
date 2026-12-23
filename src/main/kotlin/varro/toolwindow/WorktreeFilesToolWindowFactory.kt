package varro.toolwindow

import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowFactory

/** Hidden until a chat opens a worktree. [varro.host.WorktreeFilesView] supplies the content. */
class WorktreeFilesToolWindowFactory : ToolWindowFactory, DumbAware {
    override fun shouldBeAvailable(project: Project): Boolean = false
    override fun createToolWindowContent(project: Project, toolWindow: ToolWindow) = Unit
}
