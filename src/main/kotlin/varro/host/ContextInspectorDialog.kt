package varro.host

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.table.JBTable
import varro.protocol.*
import varro.server.ParsedServerEvent
import java.awt.BorderLayout
import java.awt.Dimension
import java.awt.datatransfer.StringSelection
import javax.swing.*
import javax.swing.table.DefaultTableCellRenderer
import javax.swing.table.DefaultTableModel

/** Project-owned, modeless inspector. Only an explicit preview reads prompt text. */
internal class ContextInspectorDialog(
    private val project: Project,
    private val inspection: ContextInspection,
) : DialogWrapper(project, false) {
    private val app = ApplicationManager.getApplication()
    private val mode = JComboBox(arrayOf("Estimated breakdown", "Prompt order"))
    private val summary = JLabel().apply { putClientProperty("html.disable", true) }
    private val model = object : DefaultTableModel(arrayOf("Category", "Item", "Tokens"), 0) {
        override fun isCellEditable(row: Int, column: Int) = false
    }
    private val table = JBTable(model)
    private val detail = JBTextArea().apply { isEditable = false; lineWrap = true; wrapStyleWord = true }
    private val open = JButton("Open file")
    private val preview = JButton("Preview")
    private val copy = JButton("Copy")
    private val refreshTimer = Timer(250) { refresh() }.apply { isRepeats = false }
    private var sequence = 0L
    private var parts = emptyList<ContextInspection.Part>()
    private val files = mutableMapOf<Int, String>()
    @Volatile private var revision = 0

    init {
        title = "Context inspector"
        isModal = false
        init()
        table.setDefaultRenderer(Any::class.java, DefaultTableCellRenderer().apply { putClientProperty("html.disable", true) })
        table.setSelectionMode(ListSelectionModel.SINGLE_SELECTION)
        table.columnModel.getColumn(1).preferredWidth = 410
        table.selectionModel.addListSelectionListener { if (!it.valueIsAdjusting) select() }
        mode.addActionListener { refresh() }
        open.addActionListener {
            val file = files[table.selectedRow] ?: return@addActionListener
            load({ cancelled ->
                LocalFileSystem.getInstance().refreshAndFindFileByNioFile(inspection.file(file, cancelled))
                    ?: error("File unavailable")
            }) { FileEditorManager.getInstance(project).openFile(it, true) }
        }
        preview.addActionListener {
            val part = parts.getOrNull(table.selectedRow) ?: return@addActionListener
            val through = sequence
            detail.text = "Loading…"
            copy.isEnabled = false
            load({ inspection.parts(through, part, it) }) {
                sequence = it.throughSeq
                detail.text = it.preview ?: "No preview available."
                detail.caretPosition = 0
                copy.isEnabled = !it.preview.isNullOrEmpty()
            }
        }
        copy.addActionListener { CopyPasteManager.getInstance().setContents(StringSelection(detail.text)) }
        refresh()
    }

    override fun createActions(): Array<Action> = arrayOf(cancelAction)
    override fun createCenterPanel() = JPanel(BorderLayout(8, 8)).apply {
        preferredSize = Dimension(860, 540)
        add(JPanel(BorderLayout(8, 0)).apply {
            add(mode, BorderLayout.WEST)
            add(summary)
            add(JButton("Refresh").apply { addActionListener { refresh() } }, BorderLayout.EAST)
        }, BorderLayout.NORTH)
        add(JSplitPane(JSplitPane.VERTICAL_SPLIT, JBScrollPane(table), JBScrollPane(detail)).apply {
            resizeWeight = 0.65
        })
        add(JPanel().apply {
            add(open)
            add(preview)
            add(JCheckBox("Wrap", true).apply { addActionListener { detail.lineWrap = isSelected } })
            add(copy)
        }, BorderLayout.SOUTH)
    }

    private fun select() {
        revision++
        val row = table.selectedRow
        val part = parts.getOrNull(row)
        open.isEnabled = row in files
        preview.isEnabled = part?.identity != null
        copy.isEnabled = false
        detail.text = part?.wire ?: if (row >= 0) model.getValueAt(row, 1).toString() else ""
    }

    private fun refresh() {
        refreshTimer.stop()
        model.rowCount = 0
        files.clear()
        parts = emptyList()
        select()
        summary.text = "Loading…"
        val through = sequence
        if (mode.selectedIndex == 1) {
            load({ inspection.parts(through, null, it) }) { index ->
                sequence = index.throughSeq
                parts = index.parts
                summary.text = "${index.source} · ${parts.size} parts · Message text stays hidden"
                parts.forEach { model.addRow(arrayOf("${it.index + 1}  ${it.role}", it.title, number(it.tokens))) }
            }
        } else load({ cancelled ->
            inspection.usage(cancelled).also { check(it.second.throughSeq >= through) }
        }) { (name, usage) ->
            title = "Context inspector: $name"
            sequence = usage.throughSeq
            summary.text = buildString {
                append(if (usage.measured > 0) "Measured ${number(usage.measured)}" else "Estimated ${number(usage.estimatedTotal)}")
                if (usage.limit > 0) append(" / ${number(usage.limit)}")
                append(" tokens")
                usage.compactionTrigger?.let { append(" · Compact at ${number(it)}") }
                usage.reserve?.let { append(" · ${number(it)} reserved") }
            }
            model.addRow(arrayOf("Estimated total", "", number(usage.estimatedTotal)))
            for (bucket in usage.buckets) {
                val label = if (bucket.count > bucket.items.size) "Top ${bucket.items.size} of ${number(bucket.count)}" else ""
                model.addRow(arrayOf(bucket.label, label, number(bucket.tokens)))
                bucket.items.forEach {
                    if (bucket.id == "files") files[model.rowCount] = it.label
                    model.addRow(arrayOf("", it.label, number(it.tokens)))
                }
            }
        }
    }

    private fun number(n: Long) = "%,d".format(n)

    private fun <T> load(read: (() -> Boolean) -> T, display: (T) -> Unit) {
        val ticket = ++revision
        app.executeOnPooledThread {
            val result = runCatching { read { ticket != revision || project.isDisposed } }
            app.invokeLater {
                if (ticket != revision || isDisposed || project.isDisposed) return@invokeLater
                if (!inspection.current()) close(0)
                else result.fold(display) {
                    detail.text = ""
                    summary.text = "Context unavailable or changed. Refresh to try again."
                }
            }
        }
    }

    fun event(event: ParsedServerEvent) {
        val props = event.properties
        val info = props.obj("info")
        val part = props.obj("part")
        val id = inspection.id
        val deleted = event.type == "session.deleted" && info.str("id") == id
        if (!deleted && !when (event.type) {
            "session.compacted" -> props.str("sessionID") == id
            "message.updated" -> info.str("sessionID") == id && info.str("role") == "assistant" && info.obj("time").hasNonNull("completed")
            "message.part.updated" -> part.str("sessionID") == id && part.str("type") == "step-finish"
            else -> false
        }) return
        app.invokeLater {
            if (!isDisposed) {
                if (deleted || !inspection.current()) close(0)
                else if (isShowing && !copy.isEnabled) refreshTimer.restart()
            }
        }
    }

    override fun dispose() {
        revision++
        refreshTimer.stop()
        detail.text = ""
        super.dispose()
    }
}
