package varro.host

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.fileTypes.FileTypeManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.popup.JBPopup
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.ui.CollectionListModel
import com.intellij.ui.ColoredListCellRenderer
import com.intellij.ui.DocumentAdapter
import com.intellij.ui.ScrollingUtil
import com.intellij.ui.SearchTextField
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.components.JBList
import com.intellij.ui.components.JBScrollPane
import com.intellij.util.ui.JBUI
import java.awt.BorderLayout
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.util.concurrent.Executor
import javax.swing.JList
import javax.swing.JPanel
import javax.swing.KeyStroke
import javax.swing.event.DocumentEvent

/** Finds a file in a worktree the IDE does not index. Confined to the EDT; ranking runs on [executor]. */
internal class WorktreeFilePicker(
    private val project: Project,
    private val executor: Executor,
    title: String,
    private val open: (String) -> Unit,
) {
    private val model = CollectionListModel<String>()
    private val list = JBList(model)
    private val field = SearchTextField(false)
    private var listing: WorktreeListing? = null
    private var generation = 0
    private val popup: JBPopup

    init {
        list.setPaintBusy(true)
        list.emptyText.text = "Loading..."
        list.cellRenderer = object : ColoredListCellRenderer<String>() {
            override fun customizeCellRenderer(list: JList<out String>, value: String?, index: Int, selected: Boolean, hasFocus: Boolean) {
                val path = value ?: return
                val name = path.substringAfterLast('/')
                icon = FileTypeManager.getInstance().getFileTypeByFileName(name).icon
                append(name)
                listing?.changed?.get(path)?.let { append("  $it", SimpleTextAttributes.GRAYED_BOLD_ATTRIBUTES) }
                if ('/' in path) append("  ${path.substringBeforeLast('/')}", SimpleTextAttributes.GRAYED_ATTRIBUTES)
            }
        }
        list.addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(event: MouseEvent) = accept()
        })
        val editor = field.textEditor
        editor.emptyText.text = "File name or path"
        editor.document.addDocumentListener(object : DocumentAdapter() {
            override fun textChanged(event: DocumentEvent) = rank()
        })
        editor.registerKeyboardAction({ accept() }, KeyStroke.getKeyStroke(KeyEvent.VK_ENTER, 0), javax.swing.JComponent.WHEN_FOCUSED)
        ScrollingUtil.installActions(list, editor)
        val panel = JPanel(BorderLayout()).apply {
            add(field, BorderLayout.NORTH)
            add(JBScrollPane(list), BorderLayout.CENTER)
            preferredSize = JBUI.size(600, 400)
        }
        popup = JBPopupFactory.getInstance().createComponentPopupBuilder(panel, editor).setTitle(title).setProject(project)
            .setRequestFocus(true).setMovable(true).setResizable(true).setAdText("Ignored files are not listed")
            .setDimensionServiceKey(project, "Varro.WorktreeFilePicker", false).createPopup()
    }

    fun show() = popup.showCenteredInCurrentWindow(project)
    fun close() { if (!popup.isDisposed) popup.cancel() }

    fun loaded(files: WorktreeListing?) {
        if (popup.isDisposed) return
        listing = files
        list.setPaintBusy(false)
        list.emptyText.text = if (files == null) "Could not list files in this worktree." else "No matching files"
        rank()
    }

    private fun rank() {
        val files = listing ?: return
        val query = field.text
        val current = ++generation
        executor.execute {
            val results = rank(files, query)
            ApplicationManager.getApplication().invokeLater({
                if (current != generation || popup.isDisposed) return@invokeLater
                model.replaceAll(results)
                if (results.isNotEmpty()) ScrollingUtil.selectItem(list, 0)
            }, project.disposed)
        }
    }

    private fun accept() {
        val path = list.selectedValue ?: return
        popup.closeOk(null)
        open(path)
    }

    companion object {
        const val LIMIT = 100

        /** Changed files first, then the rest, each by how well they match. */
        fun rank(listing: WorktreeListing, query: String): List<String> {
            fun best(paths: Sequence<String>): List<String> = if (query.isBlank()) paths.take(LIMIT).toList()
                else FileSearch<String>(query, LIMIT).apply { paths.forEach { offer(it, it) } }.results()
            return best(listing.changed.keys.asSequence()) + best(listing.files.asSequence().filter { it !in listing.changed })
        }
    }
}
