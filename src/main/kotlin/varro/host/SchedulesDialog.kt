package varro.host

import com.google.gson.JsonObject
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.Messages
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.table.JBTable
import varro.protocol.*
import varro.server.WorkspacePaths
import java.awt.BorderLayout
import java.awt.Dimension
import java.time.Instant
import javax.swing.*
import javax.swing.table.DefaultTableModel

/** JetBrains uses native controls instead of VS Code's separate schedules webview. */
internal class SchedulesDialog(
    private val project: Project,
    private val schedules: Schedules,
    private val directory: String?,
    private val openSession: (String, String?) -> Unit,
) : DialogWrapper(project, false) {
    private val model = object : DefaultTableModel(arrayOf("Name", "Location", "Status", "Last run", "Trigger", "Next run", "Runs"), 0) {
        override fun isCellEditable(row: Int, column: Int) = false
    }
    private val table = JBTable(model)
    private val detail = JBTextArea().apply { isEditable = false; lineWrap = true; wrapStyleWord = true }
    private val status = JLabel().apply { putClientProperty("html.disable", true) }
    private val filter = JCheckBox("Current project", directory != null)
    private val controls = mutableMapOf<String, JButton>()
    private var rows = emptyList<JsonObject>()
    private var source: Schedules.Connection? = null
    private var pending: Schedules.Connection? = null
    private var rendering = false
    /** Run now clicks by schedule id. An instant job would otherwise flash by unseen. */
    private val runStartedAt = mutableMapOf<String, Long>()

    init {
        title = "OpenCode Schedules"
        isModal = false
        init()
        table.setDefaultRenderer(Any::class.java, javax.swing.table.DefaultTableCellRenderer().apply {
            putClientProperty("html.disable", true)
        })
        table.selectionModel.addListSelectionListener { if (!rendering) updateSelection() }
        filter.addActionListener { update(schedules.state) }
        schedules.setPanelVisible(true)
        update(schedules.state)
    }
    override fun createActions(): Array<Action> = arrayOf(cancelAction)
    override fun createCenterPanel(): JComponent = JPanel(BorderLayout(8, 8)).apply {
        preferredSize = Dimension(1000, 620)
        add(JPanel(BorderLayout(12, 0)).apply {
            add(filter, BorderLayout.WEST)
            add(status, BorderLayout.CENTER)
            add(JButton("Refresh").apply { addActionListener { schedules.refresh() } }, BorderLayout.EAST)
        }, BorderLayout.NORTH)
        add(JSplitPane(JSplitPane.VERTICAL_SPLIT, JBScrollPane(table), JBScrollPane(detail)).apply { resizeWeight = 0.6 }, BorderLayout.CENTER)
        add(JPanel().apply {
            for ((action, label) in listOf("pause" to "Pause", "resume" to "Resume", "run" to "Run now", "delete" to "Delete")) {
                add(JButton(label).also { button ->
                    controls[action] = button
                    button.addActionListener { mutate(action) }
                })
            }
            for ((key, label) in listOf("creator" to "Open creator session", "target" to "Open target session")) {
                add(JButton(label).also { button ->
                    controls[key] = button
                    button.addActionListener {
                        val row = selected() ?: return@addActionListener
                        val id = if (key == "creator") row.text("sessionID") else row.obj("action").obj("to").text("session")
                        id?.let { openSession(it, row.str("directory")) }
                    }
                })
            }
        }, BorderLayout.SOUTH)
    }
    fun update(snapshot: Schedules.Snapshot) {
        if (ApplicationManager.getApplication().isDispatchThread) render(snapshot)
        else ApplicationManager.getApplication().invokeLater { if (!isDisposed) render(snapshot) }
    }
    private fun render(snapshot: Schedules.Snapshot) {
        if (snapshot !== schedules.state) return
        val selected = selected()?.str("id")?.takeIf { source == snapshot.source }
        source = snapshot.source
        val focused = controls.values.firstOrNull { it.isFocusOwner }
        val next = snapshot.schedules.filter { !filter.isSelected || directory == null ||
            WorkspacePaths.relativeWithin(it.str("directory"), directory) != null }
        // Preserve displayed order during polling. New rows follow existing rows.
        val order = rows.mapIndexed { index, row -> row.str("id") to index }.toMap()
        rows = next.sortedWith(compareBy<JsonObject> { order[it.str("id")] ?: Int.MAX_VALUE }
            .thenByDescending { it.bool("running") == true }.thenBy { it.str("status") }.thenBy { it.long("nextDueAt") ?: Long.MAX_VALUE })
        // Don't disable a focused control while JTable temporarily clears selection.
        rendering = true
        model.rowCount = 0
        rows.forEach { row ->
            val trigger = row.obj("trigger")
            model.addRow(arrayOf<Any?>(row.text("name") ?: row.str("id"), row.str("directory"),
                if (row.bool("running") == true || row.str("id") in runStartedAt) "Running" else row.str("status"),
                Schedules.lastRunLabel(row),
                when (trigger.str("type")) {
                    "every" -> "Every ${trigger.str("every")}"
                    "at" -> "Once, ${trigger.str("at")}"
                    "cron" -> trigger.str("cron")
                    else -> "${trigger.str("event")} from ${trigger.str("server")}"
                },
                row.long("nextDueAt")?.let {
                    java.time.format.DateTimeFormatter.ofPattern("MMM d, yyyy HH:mm")
                        .format(Instant.ofEpochMilli(it).atZone(java.time.ZoneId.systemDefault()))
                }.orEmpty(),
                row.long("runCount") ?: 0))
        }
        rows.indexOfFirst { it.str("id") == selected }.takeIf { it >= 0 }?.let { table.setRowSelectionInterval(it, it) }
        rendering = false
        status.text = snapshot.error ?: snapshot.reason ?: if (snapshot.loading) "Loading…" else "${rows.size} schedule${if (rows.size == 1) "" else "s"}"
        updateSelection()
        if (focused != null && !focused.isEnabled) table.requestFocusInWindow()
    }
    private fun selected() = rows.getOrNull(table.selectedRow)
    private fun updateSelection() {
        val row = selected()
        detail.text = row?.let {
            val action = it.obj("action")
            listOf("Time zone: ${it.str("tz").orEmpty()}", "Action: ${action.str("type")}",
                action.str("prompt") ?: action.str("code") ?: action.str("command").orEmpty(),
                "Target: ${action.obj("to") ?: ""}", "Last outcome: ${Schedules.lastRunLabel(it)}",
                "Expires: ${it.long("expires")?.let(Instant::ofEpochMilli) ?: ""}",
                "", it.str("lastOutput").orEmpty()).joinToString("\n")
        }.orEmpty()
        controls.forEach { (action, button) ->
            button.isEnabled = pending != source && row != null && when (action) {
                "pause" -> row.str("status") == "active"
                "resume" -> row.str("status") == "paused"
                "run" -> Schedules.canRun(row, schedules.state.runNow)
                "delete" -> Schedules.canDelete(row)
                "creator" -> row.text("sessionID") != null
                "target" -> row.obj("action").obj("to").text("session") != null
                else -> false
            }
        }
    }
    private fun mutate(action: String) {
        val row = selected() ?: return
        val target = source ?: return
        if (action == "delete" && Messages.showYesNoDialog(project,
                "Delete \"${row.text("name") ?: row.str("id")}\"? This cannot be undone.",
                "Delete schedule", Messages.getWarningIcon()) != Messages.YES) return
        if (isDisposed || !schedules.isCurrent(target)) return
        val id = row.text("id")!!
        pending = target
        if (action == "run") {
            runStartedAt[id] = System.currentTimeMillis()
            render(schedules.state)
        } else updateSelection()
        ApplicationManager.getApplication().executeOnPooledThread {
            val failure = runCatching { schedules.control(id, action, target) }.exceptionOrNull()
            ApplicationManager.getApplication().invokeLater {
                if (isDisposed) return@invokeLater
                val settle = {
                    if (!isDisposed && pending == target) {
                        pending = null
                        if (runStartedAt.remove(id) != null) render(schedules.state) else updateSelection()
                        if (failure != null && schedules.isCurrent(target))
                            Messages.showErrorDialog(project, failure.message ?: "Schedule action failed", "OpenCode Schedules")
                    } else runStartedAt.remove(id)?.let { render(schedules.state) }
                }
                // A successful Run now reads Running for at least MIN_RUN_FEEDBACK_MS.
                val wait = runStartedAt[id]?.takeIf { failure == null }?.let { MIN_RUN_FEEDBACK_MS - (System.currentTimeMillis() - it) } ?: 0
                if (wait > 0) Timer(wait.toInt()) { settle() }.apply { isRepeats = false; start() } else settle()
            }
        }
    }
    override fun dispose() { schedules.setPanelVisible(false); super.dispose() }

    private companion object { const val MIN_RUN_FEEDBACK_MS = 1_200L }
}
