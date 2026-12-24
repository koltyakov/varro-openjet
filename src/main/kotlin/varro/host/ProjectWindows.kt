package varro.host

import com.intellij.ide.impl.OpenProjectTask
import com.intellij.ide.impl.ProjectUtil
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.ProjectManager
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.platform.PlatformProjectOpenProcessor
import com.intellij.projectImport.ProjectOpenProcessor
import varro.server.WorkspacePaths
import java.nio.file.Files
import java.nio.file.Path

/** Opens folders without replacing the project that asked for them. */
internal object ProjectWindows {
    /** Shows a folder's own window, opening it if needed. Call on the EDT. */
    fun open(folder: Path): Project? {
        // The option that forces a new window also skips the IDE's search for an open one.
        ProjectManager.getInstance().openProjects.firstOrNull { WorkspacePaths.isSame(it.basePath, folder.toString()) }?.let {
            ProjectUtil.focusProjectWindow(it, true)
            return it
        }
        var options = OpenProjectTask.build()
        // For a folder with no project files, the IDE drops that option and asks where to open it,
        // which can close this project. It keeps the option once `.idea` exists, and creates it anyway.
        val file = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(folder)
        if (file != null && ProjectOpenProcessor.getImportProvider(file) is PlatformProjectOpenProcessor) {
            val settings = folder.resolve(Project.DIRECTORY_STORE_FOLDER)
            if (!Files.exists(settings) && runCatching { Files.createDirectory(settings) }.isSuccess) options = options.asNewProject()
        }
        return ProjectUtil.openOrImport(folder, options.withForceOpenInNewFrame(true))
    }
}
