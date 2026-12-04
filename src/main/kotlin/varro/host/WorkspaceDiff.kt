package varro.host

import com.intellij.openapi.project.Project
import com.intellij.openapi.vcs.changes.ChangeListManager
import com.intellij.openapi.vcs.changes.actions.diff.ShowDiffAction
import com.intellij.vcsUtil.VcsUtil
import java.nio.file.Path

/** VCS is part of the platform before 263 and an optional dependency thereafter. */
internal object WorkspaceDiff {
    fun open(project: Project, path: Path): Boolean {
        val change = ChangeListManager.getInstance(project).getChange(VcsUtil.getFilePath(path.toFile(), false)) ?: return false
        ShowDiffAction.showDiffForChange(project, listOf(change))
        return true
    }
}
