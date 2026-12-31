package varro.host

import com.google.gson.JsonObject
import com.intellij.notification.Notification
import com.intellij.notification.NotificationAction
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ApplicationActivationListener
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.text.StringUtil
import com.intellij.openapi.wm.IdeFrame
import com.intellij.ui.SystemNotifications
import com.intellij.util.Alarm
import varro.protocol.*
import varro.server.OpenCodeServer
import varro.server.ParsedServerEvent
import varro.server.RequestOptions
import varro.server.ServerStatus
import varro.server.WorkspacePaths
import varro.settings.VarroSettings
import varro.store.VarroStore
import javax.sound.sampled.AudioSystem
import javax.sound.sampled.Clip
import javax.sound.sampled.LineEvent

/** Owns delivery for a project, independently of the number or visibility of its webviews. */
internal class ProjectNotifications(
    private val project: Project,
    private val server: OpenCodeServer,
    private val settings: VarroSettings,
    private val store: VarroStore,
    /** A conversation retained outside the project, or a subagent inheriting its grant. */
    private val isGranted: (String) -> Boolean = { false },
    /** Where a chat that left this project is now, when this project keeps a link to it. */
    private val movedTo: (String) -> SessionTransfers.OriginLink? = { null },
    private val pendingSnapshot: (String, () -> Boolean) -> PendingRequests.Snapshot,
    private val openChat: (String) -> Unit,
) : Disposable {
    private val log = logger<ProjectNotifications>()
    private val app = ApplicationManager.getApplication()
    private val alarm = Alarm(Alarm.ThreadToUse.SWING_THREAD, this)
    @Volatile private var disposed = false
    private var generation = 0
    private var reconciliation = 0
    private val loadingSessions = mutableSetOf<String>()
    private val scopedSessions = linkedSetOf<String>()
    private var lastNotification: Notification? = null
    private val soundLock = Any()
    private val windows = NotificationWindows(
        varro.settings.SharedSettingsFile.location().resolveSibling("notification-windows"),
        com.intellij.util.concurrency.AppExecutorUtil.createBoundedApplicationPoolExecutor("Varro notification windows", 1),
    )
    private var clip: Clip? = null
    private val state = AttentionNotifications(::preferences, ::isFocused, ::inScope, dismiss = {
        runCatching { lastNotification?.expire() }.onFailure { log.warn("Could not dismiss Varro IDE notification", it) }
        lastNotification = null
    }, readAt = { varro.store.SessionReadStore.getInstance().seenAt(it) }, loadSession = ::loadDetails)

    init {
        app.messageBus.connect(this).subscribe(ApplicationActivationListener.TOPIC, object : ApplicationActivationListener {
            override fun applicationActivated(ideFrame: IdeFrame) = onEdt { state.update() }
            override fun applicationDeactivated(ideFrame: IdeFrame) = onEdt { state.update() }
        })
        // Switching between project windows need not deactivate the application.
        val focus = java.awt.KeyboardFocusManager.getCurrentKeyboardFocusManager()
        val listener = java.beans.PropertyChangeListener { onEdt { state.update() } }
        focus.addPropertyChangeListener("activeWindow", listener)
        com.intellij.openapi.util.Disposer.register(this, Disposable { focus.removePropertyChangeListener("activeWindow", listener) })
        // A reply read in another project window is no longer news here.
        app.messageBus.connect(this).subscribe(varro.store.SessionReadStore.TOPIC,
            varro.store.SessionReadStore.Listener { onEdt { state.read() } })
    }

    private fun preferences() = AttentionNotifications.Settings(settings.notificationsNative, buildSet {
        if (settings.notificationsSoundPermission) add(AttentionNotifications.Kind.PERMISSION)
        if (settings.notificationsSoundQuestion) add(AttentionNotifications.Kind.QUESTION)
        if (settings.notificationsSoundCompleted) add(AttentionNotifications.Kind.COMPLETED)
        if (settings.notificationsSoundPlanReady) add(AttentionNotifications.Kind.PLAN_READY)
        if (settings.notificationsSoundBackgroundStuck) add(AttentionNotifications.Kind.BACKGROUND_STUCK)
    })

    private fun inScope(id: String): Boolean? {
        if (id in store.hiddenSessionIds) return false
        // Explicit history access can authorize a hidden link. It must stay silent in that origin,
        // including for requests from the moved chat's children.
        if (movedTo(id)?.hidden == true) return false
        if (isGranted(id)) return true
        val directory = server.transport.observedSessionDirectories()[id] ?: return if (id in scopedSessions) true else null
        return WorkspacePaths.isSame(directory, project.basePath)
    }

    private fun rememberScope(id: String) {
        scopedSessions.add(id)
        if (scopedSessions.size > 4096) scopedSessions.remove(scopedSessions.first())
    }

    private fun onEdt(action: () -> Unit) {
        app.invokeLater {
            if (!disposed && !project.isDisposed) {
                action()
                schedule()
            }
        }
    }

    /** [readOrder] keeps a late read from undoing a newer rename. */
    fun observeSession(info: JsonObject, readOrder: Long? = null) {
        val copy = info.deepCopy()
        onEdt {
            val id = copy.text("id") ?: return@onEdt
            val directory = copy.text("directory")
            if (directory != null && !WorkspacePaths.isSame(directory, project.basePath)) return@onEdt
            if (directory != null) rememberScope(id)
            state.observeSession(copy, readOrder = readOrder)
        }
    }

    fun event(event: ParsedServerEvent) {
        if (event.type !in EVENT_TYPES || event.sequenceOnly) return
        onEdt {
            if (event.type == "server.connected") {
                generation++
                loadingSessions.clear()
            }
            val info = event.properties.obj("info") ?: event.properties
            val sessionId = event.properties.text("sessionID") ?: info.text("sessionID")
                ?: if (event.type in setOf("session.created", "session.updated")) info.text("id") else null
            if (sessionId != null && event.workspaceDirectory != null && WorkspacePaths.isSame(event.workspaceDirectory, project.basePath)) rememberScope(sessionId)
            if (sessionId != null && inScope(sessionId) == false) return@onEdt
            state.handle(event)
            sessionId?.let(::loadSession)
            if (event.type in setOf("session.created", "session.updated")) info.text("id")?.let(::loadSession)
            if (event.type == "server.connected" && enabled()) reconcilePending()
        }
    }

    fun revealPermission(id: String) = onEdt { state.revealPermission(id) }
    fun seen(id: String) = onEdt { if (isFocused()) state.seen(id) }
    fun settingsChanged() = onEdt {
        updateWindow()
        state.update()
        if (enabled() && server.currentStatus() is ServerStatus.Running) reconcilePending()
    }

    fun statusChanged() = onEdt { updateWindow() }

    /** Claims this project's folder while the window can announce its chats. */
    private fun updateWindow() {
        val status = server.currentStatus() as? ServerStatus.Running
        val active = enabled() && status?.eventStream == varro.server.EventStreamState.HEALTHY
        windows.select(server.url(), project.basePath.takeIf { active })
    }

    /** Only successful replies clear attention. A failed POST leaves its pending alert intact. */
    fun requestSucceeded(method: String, path: String) {
        if (method.uppercase() != "POST") return
        val parts = path.substringBefore('?').trim('/').split('/')
        if (parts.size != 3) return
        if (parts[0] == "session" && parts[2] == "abort") {
            onEdt { state.aborted(parts[1]) }
            return
        }
        val kind = when {
            parts[0] == "permission" && parts[2] == "reply" -> AttentionNotifications.Kind.PERMISSION
            parts[0] == "question" && parts[2] in setOf("reply", "reject") -> AttentionNotifications.Kind.QUESTION
            else -> return
        }
        val id = java.net.URLDecoder.decode(parts[1], Charsets.UTF_8)
        onEdt { state.resolve(kind, id) }
    }

    private fun loadSession(id: String) {
        if (enabled() && inScope(id) != false && !state.knowsSession(id)) readSession(id)
    }

    /** Shares a read already in flight. Delivery waits for the outcome, up to its own limit. */
    private fun loadDetails(id: String) {
        if (id !in loadingSessions && !readSession(id)) state.sessionLoaded(id)
    }

    private fun readSession(id: String): Boolean {
        if (!id.matches(Regex("[A-Za-z0-9_-]+")) || !loadingSessions.add(id)) return false
        val startedGeneration = generation
        val order = varro.server.ReadOrder.next()
        app.executeOnPooledThread {
            val session = runCatching {
                server.transport.request("GET", "/session/$id", options = RequestOptions(timeoutMs = 2_000,
                    maxResponseBytes = 2 * 1024 * 1024, quietFailures = true, isCancelled = { disposed })).data.asObjectOrNull()?.takeIf { it.text("id") == id }
            }.getOrElse { log.debug("Could not load notification session metadata", it); null }
            onEdt {
                if (startedGeneration != generation) return@onEdt
                loadingSessions.remove(id)
                if (session != null && inScope(id) == true) {
                    state.observeSession(session, readOrder = order)
                    session.text("parentID")?.let(::loadSession)
                }
                state.sessionLoaded(id)
            }
        }
        return true
    }

    private fun enabled() = preferences().let { it.native || it.sounds.isNotEmpty() }

    private fun reconcilePending() {
        val startedAt = state.snapshotRevision()
        val startedGeneration = generation
        val requestGeneration = ++reconciliation
        for ((path, kind) in listOf("/permission" to AttentionNotifications.Kind.PERMISSION, "/question" to AttentionNotifications.Kind.QUESTION)) {
            app.executeOnPooledThread {
                val snapshot = runCatching {
                    pendingSnapshot(path) { disposed }
                }.getOrElse { log.debug("Could not reconcile notification requests", it); null }
                if (snapshot != null) onEdt {
                    if (startedGeneration != generation || requestGeneration != reconciliation) return@onEdt
                    state.reconcile(kind, snapshot.items, startedAt, snapshot.unavailable)
                    snapshot.items.forEach { it.asObjectOrNull().text("sessionID")?.let(::loadSession) }
                }
            }
        }
    }

    private fun schedule() {
        alarm.cancelAllRequests()
        val deadline = state.nextDeadline() ?: return
        alarm.addRequest({
            if (!disposed && !project.isDisposed) {
                state.update()
                // Check for an open destination only when the batch includes a moved chat.
                if (state.dueSessions().none { movedTo(it) != null }) deliverDue { true }
                else app.executeOnPooledThread {
                    val include = windows.deliveryFilter(server.url())
                    app.invokeLater { if (!disposed && !project.isDisposed) deliverDue { include(movedTo(it)?.directory) } }
                }
            }
        }, (deadline - System.currentTimeMillis()).coerceIn(1, Int.MAX_VALUE.toLong()).toInt())
    }

    private fun deliverDue(include: (String) -> Boolean) {
        state.deliver(include)?.let(::deliver)
        schedule()
    }

    private fun deliver(delivery: AttentionNotifications.Delivery) {
        if (delivery.native) runCatching {
            val projectName = AttentionNotifications.clean(project.name)
            SystemNotifications.getInstance().notify("Varro attention", "Project: $projectName", "${delivery.title}\n${delivery.message}")
            // Keep an actionable entry in the IDE's notification list as well as the desktop banner.
            lastNotification?.expire()
            lastNotification = NotificationGroupManager.getInstance().getNotificationGroup(GROUP)
                .createNotification(StringUtil.escapeXmlEntities(delivery.title), StringUtil.escapeXmlEntities(delivery.message), NotificationType.INFORMATION)
                .addAction(NotificationAction.createSimpleExpiring("Open chat") { if (!disposed && !project.isDisposed) openChat(delivery.sessionId) })
                .also { it.notify(project) }
        }.onFailure { log.warn("Could not show Varro desktop notification", it) }
        if (delivery.sound) app.executeOnPooledThread {
            runCatching { playSound() }.onFailure { if (!disposed) log.warn("Could not play Varro notification sound", it) }
        }
    }

    private fun playSound() = synchronized(soundLock) {
        if (disposed || isFocused()) return@synchronized
        val resource = requireNotNull(javaClass.getResource("/notifications/water-bubble.wav")) { "Notification sound is missing" }
        AudioSystem.getAudioInputStream(resource).use { audio ->
            clip?.close()
            val next = AudioSystem.getClip()
            try {
                next.open(audio)
                next.addLineListener { event -> if (event.type == LineEvent.Type.STOP) next.close() }
                clip = next
                next.start()
            } catch (error: Exception) {
                next.close()
                throw error
            }
        }
    }

    private fun isFocused(): Boolean = ViewAttention.isWindowActive(project)

    override fun dispose() {
        disposed = true
        windows.select()
        alarm.cancelAllRequests()
        lastNotification?.expire()
        synchronized(soundLock) { clip?.close(); clip = null }
    }

    companion object {
        const val GROUP = "Varro Chat Activity"
        private val EVENT_TYPES = setOf(
            "server.connected", "server.instance.disposed", "global.disposed",
            "session.created", "session.updated", "session.deleted", "session.status", "session.idle", "session.error",
            "session.next.prompt.admitted", "session.next.prompted", "session.next.step.started", "session.next.step.ended",
            "session.next.step.failed", "session.next.agent.switched", "message.updated",
            "permission.asked", "permission.updated", "permission.v2.asked", "permission.replied", "permission.v2.replied",
            "question.asked", "question.v2.asked", "question.replied", "question.rejected", "question.v2.replied", "question.v2.rejected",
        )
    }
}
