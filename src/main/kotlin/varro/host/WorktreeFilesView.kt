package varro.host

import com.intellij.icons.AllIcons
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ModuleRootEvent
import com.intellij.openapi.roots.ModuleRootListener
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowManager
import com.intellij.ui.ColoredTreeCellRenderer
import com.intellij.ui.DoubleClickListener
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.content.ContentFactory
import com.intellij.ui.treeStructure.Tree
import com.intellij.util.concurrency.AppExecutorUtil
import varro.server.WorkspacePaths
import java.awt.event.KeyEvent
import java.awt.event.MouseEvent
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import javax.swing.JTree
import javax.swing.KeyStroke
import javax.swing.event.TreeExpansionEvent
import javax.swing.event.TreeExpansionListener
import javax.swing.tree.DefaultMutableTreeNode
import javax.swing.tree.DefaultTreeModel

internal data class WorktreeFile(val path: Path, val directory: Boolean) {
    /** Also the text that speed search matches. */
    override fun toString(): String = path.fileName?.toString() ?: path.toString()
}

/**
 * Finds added and removed entries by the modification time of the folders that were listed. The IDE
 * can report changes outside the project only after its next sync, and native watches could block a
 * worktree's removal on Windows.
 */
internal class ListedFolders {
    private val times = ConcurrentHashMap<Path, FileTime>()

    /** Records the time before reading, so a change during the read is found by the next check. */
    fun read(folder: Path): List<WorktreeFile> = try {
        val time = Files.getLastModifiedTime(folder)
        WorktreeTree.read(folder).also { times[folder] = time }
    } catch (failure: Exception) {
        forget(folder)
        throw failure
    }

    fun changed(): Boolean = times.any { (folder, time) -> runCatching { Files.getLastModifiedTime(folder) }.getOrNull() != time }
    fun forget(folder: Path) { times.keys.removeIf { it.startsWith(folder) } }
}

/** The tree without its Swing component or file access. Unlisted folders stay unread until opened. */
internal class WorktreeTree(root: Path) {
    class Node(val file: WorktreeFile) : DefaultMutableTreeNode(file, file.directory) {
        var listed = false
    }

    val root = Node(WorktreeFile(root, true))
    val model = DefaultTreeModel(this.root, true)
    val folders = ListedFolders()

    fun listed(): List<Node> = this.root.preorderEnumeration().asSequence().filterIsInstance<Node>().filter { it.listed }.toList()

    /** Keeps unchanged nodes, so open folders and the selection survive a refresh. */
    fun update(node: Node, files: List<WorktreeFile>) {
        val wanted = files.toSet()
        node.children().toList().filterIsInstance<Node>().filter { it.file !in wanted }.forEach(model::removeNodeFromParent)
        val present = node.children().toList().filterIsInstance<Node>().mapTo(mutableSetOf()) { it.file }
        files.forEachIndexed { index, file -> if (file !in present) model.insertNodeInto(Node(file), node, index) }
        node.listed = true
    }

    companion object {
        /** Folders first, then by name. Git metadata is not a project file. */
        fun read(folder: Path): List<WorktreeFile> = Files.list(folder).use { paths ->
            paths.filter { it.fileName.toString() != ".git" }.map { WorktreeFile(it, Files.isDirectory(it)) }.toList()
        }.sortedWith(compareByDescending<WorktreeFile> { it.directory }.thenBy(String.CASE_INSENSITIVE_ORDER) { it.toString() }.thenBy { it.toString() })
    }
}

/**
 * Browses one worktree outside the open project, the counterpart of upstream's Explorer section.
 * Tree state is confined to the EDT; files are read on [executor].
 */
class WorktreeFilesView(private val project: Project, private val roots: () -> List<String>) : Disposable {
    private val log = logger<WorktreeFilesView>()
    private val app = ApplicationManager.getApplication()
    private val executor = AppExecutorUtil.createBoundedApplicationPoolExecutor("Varro worktree files", 1)
    private var polling: ScheduledFuture<*>? = null
    @Volatile private var tree: WorktreeTree? = null
    @Volatile private var disposed = false
    private val component: Tree by lazy { createComponent() }

    init {
        project.messageBus.connect(this).subscribe(ModuleRootListener.TOPIC, object : ModuleRootListener {
            override fun rootsChanged(event: ModuleRootEvent) = app.invokeLater {
                tree?.let { if (isInsideProject(it.root.file.path.toString())) close() }
            }
        })
    }

    /** Opens the view on [directory]. Failures reach the chat that asked for it. */
    fun show(directory: String) {
        check(!isInsideProject(directory)) { "This folder is already open in the Project view" }
        val root = Path.of(directory)
        check(Files.isDirectory(root)) { "The worktree folder no longer exists" }
        app.invokeAndWait {
            check(!disposed && !project.isDisposed) { "Project is closed" }
            val window = window() ?: error("The Worktree Files tool window is unavailable")
            stopPolling()
            val next = WorktreeTree(root)
            tree = next
            component.model = next.model
            component.emptyText.text = "Loading..."
            window.setAvailable(true)
            attach(window, next.root.file.toString(), directory)
            list(next, next.root)
            window.activate(null, true)
            polling = AppExecutorUtil.getAppScheduledExecutorService().scheduleWithFixedDelay({
                if (component.isShowing && next.folders.changed()) refresh()
            }, POLL_MS, POLL_MS, TimeUnit.MILLISECONDS)
        }
    }

    /** Stops reading the folder before its removal. */
    fun closeWithin(directory: String) {
        val root = tree?.root?.file?.path?.toString() ?: return
        if (WorkspacePaths.relativeWithin(root, directory) != null) app.invokeAndWait(::close)
    }

    private fun isInsideProject(directory: String) = roots().any { WorkspacePaths.relativeWithin(directory, it) != null }

    private fun window(): ToolWindow? = ToolWindowManager.getInstance(project).getToolWindow(TOOL_WINDOW_ID)

    private fun attach(window: ToolWindow, name: String, directory: String) {
        val content = window.contentManager.contents.firstOrNull() ?: ContentFactory.getInstance()
            .createContent(JBScrollPane(component), null, false).also {
                it.isCloseable = false
                window.contentManager.addContent(it)
                window.setTitleActions(listOf(
                    action("Refresh", AllIcons.Actions.Refresh) { refresh() },
                    action("Close Worktree Files", AllIcons.Actions.Close) { close() },
                ))
            }
        content.displayName = name
        content.description = directory
    }

    private fun action(text: String, icon: javax.swing.Icon, run: () -> Unit): AnAction = object : AnAction(text, null, icon), DumbAware {
        override fun getActionUpdateThread() = ActionUpdateThread.BGT
        override fun actionPerformed(event: AnActionEvent) = run()
    }

    private fun createComponent(): Tree = Tree(DefaultTreeModel(null)).apply {
        isRootVisible = false
        showsRootHandles = true
        cellRenderer = object : ColoredTreeCellRenderer() {
            override fun customizeCellRenderer(tree: JTree, value: Any?, selected: Boolean, expanded: Boolean, leaf: Boolean, row: Int, hasFocus: Boolean) {
                val file = (value as? WorktreeTree.Node)?.file ?: return
                icon = if (file.directory) AllIcons.Nodes.Folder
                    else com.intellij.openapi.fileTypes.FileTypeManager.getInstance().getFileTypeByFileName(file.toString()).icon
                append(file.toString())
            }
        }
        addTreeExpansionListener(object : TreeExpansionListener {
            override fun treeCollapsed(event: TreeExpansionEvent) = Unit
            override fun treeExpanded(event: TreeExpansionEvent) {
                val node = event.path.lastPathComponent as? WorktreeTree.Node ?: return
                this@WorktreeFilesView.tree?.takeIf { it.model === model && !node.listed }?.let { list(it, node) }
            }
        })
        object : DoubleClickListener() {
            override fun onDoubleClick(event: MouseEvent): Boolean = openSelected(this@apply)
        }.installOn(this)
        registerKeyboardAction({ openSelected(this) }, KeyStroke.getKeyStroke(KeyEvent.VK_ENTER, 0), javax.swing.JComponent.WHEN_FOCUSED)
        com.intellij.ui.TreeUIHelper.getInstance().installTreeSpeedSearch(this)
    }

    private fun openSelected(component: JTree): Boolean {
        val file = (component.selectionPath?.lastPathComponent as? WorktreeTree.Node)?.file?.takeUnless { it.directory } ?: return false
        executor.execute {
            val target = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(file.path) ?: return@execute
            app.invokeLater({ if (target.isValid) FileEditorManager.getInstance(project).openFile(target, true) }, project.disposed)
        }
        return true
    }

    private fun list(owner: WorktreeTree, node: WorktreeTree.Node) = executor.execute {
        if (tree !== owner || disposed) return@execute
        val files = try { owner.folders.read(node.file.path) } catch (failure: Exception) {
            log.warn("Could not read worktree folder ${node.file.path}", failure)
            null
        }
        app.invokeLater({
            if (tree !== owner) return@invokeLater
            if (node === owner.root) component.emptyText.text = if (files == null) "Could not read this folder." else "This folder is empty"
            owner.update(node, files.orEmpty())
            // An empty root has no row to expand, and new rows stay hidden until it is expanded.
            if (node === owner.root) component.expandPath(javax.swing.tree.TreePath(node))
        }, project.disposed)
    }

    private fun refresh() {
        val owner = tree ?: return
        if (disposed) return
        executor.execute {
            val missing = !Files.isDirectory(owner.root.file.path)
            app.invokeLater({
                if (tree !== owner) return@invokeLater
                if (missing) close() else owner.listed().forEach { node ->
                    if (Files.isDirectory(node.file.path)) list(owner, node) else owner.folders.forget(node.file.path)
                }
            }, project.disposed)
        }
    }

    private fun stopPolling() {
        polling?.cancel(false)
        polling = null
    }

    private fun close() {
        if (tree == null) return
        stopPolling()
        tree = null
        component.model = DefaultTreeModel(null)
        window()?.setAvailable(false)
    }

    override fun dispose() {
        disposed = true
        tree = null
        stopPolling()
        executor.shutdownNow()
    }

    companion object {
        const val TOOL_WINDOW_ID = "Worktree Files"
        private const val POLL_MS = 1_000L
    }
}
