package varro.host

import com.intellij.diff.DiffContentFactory
import com.intellij.diff.DiffDialogHints
import com.intellij.diff.DiffManager
import com.intellij.diff.chains.DiffRequestProducer
import com.intellij.diff.chains.SimpleDiffRequestChain
import com.intellij.diff.contents.DiffContent
import com.intellij.diff.requests.DiffRequest
import com.intellij.diff.requests.SimpleDiffRequest
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.fileTypes.FileTypeManager
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.UserDataHolder
import com.intellij.openapi.vfs.LocalFileSystem
import java.nio.file.Files
import java.nio.file.Path

/**
 * Shows a worktree's uncommitted changes, the counterpart of upstream's Source Control view.
 *
 * The Commit tool window covers only folders in the project's saved VCS mappings, and adding one
 * for a temporary worktree would edit a shared project file. The diff viewer needs no mapping.
 */
internal object WorktreeChanges {
    /** Failures reach the chat that asked for it. */
    fun show(project: Project, directory: String) {
        val root = Path.of(directory)
        check(Files.isDirectory(root)) { "The worktree folder no longer exists" }
        val changes = try { WorktreeGit.changes(root) } catch (failure: Exception) {
            throw IllegalStateException("Could not read this worktree's Git changes: ${failure.message}", failure)
        }
        ApplicationManager.getApplication().invokeLater({
            if (changes.isEmpty()) NotificationGroupManager.getInstance().getNotificationGroup("Varro Notifications")
                .createNotification("No uncommitted changes in ${root.fileName ?: root}.", NotificationType.INFORMATION).notify(project)
            else DiffManager.getInstance().showDiff(project,
                SimpleDiffRequestChain.fromProducers(changes.map { Producer(project, root, it) }, 0), DiffDialogHints.DEFAULT)
        }, project.disposed)
    }

    private class Producer(private val project: Project, private val root: Path, private val change: WorktreeChange) : DiffRequestProducer {
        override fun getName(): String = change.path

        override fun process(context: UserDataHolder, indicator: ProgressIndicator): DiffRequest {
            val before = if (change.code == "??") null else WorktreeGit.committed(root, change.previous ?: change.path, indicator::checkCanceled)
            val file = root.resolve(change.path)
            return SimpleDiffRequest(change.path, committed(before), current(file), "HEAD", if (Files.exists(file)) "Working tree" else "Deleted")
        }

        private fun committed(bytes: ByteArray?): DiffContent {
            val factory = DiffContentFactory.getInstance()
            if (bytes == null) return factory.createEmpty()
            val name = change.path.substringAfterLast('/')
            return factory.createFromBytes(project, bytes, FileTypeManager.getInstance().getFileTypeByFileName(name), name)
        }

        private fun current(file: Path): DiffContent {
            val target = if (Files.isRegularFile(file)) LocalFileSystem.getInstance().refreshAndFindFileByNioFile(file) else null
            return if (target == null) DiffContentFactory.getInstance().createEmpty() else DiffContentFactory.getInstance().create(project, target)
        }
    }
}
