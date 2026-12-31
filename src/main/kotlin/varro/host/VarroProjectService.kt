package varro.host

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.guessProjectDir
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.wm.ToolWindowManager
import varro.protocol.Json
import varro.protocol.asObjectOrNull
import varro.protocol.arr
import varro.protocol.bool
import varro.protocol.int
import varro.protocol.long
import varro.protocol.num
import varro.protocol.obj
import varro.protocol.str
import varro.protocol.strings
import varro.protocol.text
import varro.server.OpenCodeServer
import varro.server.OpenCodeCli
import varro.server.ServerErrorKind
import varro.server.ServerEvents
import varro.server.ServerStatus
import varro.server.WorkspacePaths
import varro.settings.VarroSettings
import varro.store.VarroStore
import varro.store.VarroModelStore
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Composition root for one project.
 *
 * JetBrains counterpart of `src/extension/sidebar-provider.ts`. It owns the
 * long-lived pieces - the OpenCode server, the editor context tracker, the
 * stores - and connects them to however many webview surfaces are open.
 *
 * Ownership is deliberately here rather than in the tool window: a tool window
 * is created and destroyed as the user shows and hides it, while a running
 * OpenCode session must survive that. Upstream makes the same split for the same
 * reason.
 */
@Service(Service.Level.PROJECT)
class VarroProjectService(private val project: Project) : Disposable {

    private val log = logger<VarroProjectService>()

    // Plain state is declared before the collaborators below on purpose. Kotlin
    // runs property initializers in declaration order, and those collaborators
    // are handed callbacks that reach back into this object; a callback that
    // fires early must not find these fields still null.

    /** Attached webview surfaces. A project can have the tool window and editor tabs. */
    private val panels = CopyOnWriteArrayList<WebviewHost>()
    private val routes = java.util.concurrent.ConcurrentHashMap<String, JsonObject>()
    private val busySessions = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private val proxies = java.util.concurrent.ConcurrentHashMap<WebviewHost, RestProxy>()
    @Volatile private var focusedHost: WebviewHost? = null

    /** The sidebar chat's selected model and reasoning, as `ChatModelSelection`. */
    @Volatile var activeChatModel: JsonObject? = null
        private set
    private val chatProviders = java.util.concurrent.ConcurrentHashMap<WebviewHost, String>()
    private val commandHistory = java.util.concurrent.ConcurrentHashMap<WebviewHost, CommandHistoryState>()
    /** The chat each view shows, as it last reported. */
    private val openChats = java.util.concurrent.ConcurrentHashMap<WebviewHost, String>()
    private val connectionNotices = ConnectionNotices<WebviewHost>()
    /** Editor chats that were just opened and take focus once their composer exists. */
    private val focusWhenMounted = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    /** The active editor tab's chat view. Kept up to date on the EDT. */
    @Volatile private var activeEditorViewId: String? = null

    /**
     * The one surface that runs Full/Auto permission automation. Without an owner
     * every webview only shows prompts; with several, each would judge and reply
     * to the same request. The lease changes with the owner so stale replies lose.
     */
    @Volatile private var permissionOwner: WebviewHost? = null
    @Volatile private var permissionLease = 0L

    private val started = AtomicBoolean(false)
    private val checkingInstall = AtomicBoolean(false)
    private val lastStatus = AtomicReference<ServerStatus>(ServerStatus.Stopped)
    private val streamingToolContent = StreamingToolContent()

    /** Sessions whose run was cut short by a reload, offered back for recovery. */
    private val interruptedSessionIds = AtomicReference<List<String>>(emptyList())

    val settings: VarroSettings = VarroSettings.getInstance()
    val store: VarroStore = VarroStore.getInstance(project)
    private val queue = QueuedDispatches(java.nio.file.Path.of(
        com.intellij.openapi.application.PathManager.getConfigPath(), "varro", project.locationHash, "queued-dispatches.json",
    ), store.queuedMessages)
    private val modelStore = VarroModelStore.getInstance()
    private val sessionReads = varro.store.SessionReadStore.getInstance()
    private val marks = varro.store.SharedSessionMarks.getInstance()
    /** Reads embedded in each view's page, so `ready` sends only those that landed since. */
    private val embeddedReads = java.util.concurrent.ConcurrentHashMap<String, Map<String, Long>>()
    val editor: EditorIntegration = EditorIntegration(project)
    val terminal: TerminalService = TerminalService(project)
    private val worktreeFiles = lazy { WorktreeFilesView(project, ::transferRoots).also { Disposer.register(this, it) } }
    private val promptAdmissions = varro.server.PromptAdmissions()
    private val draftImages = DraftImageStore(java.nio.file.Path.of(
        com.intellij.openapi.application.PathManager.getConfigPath(), "varro", project.locationHash, "draft-images"))
    private val sessionFolders = object : SessionFolders {
        override fun openTerminal(directory: String) {
            requireLocalFolders("Opening a terminal in a conversation's folder")
            terminal.openIn(directory)
        }
        override fun showFiles(directory: String) {
            requireLocalFolders("Browsing a conversation's folder")
            worktreeFiles.value.show(directory)
        }
        override fun showChanges(directory: String) {
            requireLocalFolders("Showing a conversation's changes")
            WorktreeChanges.show(project, directory)
        }
        override fun closeFiles(directory: String) {
            if (worktreeFiles.isInitialized()) worktreeFiles.value.closeWithin(directory)
        }
    }

    /** An attached server's folders can belong to another computer or a container. */
    private fun requireLocalFolders(action: String) = check(!server.isAttachOnly()) {
        "$action is not supported in attach-only mode. Run this action on the OpenCode server host or inside the container."
    }
    private val attachments = AttachmentStore(
        java.nio.file.Path.of(com.intellij.openapi.application.PathManager.getSystemPath(), "varro", "attachments", project.locationHash),
    ) { project.basePath }

    val server: OpenCodeServer = OpenCodeServer(
        settings = settings,
        initialSavedPermissions = store.serverMemoryPermissions,
        persistSavedPermissions = { store.serverMemoryPermissions = it },
        isWorkspaceFolder = { it in transferRoots() },
        readSymlinkedDirectories = { version ->
            LocalSessionDirectories.symlinked(LocalUsageDatabase.defaultPath(com.intellij.util.EnvironmentUtil.getEnvironmentMap()), version)
        },
        workspaceCwd = { project.guessProjectDir()?.path ?: project.basePath },
    ).also {
        it.trustedServers = varro.server.TrustedServers({ store.trustedServers }, { value -> store.trustedServers = value })
        it.confirmConnection = ServerConnectionPrompt(project)::ask
    }

    val context: ContextProvider = ContextProvider(project) { panels.isNotEmpty() || queue.hasPending() }

    private fun transferRoots(): List<String> = (listOfNotNull(project.basePath) +
        context.context.arr("workspaceFolders")?.mapNotNull { it.asObjectOrNull().text("path") }.orEmpty()).distinct()

    private val sessionLocations = SessionLocations(server.transport::request, { server.transport.apiVersion },
        { Triple(server.requestGeneration(), server.url(), store.sessionHistoryScope) }, ::transferRoots)
    private val setupGuides = SessionSetupGuides()

    private fun authorizedTransferDirectory(id: String, directory: String): Boolean = transfers.get(id)?.let {
        varro.server.WorkspacePaths.isSame(it.str("directory"), directory) && it.obj("transfer").bool("available") == true
    } == true

    private val transfers = SessionTransfers(store.sessionTransfers, { store.sessionTransfers = it }, server::url, ::transferRoots,
        readSession = { id -> server.transport.request("GET", "/session/${java.net.URLEncoder.encode(id, Charsets.UTF_8)}",
            options = varro.server.RequestOptions(unscoped = true)).data },
        publish = { payload ->
            broadcast("session/transferred", payload)
            historyChanged(false)
        },
        invalidateCatalog = { historyChanged(false) },
        authorizeWorktree = sessionLocations::authorizeTransferred,
        knownWorktree = sessionLocations::knownTransferred,
    )

    private fun isHiddenOrRecycled(id: String): Boolean = id in store.hiddenSessionIds || marks.isTrashed(id) ||
        store.recycleBin.any { entry ->
            entry.asObjectOrNull().str("rootID") == id ||
                entry.asObjectOrNull().arr("sessions")?.any { it.asObjectOrNull().str("id") == id } == true
        }

    /** Retained conversations outside the open roots, and the subagents they run there. */
    private val sessionGrants = SessionGrants(
        roots = ::transferRoots,
        links = { transfers.list() },
        verify = { id -> transfers.get(id)?.obj("transfer")?.bool("available") == true },
        observedDirectory = { id -> server.transport.observedSessionDirectory(id) },
        readSession = { id -> server.transport.request("GET", "/session/${java.net.URLEncoder.encode(id, Charsets.UTF_8)}",
            options = varro.server.RequestOptions(unscoped = true, timeoutMs = 5_000, maxResponseBytes = 2 * 1024 * 1024)).data.asObjectOrNull() },
        connection = { listOf(server.requestGeneration(), server.url(), transferRoots().map(varro.server.WorkspacePaths::normalizeIdentity)) },
        executor = com.intellij.util.concurrency.AppExecutorUtil.getAppExecutorService(),
    )

    /** Sessions in nested folders and project worktrees that this window's history catalog owns. */
    private val sessionCatalog = SessionCatalog(
        key = project.basePath?.let(varro.server.WorkspacePaths::normalizeIdentity) ?: project.locationHash,
        roots = ::transferRoots,
        scope = { store.sessionHistoryScope },
        readProject = { root -> SessionCatalog.currentProject({ path, directory -> server.transport.request("GET", path,
            options = varro.server.RequestOptions(directory = directory, timeoutMs = 5_000, maxResponseBytes = 1024 * 1024)).data }, root) },
        readSession = { id -> server.transport.request("GET", "/session/${java.net.URLEncoder.encode(id, Charsets.UTF_8)}",
            options = varro.server.RequestOptions(unscoped = true, timeoutMs = 5_000, maxResponseBytes = 2 * 1024 * 1024)).data.asObjectOrNull() },
        connection = { listOf(server.requestGeneration(), server.url(), transferRoots().map(varro.server.WorkspacePaths::normalizeIdentity)) },
        executor = com.intellij.util.concurrency.AppExecutorUtil.getAppExecutorService(),
        lineage = sessionGrants::lineage,
        projectRestored = { if (!project.isDisposed) broadcast("session/catalog-invalidated") },
    )

    private val eventRouter = GrantedEventRouter<varro.server.ParsedServerEvent>(EventAccesses(sessionGrants, sessionCatalog), ::isHiddenOrRecycled,
        isStillPending = { event ->
            val props = event.properties.obj("info") ?: event.properties
            val id = props.str("id") ?: props.str("permissionID") ?: props.str("requestID")
            id != null && server.transport.isPendingAttentionRequest(id)
        },
        deliver = ::deliverServerEvent,
    )

    private val eventRouting = HostEventRouting(::transferRoots, sessionGrants, sessionCatalog, eventRouter)

    private val notifications = ProjectNotifications(project, server, settings, store,
        pendingSnapshot = { path, cancelled -> projectProxyDelegate.value.pendingSnapshot(path, cancelled) }, isGranted = { id ->
        (sessionGrants.grant(id) != null || sessionCatalog.ownsSession(id)) && !sessionGrants.isHiddenLineage(listOf(id), ::isHiddenOrRecycled)
    }, movedTo = ::movedTo) { sessionId ->
        revealSession(sessionId, null) { directory ->
            sessionGrants.isGranted(sessionId, directory) ||
                WorkspacePaths.isSame(sessionCatalog.ownedDirectory(sessionId), directory)
        }.exceptionally { failure ->
            if (!project.isDisposed) notify("Could not open notification chat: ${failure.cause?.message ?: failure.message}", NotificationType.WARNING)
            null
        }
    }

    /** The retained link of a chat that moved out of this project, including for its subagents. */
    private fun movedTo(id: String): SessionTransfers.OriginLink? {
        val origin = project.basePath ?: return null
        val directory = server.transport.observedSessionDirectory(id)
        if (directory != null && WorkspacePaths.isSame(directory, origin)) return null
        // A move recorded for an ancestor in a different directory doesn't own this chat.
        return transfers.findOriginLink(origin, sessionGrants.lineage(id))
            ?.takeIf { directory == null || WorkspacePaths.isSame(directory, it.directory) }
    }

    private val sessionRules = SessionRules(
        apiVersion = { server.transport.apiVersion },
        isBusy = { it in busySessions },
        isHidden = ::isHiddenOrRecycled,
        serverApprovals = { server.transport.savedPermissions.approvals(it) },
        notify = { message, warning -> notify(message, if (warning) NotificationType.WARNING else NotificationType.INFORMATION) },
        cancellable = ::requestSessionUpdate,
        request = ::requestSessionUpdate,
    )

    init {
        // Must precede every reader of the modes, so an unconfirmed one is never shown or used.
        store.permissionModeFallbacks = varro.store.PermissionModeFallbacks(varro.store.JsonJournal(java.nio.file.Path.of(
            com.intellij.openapi.application.PathManager.getConfigPath(), "varro", project.locationHash, "permission-mode-fallbacks.json")))
    }

    private val selections = SessionSelections(store, rules = sessionRules,
        modeUnconfirmed = { modeRecovery.failed() },
        publishAgent = { id, agent, selectionId ->
            broadcast("session-plan-state/update", Json.obj("sessionId" to id).apply {
                agent?.let { addProperty("agent", it) }
                selectionId?.let { addProperty("selectionId", it) }
            })
        },
        acknowledgeModel = { id, selectionId ->
            broadcast("session-models/sync", Json.obj(
                "models" to store.sessionSelectedModels,
                "acknowledgement" to Json.obj("sessionId" to id, "selectionId" to selectionId),
            ))
        },
        request = ::requestSessionUpdate,
    )

    private val modeRecovery: PermissionModeRecovery = PermissionModeRecovery(
        pending = { store.permissionModeFallbacks.pending() },
        isReady = { !project.isDisposed && lastStatus.get() is ServerStatus.Running },
        recover = { id -> selections.recoverMode(id, selectionDirectory(id)) },
        schedule = { delay, task -> if (!project.isDisposed) auxiliaryExecutor.schedule(task, delay, TimeUnit.MILLISECONDS) },
    )

    /** Every view learns which chats show `default` only until their rules are confirmed. */
    private fun permissionModesPayload(): JsonObject = Json.obj("modes" to store.sessionPermissionModes).apply {
        store.permissionModeFallbacks.pending().takeIf { it.isNotEmpty() }?.let { add("recoveringSessionIds", Json.toElement(it.toList())) }
    }

    private val missingDirectories = MissingDirectories()
    private val creations = SessionCreations()
    private val externalModes = ExternalPermissionModes(
        setting = settings::externalPermissionMode,
        inherited = ::currentChatPermissionMode,
        known = { store.sessionPermissionModes.str(it) },
        owner = { permissionOwner?.let { listOf(it, permissionLease, server.requestGeneration(), server.url()) } },
        isHidden = ::isHiddenOrRecycled,
        creations = creations,
        executor = com.intellij.util.concurrency.AppExecutorUtil.getAppExecutorService(),
        install = { id, mode, directory, verify -> selections.installExternalMode(id, mode, directory, verify) },
    )

    /** The open chat's mode, or the default for new chats without one. */
    private fun currentChatPermissionMode(): String {
        val view = focusedHost?.takeIf { it.isReady && it.component.isShowing } ?: permissionOwner
        val active = view?.let(openChats::get) ?: return settings.permissionMode()
        for (id in sessionGrants.lineage(active)) {
            // A mode that is being changed is not confirmed yet.
            if (sessionRules.locks.isBusy(id)) return "default"
            store.sessionPermissionModes.str(id)?.let { return it }
        }
        return "default"
    }

    private fun requestSessionUpdate(method: String, path: String, body: JsonElement?, directory: String?): JsonElement? =
        requestSessionUpdate(method, path, body, directory) { false }

    private fun requestSessionUpdate(method: String, path: String, body: JsonElement?, directory: String?, isCancelled: () -> Boolean): JsonElement? {
        if (method != "GET") path.substringAfter("/session/", "").substringBefore('/').takeIf { it.isNotEmpty() }?.let(transfers::checkWritable)
        return server.transport.request(method, path, body,
            varro.server.RequestOptions(directory = directory, isCancelled = { project.isDisposed || isCancelled() })).data
    }

    private fun selectionDirectory(sessionId: String): String? =
        server.transport.observedSessionDirectories()[sessionId] ?: project.basePath

    private val hostServices: OpenCodeHostServices = OpenCodeHostServices(project, server, editor, settings, sessionRules,
        workspaceRoots = ::transferRoots, authorizeSessionDirectory = ::authorizedTransferDirectory) { update ->
        acceptPinnedProviderUpdate(update)
        broadcast("provider-limit/updated", update)
    }
    private val pinnedProviderLimits: PinnedProviderLimits = PinnedProviderLimits(
        catalog = { directory -> server.transport.request("GET", "/config/providers", options = varro.server.RequestOptions(directory = directory)).data },
        quota = hostServices::pinnedProviderLimit,
    )

    internal fun isOpenAIPro(directory: String?): Boolean = hostServices.isOpenAIPro(directory)

    private fun acceptPinnedProviderUpdate(update: JsonObject): Unit = pinnedProviderLimits.acceptUpdate(update)

    /** Called on the EDT by status widgets, including widgets in detached IDE windows. */
    internal fun pinnedProviderLimitsDisplay(): PinnedProviderLimits.Display = pinnedProviderLimits.tick(
        (lastStatus.get() as? ServerStatus.Running)?.let { "${it.url}:${server.requestGeneration()}" },
        project.guessProjectDir()?.path ?: project.basePath, modelStore.modelPreferences,
        panels.filter { it.isReady && it.component.isShowing }.mapNotNull { chatProviders[it] }.toSet(),
        settings.providerLimitsStatusBarDisplay,
    )
    private val dailyUsage = DailyUsage({ now, checkCancelled ->
        UsageReport { _, _ -> error("Today's usage is read from the local database only") }.today(now, checkCancelled)
    })

    /** Called on the EDT by status widgets. An external server is told apart from a local one only once it runs. */
    internal fun dailyUsageDisplay(): DailyUsage.Display = dailyUsage.tick(
        settings.usageReportsShowTodayInStatusBar && lastStatus.get() is ServerStatus.Running && !server.isAttachOnly())
    private val ralphJournal = varro.store.JsonJournal(java.nio.file.Path.of(
        com.intellij.openapi.application.PathManager.getConfigPath(), "varro", project.locationHash, "ralph.json",
    ))
    private val ralph = RalphRunner(
        initial = ralphJournal.read(store.ralphRuns), workspace = project.basePath.orEmpty(),
        persist = { runs -> ralphJournal.write(runs); store.ralphRuns = runs },
        publish = { state -> broadcast("ralph/state", state) },
        request = { method, path, body, directory ->
            server.transport.request(method, path, body, varro.server.RequestOptions(directory = directory)).data
        },
        readPlan = { path, directory ->
            val target = java.nio.file.Path.of(directory).resolve(path).normalize()
            require(java.nio.file.Files.size(target) <= 2 * 1024 * 1024) { "Plan document is too large" }
            java.nio.file.Files.readString(target)
        },
        onChildCreated = { child, mode ->
            selections.updateMode(child, Json.obj("mode" to mode, "preconfigured" to true), selectionDirectory(child))
        },
        prepareTurn = { child, directory, send -> sessionRules.prepareTurn(child, directory, send) },
        turnNotSent = { child, send -> sessionRules.turnNotSent(child, send) },
        onStarted = { id, at -> saveContinuations { continuations.prompted(id, null, at) } },
        postPrompt = { path, body, directory, check ->
            server.transport.request("POST", path, body, varro.server.RequestOptions(directory = directory, beforePrompt = check))
        },
    )

    private val promptCacheObserver = PromptCacheObserver(sharedPromptCacheLearner, readOpenCodeWarming = {
        if (server.transport.apiVersion != 2 || lastStatus.get() !is ServerStatus.Running) null
        else server.transport.request("GET", "/config").data.asObjectOrNull()?.let { config ->
            config.obj("warming") != null || config.bool("warming") == true
        }
    }, post = { broadcast("promptCache/learned", it) })

    private val auxiliaryExecutor = java.util.concurrent.Executors.newScheduledThreadPool(3) { runnable ->
        Thread(runnable, "varro-schedules").apply { isDaemon = true }
    }
    private val quotaJournal = varro.store.JsonJournal(java.nio.file.Path.of(
        com.intellij.openapi.application.PathManager.getConfigPath(), "varro", project.locationHash, "quota-continuations.json"))
    private val continuationWorker = java.util.concurrent.Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "varro-continuations").apply { isDaemon = true }
    }
    private val pendingHolds = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private fun openContinuationRoots() = transferRoots().mapNotNull(WorkspacePaths::normalizeIdentity).toSet()
    private val continuationRoots = AtomicReference(openContinuationRoots())
    private val continuations: ContinuationPool = ContinuationPool(varro.store.SharedSessionMarks.defaultDirectory(),
        onHeld = ::holdStoppedSessions, onScheduled = ::scheduledChanged, onStopped = ::stopSchedule)
    private val projectProxyDelegate: Lazy<RestProxy> = lazy {
        RestProxy(project, server, store, context, hostServices, marks, {}, selections = selections,
            transfers = transfers, grants = sessionGrants, catalog = sessionCatalog, continuations = continuations,
            titleFallback = titleFallback, setupGuides = setupGuides, promptAdmissions = promptAdmissions,
            missingDirectories = missingDirectories, creations = creations)
    }
    private val quotaContinuations: QuotaContinuations = QuotaContinuations(
        pool = continuations,
        owns = { directory -> WorkspacePaths.normalizeIdentity(directory) in continuationRoots.get() },
        connected = { (lastStatus.get() as? ServerStatus.Running)?.eventStream == varro.server.EventStreamState.HEALTHY },
        prepare = { entry, cancelled -> projectProxyDelegate.value.prepareQuotaContinuation(entry, cancelled) },
        changed = { broadcast("quota-continuations/sync", it) },
        report = { notify("Scheduled Continue: $it", NotificationType.WARNING) },
        executor = auxiliaryExecutor,
    )
    private fun scheduledChanged() { quotaContinuations.poolChanged() }
    private fun stopSchedule(id: String) { quotaContinuations.stopSession(id) }

    private fun holdStoppedSessions(stops: Map<String, Long>) {
        if (project.isDisposed || stops.isEmpty()) return
        runCatching { if (queue.pauseSessions(stops)) syncQueue() }
            .onFailure { log.warn("Could not save paused prompts", it) }
        runCatching { ralph.stopRunsOf(stops.keys) }.onFailure { log.warn("Could not stop Ralph", it) }
    }

    private fun saveContinuations(change: () -> Unit) = CompletableFuture.runAsync({
        runCatching(change).onFailure { log.warn("Could not update automatic continuations", it) }
    }, continuationWorker)

    private fun stopContinuations(id: String, hold: Boolean, at: Long): CompletableFuture<Void> {
        val saved = saveContinuations(continuations.beginStop(id, hold, at))
        quotaContinuations.stopSession(id)
        if (hold) {
            pendingHolds[id] = at
            updateMarks {
                try { if (pendingHolds[id] == at) holdStoppedSessions(mapOf(id to at)) }
                finally { pendingHolds.remove(id, at) }
            }
        }
        return saved
    }

    private fun promptAdmitted(id: String, message: String?, at: Long) {
        quotaContinuations.suppress(id)
        saveContinuations {
            continuations.prompted(id, message, at)
            quotaContinuations.cancelSession(id)
        }
    }

    private fun updateContinuations(event: varro.server.ParsedServerEvent) {
        val info = event.properties.obj("info")
        when (event.type) {
            "session.deleted" -> {
                val id = info.str("id") ?: event.properties.str("sessionID") ?: return
                quotaContinuations.stopSession(id)
                saveContinuations { continuations.forget(id) }
            }
            "session.status" -> if (event.properties.obj("status").str("type") in setOf("busy", "retry")) {
                val id = event.properties.str("sessionID") ?: return
                if (continuations.scheduled(id) != null) {
                    quotaContinuations.suppress(id)
                    saveContinuations { quotaContinuations.cancelSession(id) }
                }
            }
            "message.updated", "session.next.prompt.admitted" ->
                ContinuationPool.personPrompt(event.type, event.properties, ::promptAdmitted)
        }
    }
    private var schedulesDialog: SchedulesDialog? = null
    @Volatile private var inspector: ContextInspectorDialog? = null

    private fun openContextInspector(inspection: ContextInspection) {
        ApplicationManager.getApplication().invokeLater {
            if (!project.isDisposed && inspection.current()) {
                inspector?.close(0)
                val dialog = ContextInspectorDialog(project, inspection)
                inspector = dialog
                Disposer.register(dialog.disposable, Disposable { if (inspector === dialog) inspector = null })
                dialog.show()
            }
        }
    }

    private fun closeInspector() {
        inspector?.let { dialog -> ApplicationManager.getApplication().invokeLater { if (!dialog.isDisposed) dialog.close(0) } }
    }
    private val schedules = Schedules(server.transport::request, { lastStatus.get() is ServerStatus.Running },
        { server.transport.apiVersion }, { server.requestGeneration() to server.url() },
        { panels.any { it.isReady && it.component.isShowing } }, auxiliaryExecutor, ::schedulesChanged)
    private val outdatedServices = OutdatedServices(project, server, settings, auxiliaryExecutor, ::showAbout)

    private fun schedulesChanged(snapshot: Schedules.Snapshot) {
        schedulesDialog?.update(snapshot)
        panels.filter { it.isReady }.forEach { host ->
            val directory = routes[host.viewId]?.str("directory") ?: project.basePath
            host.post("schedules/summary", schedules.summary(listOfNotNull(directory)))
        }
    }

    fun openSchedules() = ApplicationManager.getApplication().invokeLater {
        if (!project.isDisposed) {
            val existing = schedulesDialog?.takeUnless { it.isDisposed }
            if (existing != null) existing.toFront()
            else SchedulesDialog(project, schedules, project.basePath) { id, directory ->
                openSession(id, directory).exceptionally { notify(it.cause?.message ?: "Could not open session", NotificationType.WARNING); null }
            }.also { schedulesDialog = it; it.show() }
        }
    }

    fun stopOutdatedService() { outdatedServices.stopFromUser() }

    init {
        server.transport.setStopCheck { id -> !project.isDisposed && continuations.sync() && continuations.stopped(id) }
        server.transport.onSessionObserved = { session, order ->
            setupGuides.observe(server.url(), session)
            sessionGrants.observe(session)
            sessionCatalog.observe(session)
            session.text("id")?.let { store.observeArchived(it, session.obj("time").long("archived") != null, order) }
            if (InternalHelperSessions.isHidden(session)) {
                session.text("id")?.let(store::hideSession)
            } else {
                transfers.observe(session)
                selections.observe(session, order)
                notifications.observeSession(session, order)
            }
        }
        server.transport.onRequestSucceeded = notifications::requestSucceeded
        Disposer.register(this, notifications)
        val unregisterCatalog = CatalogOwners.shared.register(sessionCatalog)
        Disposer.register(this, Disposable { unregisterCatalog() })
        store.migrateBrowserSessionSelections()
        server.hasHostWork = { ralph.isActive() || queue.hasPending() || queue.messages().size() > 0 }
        store.queuedMessages = queue.messages()
        var migrated = false
        continuationWorker.scheduleWithFixedDelay({
            runCatching {
                continuations.refresh()
                if (!migrated) {
                    continuations.migrate(quotaJournal)
                    migrated = true
                }
            }.onFailure { log.warn("Could not refresh automatic continuations", it) }
        }, 0, 2, TimeUnit.SECONDS)
        val removeSelectionListener = store.addSelectionListener { selection ->
            when (selection) {
                VarroStore.SessionSelection.PERMISSION_MODE ->
                    broadcast("permission-modes/sync", permissionModesPayload())
                VarroStore.SessionSelection.MODEL ->
                    broadcast("session-models/sync", Json.obj("models" to store.sessionSelectedModels))
            }
        }
        Disposer.register(this, Disposable { removeSelectionListener() })
        // Any window of any Varro host can change these, so views never rely on their own response alone.
        val removeMarksListener = marks.addListener { kind, _ ->
            when (kind) {
                varro.store.SharedSessionMarks.Kind.PINS -> broadcast("pinned-sessions/sync", Json.obj("sessionIds" to pinnedSessionIds()))
                varro.store.SharedSessionMarks.Kind.TODOS -> broadcast("todo-sessions/sync", Json.obj("sessionIds" to todoSessionIds()))
                varro.store.SharedSessionMarks.Kind.TRASH -> {
                    store.forgetUnreadCompletions(marks.trash().flatMap { entry ->
                        entry.arr("sessions")?.mapNotNull { it.asObjectOrNull().text("id") }.orEmpty()
                    })
                    historyChanged(false)
                }
            }
        }
        Disposer.register(this, Disposable { removeMarksListener() })
        updateMarks { store.migrateMarks(marks::import) }
        // Reads in any project window clear the same chat's unread marker here.
        ApplicationManager.getApplication().messageBus.connect(this)
            .subscribe(varro.store.SessionReadStore.TOPIC, varro.store.SessionReadStore.Listener { changes ->
                broadcast("session-read-state/sync", Json.obj("state" to varro.store.SessionReadStore.toJson(changes)))
            })
        ApplicationManager.getApplication().messageBus.connect(this)
            .subscribe(VarroModelStore.TOPIC, VarroModelStore.Listener {
                broadcast("model-preferences/sync", modelStore.modelPreferences)
            })
        if (modelStore.migrate(store.legacyModelPreferences)) broadcastModelPreferences()
        store.legacyModelPreferences = JsonObject()
        varro.settings.OpenJetSharedSettings.getInstance()
        store.editorRoutes.entrySet().forEach { (id, route) -> route.asObjectOrNull()?.let { routes[id] = it } }
        interruptedSessionIds.set(store.interruptedSessionIds)
        Disposer.register(this, server)
        Disposer.register(this, context)

        project.messageBus.connect(this).subscribe(com.intellij.openapi.fileEditor.FileEditorManagerListener.FILE_EDITOR_MANAGER,
            object : com.intellij.openapi.fileEditor.FileEditorManagerListener {
                override fun selectionChanged(event: com.intellij.openapi.fileEditor.FileEditorManagerEvent) = refreshActiveEditor()
            })

        // Every callback into this service is wired here, after all properties
        // exist. Passing these to a collaborator's constructor instead would let
        // it fire while this object was still half-built.
        context.addListener { snapshot ->
            broadcast("context/update", snapshot)
            val roots = openContinuationRoots()
            if (continuationRoots.getAndSet(roots) != roots) auxiliaryExecutor.execute { scheduledChanged() }
        }

        server.onStatus { status ->
            val previous = lastStatus.getAndSet(status)
            if (status !is ServerStatus.Running || previous is ServerStatus.Running && previous.url != status.url) closeInspector()
            if (previous::class != status::class ||
                (previous is ServerStatus.Running && status is ServerStatus.Running && previous.url != status.url) ||
                (previous is ServerStatus.Error && status is ServerStatus.Error && previous.message != status.message)
            ) {
                pinnedProviderLimits.invalidate()
                hostServices.clearProviderQuotaCache()
            }
            broadcast("server/status", status.toJson())
            notifications.statusChanged()
            auxiliaryExecutor.execute { quotaContinuations.wake() }
            if (previous::class != status::class ||
                (previous is ServerStatus.Running && status is ServerStatus.Running &&
                    (previous.url != status.url || previous.apiVersion != status.apiVersion))) schedules.statusChanged()
            reportStatusFailure(status)
            if (status is ServerStatus.Running && previous !is ServerStatus.Running) {
                outdatedServices.running()
                modeRecovery.connected()
                ApplicationManager.getApplication().executeOnPooledThread {
                    queue.recover(::readQueuedHistoryPage)
                    syncQueue()
                    runCatching {
                        continuations.refresh()
                        holdStoppedSessions(continuations.held())
                        if (!project.isDisposed) ralph.reattach()
                    }.onFailure { log.warn("Could not restore Ralph runs", it) }
                }
            }
        }

        server.onEvent { event -> forwardServerEvent(event) }

        // Worktrees removed outside OpenCode are reconciled when the user returns to this project.
        ApplicationManager.getApplication().messageBus.connect(this)
            .subscribe(com.intellij.openapi.application.ApplicationActivationListener.TOPIC,
                object : com.intellij.openapi.application.ApplicationActivationListener {
                    override fun applicationActivated(ideFrame: com.intellij.openapi.wm.IdeFrame) {
                        if (ideFrame.project === project) proxies.keys.toList().forEach(::refreshOpenProjectWorktrees)
                    }
                })

        ApplicationManager.getApplication().messageBus.connect(this)
            .subscribe(VarroSettings.TOPIC, VarroSettings.Listener {
                notifications.settingsChanged()
                pinnedProviderLimits.invalidate()
                hostServices.clearProviderQuotaCache()
                broadcastConfig()
                server.updateAskAgentEnabled(
                    onUpdated = { broadcast("providers/refresh") },
                    onFailure = { notify(it, NotificationType.ERROR) },
                )
            })
    }

    // --- Surfaces -------------------------------------------------------------

    /**
     * Creates a webview surface and registers it for broadcasts.
     *
     * The caller owns the returned host's lifetime and must register it with a
     * parent disposable - it wraps a native browser. It is deliberately *not*
     * parented to this service: a surface comes and goes as the user opens and
     * closes the tool window, while the service and its OpenCode session outlive
     * that.
     */
    fun createPanel(
        surface: WebviewHost.Surface,
        viewId: String = surface.id,
        route: JsonObject? = null,
    ): WebviewHost {
        context.refresh()
        route?.let { rememberRoute(viewId, it) }
        lateinit var host: WebviewHost
        host = WebviewHost(
            project = project,
            surface = surface,
            viewId = viewId,
            initialStateProvider = { buildInitialState(surface, viewId) },
            viewStateProvider = { store.viewState(viewId) },
            onMessage = { message, isOnScreen -> handleMessage(host, message, isOnScreen) },
            onReadinessChanged = { viewChanged(host) },
            draftImages = { key -> draftImages.list(viewId, key) },
        )
        proxies[host] = RestProxy(project, server, store, context, hostServices, marks, host::post, titleFallback = titleFallback, setupGuides = setupGuides,
            admitQueuedDispatch = { request -> queue.admit(viewId, request) },
            queuedDispatchCurrent = { session, item, lease ->
                host.isReady && !pendingHolds.containsKey(session) && queue.mayPost(viewId, session, item, lease)
            },
            completeQueuedDispatch = { request, success, rejected ->
                queue.complete(request, success, rejected)
                syncQueue()
                if (!success && !rejected) notify(
                    "Queued message delivery is uncertain. It has been paused to prevent duplicate work. Check session history before sending a replacement.",
                    NotificationType.WARNING,
                )
            },
            selections = selections,
            isPermissionAutomationLeaseCurrent = { lease -> isPermissionAutomationLeaseCurrent(host, lease) },
            transfers = transfers,
            grants = sessionGrants,
            catalog = sessionCatalog,
            openContextInspector = ::openContextInspector,
            continuations = continuations,
            onPromptAdmitted = ::promptAdmitted,
            onStopRequested = ::stopContinuations,
            historyChanged = ::historyChanged,
            folders = sessionFolders,
            promptAdmissions = promptAdmissions,
            missingDirectories = missingDirectories,
            creations = creations,
        )
        panels.add(host)
        Disposer.register(host) {
            panels.remove(host)
            chatProviders.remove(host)
            commandHistory.remove(host)
            openChats.remove(host)
            focusWhenMounted.remove(viewId)
            dictationIntegration.closed(dictationViewId(host))
            connectionNotices.documentGone(host)
            postConnectionNotices()
            proxies.remove(host)?.dispose()
            if (focusedHost === host) focusedHost = null
            queue.detach(viewId)
            embeddedReads.remove(viewId)
            reconcilePermissionOwner()
            broadcastEditorTabs()
        }
        reconcilePermissionOwner()
        broadcastEditorTabs()
        host.reload()
        return host
    }

    /** A view became ready, reloaded, or was shown or hidden. */
    private fun viewChanged(host: WebviewHost) {
        if (!host.isReady) connectionNotices.documentGone(host)
        // Nobody can see or stop a recording in a hidden or reloading view.
        if (!host.isReady || !host.component.isShowing) dictationIntegration.release(dictationViewId(host))
        reconcilePermissionOwner()
        postConnectionNotices()
        // Only a visible editor chat counts as on screen.
        if (host.surface == WebviewHost.Surface.EDITOR) broadcastEditorTabs()
    }

    /** While the tool window can display notices it shows connection trouble for every view. */
    private fun postConnectionNotices() = connectionNotices.publish(
        panels.filter { it.isReady && it.component.isShowing }
            .map { ConnectionNotices.OnScreen(it, it.surface == WebviewHost.Surface.SIDEBAR) },
    ) { host, payload -> host.post("connection-notices/update", payload) }

    private fun refreshOpenProjectWorktrees(host: WebviewHost) {
        val proxy = proxies[host] ?: return
        ApplicationManager.getApplication().executeOnPooledThread {
            if (!project.isDisposed) proxy.refreshOpenProjectWorktrees()
        }
    }

    /** Marks this project could not move to the shared files yet are still shown. */
    private fun pinnedSessionIds(): List<String> = (marks.pins() + store.legacyPinnedSessionIds).distinct()
    private fun todoSessionIds(): List<String> = (marks.todos() + store.legacyTodoSessions.keys).distinct()

    /** Shared marks wait for a file lock, which must not hold up the EDT or the event stream. */
    private fun updateMarks(change: () -> Unit) = ApplicationManager.getApplication().executeOnPooledThread {
        runCatching(change).onFailure { log.warn("Could not update shared session marks", it) }
    }

    private fun historyChanged(scopeChanged: Boolean) {
        proxies.values.forEach { it.history.clear(scopeChanged) }
        broadcast("session/catalog-invalidated")
    }

    private fun broadcast(type: String, payload: Any? = Unit) =
        broadcastEnvelope(Json.message(type, payload))

    private fun broadcastEnvelope(message: JsonElement) {
        if (panels.isEmpty()) return
        val encoded = WebviewMessage.encode(message)
        panels.forEach { it.postEncoded(encoded) }
    }

    private fun syncQueue() {
        store.queuedMessages = queue.messages()
        broadcastQueue()
    }

    private fun broadcastQueue() = panels.forEach { it.post("queued-messages/sync", queue.snapshot(it.viewId)) }

    private fun readQueuedHistoryPage(sessionId: String, cursor: String?): varro.server.OpenCodeResponse {
        val path = "/session/${java.net.URLEncoder.encode(sessionId, Charsets.UTF_8)}/message?limit=200" +
            (cursor?.let { "&before=${java.net.URLEncoder.encode(it, Charsets.UTF_8)}" } ?: "")
        return server.transport.request("GET", path, options = varro.server.RequestOptions(
            captureNextCursor = true, directory = server.transport.observedSessionDirectories()[sessionId],
        ))
    }

    /** A read in another window may have landed since this view's page was generated. */
    private fun syncNewerReads(host: WebviewHost) {
        val embedded = embeddedReads.remove(host.viewId).orEmpty()
        val newer = sessionReads.list().filter { (id, seenAt) -> seenAt > (embedded[id] ?: -1) }
        if (newer.isNotEmpty()) host.post("session-read-state/sync", Json.obj("state" to varro.store.SessionReadStore.toJson(newer)))
    }

    private fun broadcastModelPreferences() {
        ApplicationManager.getApplication().messageBus.syncPublisher(VarroModelStore.TOPIC).preferencesChanged()
    }

    // --- Startup --------------------------------------------------------------

    private val titleFallback by lazy {
        SessionTitleFallback(server.transport::request, { server.transport.apiVersion }, { settings.chatAutoRenameUntitledSessions }, store::hideSession,
            hostServices::isOpenAIPro)
    }

    /**
     * Starts OpenCode if it is not already running. Called when a surface first
     * signals `ready`, which keeps IDE startup free of any OpenCode work.
     * [askAgain] lets an action the user just took ask about a refused server again.
     */
    fun ensureServerStarted(askAgain: Boolean = false) {
        if (!started.compareAndSet(false, true)) {
            // Already started once; a later call still nudges a stopped server, which
            // is what the webview's retry button relies on.
            if (lastStatus.get() !is ServerStatus.Running) server.ensureStarted(askAgain)
            return
        }
        server.ensureStarted(askAgain)
    }

    /** Connects for an action the user just took. */
    fun awaitServer(checkCancelled: () -> Unit) {
        ensureServerStarted(askAgain = true)
        server.awaitStartup(checkCancelled)
        check(server.currentStatus() is ServerStatus.Running) { "OpenCode is not running" }
    }

    // --- Initial state --------------------------------------------------------

    /**
     * The boot snapshot inlined into the page. Mirrors upstream's
     * `InitialWebviewState` so the webview can render its first frame without a
     * round trip.
     */
    private fun buildInitialState(surface: WebviewHost.Surface, viewId: String): JsonObject {
        val theme = ThemeBridge.current()
        return JsonObject().apply {
            addProperty("theme", theme.kind.id)
            add("serverStatus", lastStatus.get().toJson())
            add("editorContext", context.context)
            add("terminalSelection", terminal.currentSelection())
            add("droppedFiles", JsonArray())
            addProperty("emptyStateLogoUri", WebviewAssets.EMPTY_STATE_LOGO_URL)
            addProperty("remoteExtensionHost", IdeHostEnvironment.current.isRemoteHost())
            addProperty("supportsDetachedEditors", ChatEditorCompatibility.supportsDetachedEditors())
            add("hostCapabilities", Json.obj("terminals" to TerminalService.isAvailable()))
            add("browserStorage", store.browserStorage())
            add("sessionReadState", varro.store.SessionReadStore.toJson(sessionReads.list().also { embeddedReads[viewId] = it }))

            add(
                "webviewContext",
                Json.obj(
                    "viewId" to viewId,
                    "surface" to surface.id,
                    "initialRoute" to (routes[viewId] ?: Json.obj("type" to "new-session")),
                ),
            )

            // Configuration mirrored from settings.
            addProperty("showFileDiffs", settings.chatShowFileDiffs)
            addChatContextConfig(settings)
            addProperty("expandThinking", settings.chatExpandThinking)
            addProperty("groupActiveEdits", settings.chatGroupActiveEdits)
            addProperty("answerScrollGestures", settings.chatAnswerScrollGestures)
            addProperty("autoHideScrollbar", settings.chatAutoHideScrollbar)
            addProperty("showChangedFiles", settings.chatShowChangedFiles)
            addProperty("showAutoApproveDots", settings.permissionsShowAutoApproveDots)
            addProperty("busySendMode", settings.chatBusySendMode)
            addProperty("draftScope", settings.chatDraftScope)
            addProperty("remoteImages", settings.remoteImageMode())
            addProperty("promptCompletionModel", settings.chatPromptCompletionModel)
            addProperty("followupsEnabled", settings.chatFollowupsEnabled)
            addProperty("shellTitlesEnabled", settings.chatShellTitlesEnabled)
            addProperty("followupModel", settings.chatFollowupModel.trim())
            addProperty("promptCacheWarningTokens", settings.promptCacheWarningTokens())
            addProperty("desktopSessionPaneSide", settings.sessionPaneSide())
            addProperty("defaultPermissionMode", settings.permissionMode())
            addProperty("chatMaxWidth", settings.maxWidth())
            addProperty("composerMaxWidth", settings.inputMaxWidth())
            add("permissionAutomation", Json.obj("owner" to (permissionOwner?.viewId == viewId), "lease" to permissionLease))
            addProperty("chatFontSize", resolvedChatFontSize())
            addProperty("chatEditorFontSize", resolvedEditorFontSize())
            addProperty("chatFontFamily", settings.chatFontFamily)

            // Persisted state the webview treats as authoritative.
            add("sessionPermissionModes", store.sessionPermissionModes)
            add("permissionModeRecoverySessionIds", Json.toElement(store.permissionModeFallbacks.pending().toList()))
            add("sessionSelectedModels", store.sessionSelectedModels)
            add("sessionPlanState", store.sessionPlanState)
            add("modelPreferences", modelStore.modelPreferences)
            add("pinnedSessionIds", Json.array(pinnedSessionIds()))
            add("todoSessionIds", Json.array(todoSessionIds()))
            add("queuedMessages", store.queuedMessages)
            add("recycleBinEntries", store.recycleBin)
            add("interruptedSessionIds", Json.array(interruptedSessionIds.get()))

            val tabs = editorTabsState()
            add("editorTabsOpen", tabs.get("open"))
            add("editorSessionIds", tabs.get("sessionIds"))
            add("openEditorSessionIds", tabs.get("openSessionIds"))
            tabs.get("activeSessionId")?.let { add("activeEditorSessionId", it) }
        }
    }

    private fun resolvedChatFontSize(): Int =
        settings.chatFontSize.takeIf { it in 6..100 } ?: ThemeBridge.uiFontSize()

    private fun resolvedEditorFontSize(): Int =
        settings.chatEditorFontSize.takeIf { it in 6..100 } ?: ThemeBridge.editorFontSize()

    private fun broadcastConfig() {
        broadcast(
            "config/update",
            Json.obj(
                "showFileDiffs" to settings.chatShowFileDiffs,
                "expandThinking" to settings.chatExpandThinking,
                "groupActiveEdits" to settings.chatGroupActiveEdits,
                "answerScrollGestures" to settings.chatAnswerScrollGestures,
                "autoHideScrollbar" to settings.chatAutoHideScrollbar,
                "showChangedFiles" to settings.chatShowChangedFiles,
                "showAutoApproveDots" to settings.permissionsShowAutoApproveDots,
                "busySendMode" to settings.chatBusySendMode,
                "draftScope" to settings.chatDraftScope,
                "remoteImages" to settings.remoteImageMode(),
                "promptCompletionModel" to settings.chatPromptCompletionModel,
                "followupsEnabled" to settings.chatFollowupsEnabled,
                "shellTitlesEnabled" to settings.chatShellTitlesEnabled,
                "followupModel" to settings.chatFollowupModel.trim(),
                "promptCacheWarningTokens" to settings.promptCacheWarningTokens(),
                "desktopSessionPaneSide" to settings.sessionPaneSide(),
                "defaultPermissionMode" to settings.permissionMode(),
                "chatMaxWidth" to settings.maxWidth(),
                "composerMaxWidth" to settings.inputMaxWidth(),
                "chatFontSize" to resolvedChatFontSize(),
                "chatEditorFontSize" to resolvedEditorFontSize(),
                "chatFontFamily" to settings.chatFontFamily,
            ).apply { addChatContextConfig(settings) },
        )
    }

    // --- Server events --------------------------------------------------------

    /**
     * Forwards an OpenCode event to the surfaces.
     *
     * Upstream routes detailed events only to the endpoint owning their execution
     * directory and projects safe lifecycle summaries elsewhere. A JetBrains
     * project is a single workspace, so an event is forwarded when it belongs to
     * one of this project's roots or carries no directory at all. An event from
     * another directory is forwarded only for a conversation this project retains
     * there, or a subagent inheriting its grant ([SessionGrants]); everything else
     * belongs to another window.
     */
    private fun forwardServerEvent(event: JsonElement) {
        val parsed = ServerEvents.parse(event) ?: return
        if (!parsed.sequenceOnly) inspector?.event(parsed)
        dailyUsage.event(parsed)
        val info = parsed.properties.obj("info")
        if (info != null && InternalHelperSessions.isHidden(info)) {
            info.text("id")?.let(store::hideSession)
        }
        val eventSessionId = parsed.properties.text("sessionID") ?: info.text("id") ?: parsed.properties.obj("part").text("sessionID")
        if (eventSessionId in store.hiddenSessionIds) {
            if (parsed.type == "session.deleted") store.forgetHiddenSession(eventSessionId!!)
            return
        }
        clearMarksForEvent(parsed)
        if (parsed.type in setOf("catalog.updated", "global.disposed", "integration.updated", "integration.connection.updated")) {
            pinnedProviderLimits.invalidate()
            hostServices.clearProviderQuotaCache()
        }
        if (parsed.type == "session.next.moved") {
            val id = parsed.properties.text("sessionID") ?: return
            val directory = parsed.properties.obj("location").text("directory") ?: return
            ApplicationManager.getApplication().executeOnPooledThread {
                runCatching {
                    if (transfers.owns(id, parsed.workspaceDirectory) && !project.isDisposed) {
                        parsed.seq?.let { seq ->
                            broadcast("server/event", Json.obj("type" to "session.next.moved", "seq" to seq,
                                "sequenceOnly" to true, "properties" to Json.obj("sessionID" to id)))
                        }
                        transfers.moved(id, directory, parsed.workspaceDirectory)
                    }
                }.onFailure { log.warn("Could not follow transferred conversation", it) }
            }
            return
        }
        // Reload only lists that showed this project's worktree labels.
        if (parsed.type == "worktree.updated") parsed.properties.text("projectID")?.let { projectID ->
            proxies.forEach { (host, proxy) -> if (proxy.history.worktreesUpdated(projectID)) host.post("session/catalog-invalidated") }
        }
        // A new checkout can populate an option before this window is allowed to receive its events.
        if (parsed.type == "session.created") {
            val info = parsed.properties.obj("info")
            val directory = info.text("directory")
            if (directory != null && info.text("parentID") == null) proxies.forEach { (host, proxy) ->
                if (proxy.history.created(directory, info.text("projectID"))) host.post("session/history-options-invalidated")
            }
        }
        // Another IDE window owns other directories unless this project retains the conversation
        // or its catalog owns the session; forwarding others would list sessions it cannot act on.
        if ((project.guessProjectDir()?.path ?: project.basePath) == null) eventRouter.deliverOwned(parsed)
        else eventRouting.route(parsed, parsed.type, parsed.properties, parsed.workspaceDirectory, eventSessionId)
    }

    /** Delivers a routed event. [GrantedEventRouter] serializes calls. */
    private fun deliverServerEvent(parsed: varro.server.ParsedServerEvent) {
        if (project.isDisposed) return
        val info = parsed.properties.obj("info")
        updateContinuations(parsed)
        val eventDirectory = parsed.workspaceDirectory
        val projectDirectory = project.guessProjectDir()?.path ?: project.basePath
        val payload = JsonObject().apply {
            addProperty("type", parsed.type)
            parsed.id?.let { addProperty("id", it) }
            parsed.seq?.let { addProperty("seq", it) }
            parsed.workspaceDirectory?.let { addProperty("workspaceDirectory", it) }
            if (parsed.sequenceOnly) addProperty("sequenceOnly", true)
            parsed.sequenceStart?.let { addProperty("sequenceStart", it) }
            parsed.properties?.let { properties ->
                val part = properties.obj("part")
                add("properties", if (part != null && part.str("type") in setOf("file", "tool")) {
                    JsonObject().apply {
                        properties.entrySet().forEach { add(it.key, it.value) }
                        add("part", MessageContent.project(part, eventDirectory ?: projectDirectory))
                    }
                } else properties)
            }
        }
        if (parsed.type in setOf("session.created", "session.updated")) {
            (parsed.properties.obj("info") ?: parsed.properties)?.let(selections::observe)
        }
        if (parsed.type == "session.created" && !parsed.sequenceOnly && info != null)
            externalModes.created(info, info.text("directory") ?: eventDirectory)
        val sessionId = parsed.properties.str("sessionID")
        if (sessionId != null && parsed.type == "permission.asked") {
            val model = ralph.permissionModel(sessionId)
            val permissionId = parsed.properties.str("id")
            if (model != null && permissionId != null) ApplicationManager.getApplication().executeOnPooledThread {
                val result = hostServices.judgePermission(Json.obj("permission" to parsed.properties, "model" to model))
                if (result.str("decision") in setOf("allow", "reject") && ralph.permissionModel(sessionId) != null) runCatching {
                    server.transport.request("POST", "/permission/${java.net.URLEncoder.encode(permissionId, Charsets.UTF_8)}/reply",
                        Json.obj("reply" to if (result.str("decision") == "allow") "once" else "reject"))
                }.onFailure { log.info("Ralph permission reply failed", it) }
            }
        }
        if (sessionId != null) when (parsed.type) {
            "session.status" -> if (parsed.properties.obj("status").str("type") == "idle") busySessions.remove(sessionId) else {
                busySessions.add(sessionId)
                sessionRules.turnReported(sessionId)
            }
            "session.idle" -> busySessions.remove(sessionId)
            "session.error" -> {
                busySessions.remove(sessionId)
                sessionRules.turnFailed(sessionId, parsed.properties.obj("error"))
                ralph.sessionFailed(sessionId, parsed.properties.obj("error"))
            }
            "session.deleted" -> {
                busySessions.remove(sessionId)
                transfers.remove(sessionId)
            }
        }
        if (parsed.type == "server.connected") streamingToolContent.clear()
        if (parsed.type == "session.deleted") (info.text("id") ?: sessionId)?.let { id ->
            // After routing, so a deleted subagent's event still reaches the view that lists it.
            proxies.values.forEach { it.history.deleted(id) }
            sessionGrants.forget(id)
            store.forgetUnreadCompletions(listOf(id))
            store.forgetArchived(id)
            sessionCatalog.forget(id)
            selections.forget(id)
        }
        // The view reports nothing for a chat that was archived unread.
        parsed.archiveState?.let { (id, archived) -> store.setArchived(id, archived) }
        promptCacheObserver.handleServerEvent(parsed.type, parsed.properties)
        notifications.event(parsed)
        broadcast("server/event", streamingToolContent.project(payload))
    }

    /** A ToDo mark lasts until the next prompt reaches the session. A deleted session keeps no mark. */
    private fun clearMarksForEvent(event: varro.server.ParsedServerEvent) {
        val properties = event.properties
        when (event.type) {
            "session.deleted" -> (properties.obj("info").text("id") ?: properties.text("sessionID"))?.let { id ->
                updateMarks { marks.removeTodo(id) }
                updateMarks { marks.unpin(listOf(id)) }
            }
            "session.next.prompt.admitted" -> properties.text("sessionID")?.let { id ->
                val promptedAt = properties.long("timestamp") ?: System.currentTimeMillis()
                updateMarks { marks.clearTodoForPrompt(id, promptedAt) }
            }
            "message.updated" -> {
                val info = properties.obj("info")
                val sessionId = info.text("sessionID")
                val created = info.obj("time").long("created")
                if (info.str("role") == "user" && sessionId != null && created != null)
                    updateMarks { marks.clearTodoForPrompt(sessionId, created) }
            }
        }
    }

    /** Surfaces a startup failure as an IDE notification when no panel is visible. */
    private fun reportStatusFailure(status: ServerStatus) {
        if (status !is ServerStatus.Error) return
        if (isToolWindowVisible()) return
        val missing = status.detail?.kind == ServerErrorKind.CLI_MISSING
        if (missing && panels.any { it.component.isShowing }) return
        val notification = NotificationGroupManager.getInstance()
            .getNotificationGroup(NOTIFICATION_GROUP)
            .createNotification("Varro: OpenCode unavailable", status.message, NotificationType.WARNING)
        if (missing) {
            notification.addAction(com.intellij.notification.NotificationAction.createSimple("Set up OpenCode") { showToolWindow() })
            notification.addAction(com.intellij.notification.NotificationAction.createSimple("Install instructions") {
                openExternal("https://opencode.ai/v2/docs/")
            })
        }
        notification.notify(project)
    }

    /** Every project shares the integration, and view IDs such as "sidebar" repeat across projects. */
    private fun dictationViewId(host: WebviewHost) = "${project.locationHash}/${host.viewId}"

    private fun isToolWindowVisible(): Boolean = runCatching {
        ToolWindowManager.getInstance(project).getToolWindow(TOOL_WINDOW_ID)?.isVisible == true
    }.getOrDefault(false)

    // --- Message routing ------------------------------------------------------

    /**
     * Dispatches a webview message.
     *
     * Port of `src/extension/message-router.ts`. Every branch is best-effort: a
     * handler that throws logs and drops the message rather than tearing down the
     * channel, because the webview has no way to recover a dead bridge short of a
     * reload.
     */
    fun handleMessage(host: WebviewHost?, message: JsonObject, isOnScreen: () -> Boolean = { true }) {
        val type = message.str("type") ?: return
        // Another draft can be selected while a file is read or picked.
        val draft = host?.drafts?.current
        if (host != null && type in SLOW_MESSAGES) {
            host.runTask(latest = type == "files/search") { cancelled ->
                if (!project.isDisposed && !cancelled()) handleMessageNow(host, message, draft, cancelled)
            }
        } else handleMessageNow(host, message, draft, isOnScreen = isOnScreen)
    }

    private fun handleMessageNow(host: WebviewHost?, message: JsonObject, draft: DraftAttachments.Draft?,
        isCancelled: () -> Boolean = { false }, isOnScreen: () -> Boolean = { true }) {
        val type = message.str("type") ?: return
        val payload = message.obj("payload")

        try {
            when (type) {
                "starters/watch" -> host?.starters?.watch(payload) {
                    context.context.arr("workspaceFolders")?.mapNotNull { it.asObjectOrNull().text("path") }.orEmpty()
                }
                "dictation/request" -> {
                    val target = host ?: return
                    dictationIntegration.handleRequest(dictationViewId(target), payload, target::post, isOnScreen)
                }

                "ready" -> {
                    host?.markReady()
                    proxies[host]?.forgetPreparingPrompts()
                    host?.drafts?.markReady(settings.chatDraftScope == "perSession")
                    host?.post("permission-automation/update", permissionAutomation(host))
                    broadcast("server/status", lastStatus.get().toJson())
                    broadcast("context/update", context.context)
                    broadcastConfig()
                    broadcast("permission-modes/sync", permissionModesPayload())
                    broadcast("session-models/sync", Json.obj("models" to store.sessionSelectedModels))
                    broadcast(
                        "session-plan-state/sync",
                        Json.obj("state" to store.sessionPlanState, "agents" to store.sessionPlanAgents),
                    )
                    broadcast("model-preferences/sync", modelStore.modelPreferences)
                    host?.let(::syncNewerReads)
                    // Marks can change in another window between building the page and this.
                    host?.post("pinned-sessions/sync", Json.obj("sessionIds" to pinnedSessionIds()))
                    host?.post("todo-sessions/sync", Json.obj("sessionIds" to todoSessionIds()))
                    updateMarks { marks.refresh(); store.migrateMarks(marks::import) }
                    saveContinuations { continuations.refresh() }
                    broadcastQueue()
                    host?.post("quota-continuations/sync", quotaContinuations.list())
                    schedulesChanged(schedules.state)
                    schedules.refresh()
                    quotaContinuations.wake()
                    ensureServerStarted()
                    host?.let(::refreshOpenProjectWorktrees)
                }

                "api/request" -> payload?.let { request ->
                    val proxy = proxies[host] ?: return
                    proxy.submitRequest(request, com.intellij.util.concurrency.AppExecutorUtil.getAppExecutorService())
                }
                "session/send-pending" -> payload.text("messageID")?.let { id ->
                    proxies[host]?.trackPrompt(id, payload.bool("pending") == true, payload.text("previousMessageID"))
                }
                "api/cancel" -> payload?.let { proxies[host]?.cancelRequest(it) }

                "window-chat-theme/set-reversed" -> {
                    val reversed = payload?.get("reversed")?.takeIf {
                        it.isJsonPrimitive && it.asJsonPrimitive.isBoolean
                    }?.asBoolean ?: return
                    host?.setWindowChatThemeReversed(reversed)
                }

                "context/request" -> context.replay()

                // --- Files ------------------------------------------------------
                "files/pick" -> editor.pickFile()?.str("path")?.let { path ->
                    pickAttachments(listOf(path), host, draft)
                }
                "files/drop" -> {
                    pickAttachments(payload?.getAsJsonArray("paths")?.strings().orEmpty(), host, draft)
                }
                "files/drop-content" -> {
                    if (payload?.has("directory") == true) {
                        host?.drafts?.post("files/dropped", Json.array(listOf(attachments.storeDirectory(payload))), draft)
                    } else payload?.getAsJsonArray("files")?.take(20)?.forEach { file ->
                        host?.drafts?.post("files/dropped", Json.array(listOf(attachments.store(file.asJsonObject))), draft)
                    }
                }
                "composer/images-update" -> host?.let {
                    if (!draftImages.update(it.viewId, payload, draft?.key)) log.warn("Ignoring malformed draft images")
                }
                "pdfs/store", "images/store" -> payload?.let {
                    val file = attachments.store(it)
                    host?.drafts?.post(if (type == "pdfs/store") "pdfs/stored" else "images/stored",
                        Json.obj("id" to payload.str("id"), "contextFile" to file), draft)
                }

                "files/search" -> {
                    val requestId = payload.int("requestId") ?: return
                    val query = payload.str("query").orEmpty()
                    val limit = payload.int("limit") ?: 30
                    val files = editor.searchFiles(query, limit, isCancelled)
                    if (isCancelled()) return
                    val tables = project.getService(DatabaseContextSource::class.java)?.searchTables(query, limit.coerceIn(1, 100)) ?: JsonArray()
                    if (isCancelled()) return
                    host?.post(
                        "files/search-results",
                        Json.obj(
                            "requestId" to requestId,
                            "query" to query,
                            "files" to files,
                            "tables" to tables,
                        ),
                    )
                }

                "database/attach" -> {
                    val requestId = payload.str("requestId") ?: return
                    try {
                        val snapshot = payload.str("id")?.let { project.getService(DatabaseContextSource::class.java)?.captureTable(it) }
                            ?: error("This table is no longer available. Search for it again.")
                        val file = attachments.store(AttachmentStore.databaseContent(snapshot))
                        host?.post("database/attached", Json.obj("requestId" to requestId, "file" to file))
                    } catch (failure: Exception) {
                        host?.post("database/attached", Json.obj("requestId" to requestId, "error" to (failure.message ?: "Could not attach table")))
                    }
                }

                "file/read" -> payload.str("path")?.let { editor.readWorkspaceFile(it) }

                // --- Editor integration -----------------------------------------
                "vscode/open" -> {
                    val status = try {
                        val generation = server.requestGeneration()
                        val options = varro.server.RequestOptions(timeoutMs = 15_000, maxResponseBytes = 2 * 1024 * 1024,
                            cancellableBody = true, isCancelled = { isCancelled() || generation != server.requestGeneration() })
                        FileReferences.open(payload ?: error("Missing file request"), authorizeDirectory = { id, directory ->
                            require(id !in store.hiddenSessionIds) { "Session not found" }
                            val authorized = authorizedTransferDirectory(id, directory) || FileReferences.authorizeDirectory(id, directory, transferRoots(), store.sessionHistoryScope,
                                readSession = {
                                    server.transport.request("GET", "/session/${java.net.URLEncoder.encode(id, Charsets.UTF_8)}",
                                        options = options.copy(unscoped = true)).data.asObjectOrNull()
                                },
                                readProject = { root ->
                                    SessionCatalog.currentProject({ path, directory ->
                                        server.transport.request("GET", path, options = options.copy(directory = directory)).data }, root)
                                })
                            options.checkCancelled()
                            authorized
                        }, open = { path, line, endLine, kind, directory, fragment ->
                            editor.openPath(path, line, kind, endLine, directory, options.isCancelled,
                                exact = payload.bool("exact") == true, fragment = fragment,
                                workspaceDiff = payload.str("view") in setOf("workspace-diff", "diff"))
                        })
                    } catch (failure: Exception) {
                        log.warn("Failed to open file reference", failure)
                        "unavailable"
                    }
                    payload.int("requestId")?.let { requestId ->
                        host?.post(
                            "vscode/open-result",
                            Json.obj("requestId" to requestId, "status" to status),
                        )
                    }
                }

                "vscode/open-text" -> editor.openText(
                    content = payload.str("content").orEmpty(),
                    title = payload.str("title") ?: "Varro",
                    language = EditorIntegration.openTextLanguage(payload),
                    previewOnly = payload.str("view") == "markdown-preview",
                )

                "vscode/open-external" -> payload.str("url")?.let(::openExternal)

                "host/link-context-menu" -> payload?.let { host?.showLinkContextMenu(it) }

                "vscode/open-settings" -> openSettings()

                "vscode/show-output" -> showLog()
                "schedules/open" -> openSchedules()
                "quota-continuation/update" -> {
                    val update = QuotaContinuations.parse(payload) ?: return
                    val id = update.str("sessionId")!!
                    if (update.long("resetAt") != null) require(WorkspacePaths.isSame(update.str("directory"),
                        server.transport.observedSessionDirectories()[id] ?: project.basePath)) { "The session directory has changed." }
                    quotaContinuations.update(update)
                }

                "vscode/open-folder" -> if (payload == null) ApplicationManager.getApplication().invokeLater {
                    com.intellij.ide.actions.OpenFileAction.openFile(project.basePath ?: return@invokeLater, project)
                } else openSessionFolder(payload)

                "webview/reload" -> host?.reload()

                // --- Terminal ---------------------------------------------------
                "terminal/run" -> payload.str("command")?.let { command ->
                    if (!explainAttachOnly("Local OpenCode setup commands")) terminal.run(command, payload.str("title") ?: "OpenCode")
                }
                "terminal-selection/clear" -> host?.drafts?.post("terminal-selection/update", null, draft)

                // --- Server -----------------------------------------------------
                "server/setup" -> setupServer(payload.str("action"), isCancelled)
                "server/restart" -> restartServer(payload.bool("force") == true)
                "server/restart/check" -> restartCheck.check(payload.int("checkId") ?: 0)

                // --- Persisted state --------------------------------------------
                "permission-mode/update" -> payload.str("sessionId")?.let {
                    val mode = payload?.get("mode")
                    if (mode == null || mode.isJsonNull) {
                        store.updateSessionPermissionMode(it, null)
                        store.settlePermissionModeFallback(it)
                    } else selections.updateMode(it, Json.obj("mode" to mode, "preconfigured" to true), selectionDirectory(it))
                }

                "permission-modes/migrate" -> payload.obj("modes")?.let {
                    store.migrateSessionPermissionModes(it)
                }

                "session-model/update" -> payload.str("sessionId")?.let {
                    quotaContinuations.selectionChanged(it, payload.obj("model"))
                    selections.updateModel(it, payload?.get("model"), selectionDirectory(it), payload.str("selectionId"))
                }

                "session-models/migrate" -> payload.obj("models")?.let {
                    store.migrateSessionModels(it)
                }

                "session-plan-state/update" -> {
                    val sessionId = payload.str("sessionId") ?: return
                    if (payload != null && payload.has("skippedAt")) {
                        synchronized(store) {
                            val state = store.sessionPlanState
                            state.add(sessionId, payload.get("skippedAt"))
                            store.sessionPlanState = state
                        }
                    }
                    payload.text("agent")?.let { agent ->
                        quotaContinuations.selectionChanged(sessionId, agent = agent)
                        selections.updateAgent(sessionId, agent, selectionDirectory(sessionId), payload.str("selectionId"))
                    }
                }

                "session-unread-state/update" -> {
                    val sessionId = payload.str("sessionId") ?: return
                    // Plans wait for a review and have their own list.
                    store.setUnreadCompletion(sessionId, payload.bool("unread") == true && payload.str("kind") == "completed")
                }

                "session-read-state/update" -> {
                    val sessionId = payload.str("sessionId")?.takeIf(varro.store.SessionReadStore::isSessionId) ?: return
                    val seenAt = varro.store.SessionReadStore.timestamp(payload?.get("seenAt")) ?: return
                    // Every window, including this one, receives the change through the store's topic.
                    sessionReads.merge(mapOf(sessionId to seenAt))
                }

                "model-preferences/update" -> payload.obj("preferences")?.let {
                    modelStore.update(payload.obj("base"), it)
                    broadcastModelPreferences()
                }
                "model-preferences/migrate" -> payload?.let {
                    modelStore.migrate(it)
                    broadcastModelPreferences()
                }

                "queued-messages/update" -> {
                    val messages = payload?.getAsJsonArray("messages") ?: JsonArray()
                    queue.update(host?.viewId ?: "sidebar", messages, payload.str("mutationId"))
                    syncQueue()
                }

                "queued-messages/claim" -> {
                    val requestId = payload.int("requestId") ?: return
                    val sessionId = payload.str("sessionId") ?: return
                    val itemId = payload.str("itemId") ?: return
                    val viewId = host?.viewId ?: return
                    val lease = runCatching {
                        queue.claim(viewId, sessionId, itemId, payload.str("mode") == "steer") {
                            continuations.sync()
                            pendingHolds[sessionId]?.let { holdStoppedSessions(mapOf(sessionId to it)) }
                            check(host.isReady && !isCancelled()) { "Queue owner disconnected" }
                        }
                    }.onFailure { log.warn("Could not check held prompts", it) }.getOrNull()
                    if (isCancelled() || !host.isReady) {
                        if (lease != null) queue.release(viewId, sessionId, itemId, lease)
                        return
                    }
                    host.post(
                        "queued-messages/claim-result",
                        Json.obj(
                            "requestId" to requestId,
                            "itemId" to payload.str("itemId"),
                            "sessionId" to payload.str("sessionId"),
                            "granted" to (lease != null),
                            "lease" to lease,
                        ),
                    )
                }

                "queued-messages/release" -> queue.release(host?.viewId ?: return,
                    payload.str("sessionId") ?: return, payload.str("itemId") ?: return, payload.long("lease"))

                "recovery/interrupted-sessions-ack" -> {
                    synchronized(store) {
                        val consumed = payload?.getAsJsonArray("consumedSessionIds")?.strings().orEmpty()
                        interruptedSessionIds.updateAndGet { current -> current - consumed.toSet() }
                        store.interruptedSessionIds = interruptedSessionIds.get()
                    }
                }

                // --- Host-side extras added by this port -------------------------
                "host/view-state" -> payload.obj("state")?.let { state ->
                    store.setViewState(host?.viewId ?: "sidebar", state)
                }
                "host/storage" -> payload.str("key")?.let { key ->
                    synchronized(store) {
                        store.updateBrowserStorage(key, payload.str("value"))
                        panels.filter { it !== host }.forEach { it.post("host/storage", payload) }
                    }
                }
                "host/hide-panel" -> hideToolWindow()

                // --- Session surfaces --------------------------------------------
                "session/open-in-opencode" -> payload.str("sessionId")
                    // The id is interpolated into a shell command line, so anything
                    // outside OpenCode's own id alphabet is rejected rather than quoted.
                    ?.takeIf { SESSION_ID.matches(it) }
                    ?.let { sessionId ->
                        if (!explainAttachOnly("Opening a session with the local CLI")) terminal.runTrusted("opencode --session $sessionId", "OpenCode")
                    }

                "session/open-in-editor" -> payload?.let {
                    // Saved first, so that the page of a new tab already starts with it.
                    it.str("sessionId")?.let { id -> store.addMissingSessionModel(id, it.obj("model")) }
                    openEditor(it, inWindow = it.bool("inWindow") == true)
                }
                "session/import-v1" -> importLegacySession(payload.str("sessionId"), payload.str("directory"))
                "session/open-transferred" -> payload.text("sessionId")?.let(::openTransferredSession)
                "session/open-in-sidebar" ->
                    payload.str("sessionId")?.let { sessionId ->
                        sidebarCommand("command/open-session", Json.obj("sessionId" to sessionId, "directory" to payload.str("directory")))
                    }

                "chat/new-editor" -> openEditor()
                "chat/new-window" -> openEditor(inWindow = true)
                "editor/route-changed" -> payload.obj("route")?.let { route ->
                    host?.let { rememberRoute(it.viewId, route) }
                    broadcastEditorTabs()
                    schedulesChanged(schedules.state)
                }
                "connection-notices/report" -> if (host != null && connectionNotices.report(host, payload)) postConnectionNotices()
                "connection-notices/dismiss" -> if (connectionNotices.dismiss(payload.str("kind"))) postConnectionNotices()
                "composer/draft-select" -> host?.drafts?.select(payload)
                "webview/focus" -> {
                    val focused = payload.bool("focused") == true
                    if (focused) focusedHost = host
                    // Moving between splits does not always change the selected file of the project.
                    if (focused && host?.surface == WebviewHost.Surface.EDITOR) refreshActiveEditor()
                    host?.setChatFocused(focused)
                }
                "commands/state" -> host?.let {
                    val history = CommandHistoryState.parse(payload)
                    if (payload.bool("canAbort") == null || payload.bool("canSwitchSessions") == null || history == null ||
                        (payload?.has("modelVisible") == true && payload.bool("modelVisible") == null)) return
                    commandHistory[it] = history
                    if (focusWhenMounted.remove(it.viewId)) focusComposer(it)
                    if (payload?.has("sessionId") == true) payload.text("sessionId").let { id ->
                        if (id == null) openChats.remove(it) else openChats[it] = id
                    }
                    it.markCommandsReady()
                    val provider = payload.obj("model").text("providerID")?.takeIf { payload.bool("modelVisible") != false }
                    if (provider == null) chatProviders.remove(it) else chatProviders[it] = provider
                    // Walkthroughs without a review model use exactly the sidebar chat's selection. Commit messages follow it.
                    if (it.surface == WebviewHost.Surface.SIDEBAR) activeChatModel = payload.obj("model")?.takeIf { model ->
                        model.text("providerID") != null && model.text("modelID") != null
                    }?.deepCopy()
                }

                "permission/reveal" -> payload.text("permissionId")?.let { permissionId ->
                    notifications.revealPermission(permissionId)
                    reconcilePermissionOwner()
                    permissionOwner?.post("permission/actionable", Json.obj("permissionId" to permissionId))
                }
                "session/seen" -> payload.text("sessionId")?.let(notifications::seen)

                "config/update" -> applyWebviewConfig(payload)

                "log" -> logFromWebview(payload)

                // Accepted and intentionally inert: these drive VS Code affordances
                // with no JetBrains counterpart, and the webview does not wait on them.
                "providers/watch", "vscode/mermaid-preview",
                // The webview persists its own files, so sent or removed ones need no host cleanup.
                "files/remove", "files/clear", "composer/draft-commit",
                -> Unit

                "providers/refresh", "providers/auth-changed" -> {
                    pinnedProviderLimits.invalidate()
                    hostServices.clearProviderQuotaCache()
                    broadcast("providers/refresh", Json.obj("revalidateAuth" to (type == "providers/auth-changed")))
                    if (type == "providers/auth-changed" && server.isAttachOnly() && server.transport.apiVersion == 1) {
                        notify("Provider credentials changed on the external OpenCode v1 server. If the provider list has not updated, restart OpenCode on its server host or inside the container, then refresh providers.", NotificationType.INFORMATION)
                    }
                }

                "session/export" -> exportSession(payload.str("sessionId"))

                "usage/report" -> generateUsageReport(payload.bool("includeAllTime") == true)

                "usage/session-report" -> payload.text("sessionId")?.takeIf { it.length <= 512 }?.let { id ->
                    val directory = payload?.get("directory")
                    if (directory == null) generateSessionUsageReport(id, null)
                    else payload.text("directory")?.takeIf { it.length <= 4096 }?.let { generateSessionUsageReport(id, it) }
                }

                "promptCache/sync" -> ApplicationManager.getApplication().executeOnPooledThread { promptCacheObserver.sync() }
                "promptCache/samples" -> PromptCacheObserver.parseHistorySamples(payload)?.let { (id, samples) ->
                    promptCacheObserver.recordHistory(id, samples)
                }

                "ralph/start", "ralph/stop", "ralph/pause", "ralph/resume",
                "ralph/update-model", "ralph/sync",
                -> ralph.handle(type, payload)

                else -> log.debug("Unhandled webview message: $type")
            }
        } catch (failure: Exception) {
            if (isCancelled() || failure is java.util.concurrent.CancellationException || failure is com.intellij.openapi.progress.ProcessCanceledException) return
            log.warn("handleMessage($type) failed", failure)
            if (type in setOf("files/drop", "files/drop-content", "images/store", "pdfs/store")) {
                notify("Could not attach file: ${failure.message}", NotificationType.ERROR)
            }
            if (type.startsWith("ralph/")) {
                broadcast("ralph/state", ralph.snapshot())
                notify("Could not update Ralph run: ${failure.message}", NotificationType.ERROR)
            }
            if (type == "quota-continuation/update") notify("Scheduled Continue: ${failure.message}", NotificationType.WARNING)
        }
    }

    private fun pickAttachments(paths: List<String>, host: WebviewHost?, draft: DraftAttachments.Draft?) {
        if (attachments.pick(paths) { type, data -> host?.drafts?.post(type, data, draft) }) {
            com.intellij.notification.NotificationGroupManager.getInstance().getNotificationGroup(NOTIFICATION_GROUP)
                .createNotification("Some PDFs could not be attached. PDFs need a PDF header, filenames of 512 characters or less, and a total size of 20 MiB or less.",
                    com.intellij.notification.NotificationType.WARNING).notify(project)
        }
    }

    private fun applyWebviewConfig(payload: JsonObject?) {
        payload.str("desktopSessionPaneSide")?.takeIf(VarroSettings::isSessionPaneSide)?.let { settings.chatDesktopSessionPaneSide = it }
        // Changing the layout alone leaves the mode out, so it cannot overwrite a newer choice.
        payload.str("defaultPermissionMode")?.takeIf(VarroSettings::isPermissionMode)?.let { settings.chatDefaultPermissionMode = it }
        payload.bool("showFileDiffs")?.let { settings.chatShowFileDiffs = it }
        payload.bool("expandThinking")?.let { settings.chatExpandThinking = it }
        payload.bool("groupActiveEdits")?.let { settings.chatGroupActiveEdits = it }
        payload.bool("showChangedFiles")?.let { settings.chatShowChangedFiles = it }
        payload.str("busySendMode")?.takeIf { it == "queue" || it == "steer" }?.let { settings.chatBusySendMode = it }
        payload.str("draftScope")?.takeIf { it == "shared" || it == "perSession" }?.let { settings.chatDraftScope = it }
        payload.bool("followupsEnabled")?.let { settings.chatFollowupsEnabled = it }
        payload.str("followupModel")?.let { settings.chatFollowupModel = it.trim() }
        if (payload?.has("followupsEnabled") == true || payload?.has("followupModel") == true) {
            ApplicationManager.getApplication().messageBus.syncPublisher(VarroSettings.TOPIC).settingsChanged()
        } else broadcastConfig()
    }

    private fun openTransferredSession(sessionId: String) {
        if (explainAttachOnly("Opening a transferred conversation's folder")) return
        ApplicationManager.getApplication().executeOnPooledThread {
            try {
                val directory = transfers.openDirectory(sessionId) ?: return@executeOnPooledThread
                check(java.nio.file.Files.isDirectory(java.nio.file.Path.of(directory))) { "The conversation's folder is not available on this computer." }
                ApplicationManager.getApplication().invokeLater {
                    if (!project.isDisposed) ProjectWindows.open(java.nio.file.Path.of(directory))
                }
            } catch (failure: Exception) {
                notify(failure.message ?: "Could not open transferred conversation", NotificationType.ERROR)
            }
        }
    }

    private fun openSessionFolder(payload: JsonObject) {
        if (explainAttachOnly("Opening a conversation's folder")) return
        ApplicationManager.getApplication().executeOnPooledThread {
            try {
                val id = payload.text("sessionId") ?: error("Invalid session ID")
                val directory = payload.text("directory") ?: error("Invalid session directory")
                require(directory.length <= 4096 && directory.none(Character::isISOControl) &&
                    varro.server.WorkspacePaths.isAbsolute(directory)) { "Session folder must be an absolute path" }
                val location = sessionLocations.location(id, directory, transfers.get(id), store.sessionHistoryScope,
                    id in store.hiddenSessionIds)
                val path = java.nio.file.Path.of(location.str("directory")!!)
                check(java.nio.file.Files.isDirectory(path)) { "The conversation's folder is not available on this computer." }
                ApplicationManager.getApplication().invokeLater {
                    if (!project.isDisposed) ProjectWindows.open(path)
                }
            } catch (failure: Exception) {
                notify(failure.message ?: "Could not open conversation folder", NotificationType.ERROR)
            }
        }
    }

    private fun logFromWebview(payload: JsonObject?) {
        val (level, line) = WebviewLog.entry(payload) ?: return
        when (level) {
            WebviewLog.Level.WARN -> log.warn(line)
            WebviewLog.Level.INFO -> log.info(line)
            WebviewLog.Level.DEBUG -> log.debug(line)
        }
    }

    // --- Commands the IDE side triggers ---------------------------------------

    private fun setupServer(action: String?, cancelled: () -> Boolean) {
        val status = server.currentStatus() as? ServerStatus.Error ?: return
        val kind = status.detail?.kind
        if (kind != ServerErrorKind.CLI_MISSING && kind != ServerErrorKind.CLI_PATH_INVALID) return
        val original = settings.serverCommand
        fun current() = !cancelled() && !project.isDisposed && !server.isAttachOnly() && server.currentStatus() === status
        if (!current()) return
        try {
            when (action) {
                "show-terminal" -> return terminal.showInstallTerminal {
                    notify("The OpenCode Install terminal is closed. Check again or return to the install instructions.", NotificationType.INFORMATION)
                }
                "choose", "automatic" -> {
                    if (action == "automatic" && kind != ServerErrorKind.CLI_PATH_INVALID) return
                    var command: String? = null
                    ApplicationManager.getApplication().invokeAndWait {
                        if (!current()) return@invokeAndWait
                        if (action == "choose") {
                            val descriptor = com.intellij.openapi.fileChooser.FileChooserDescriptorFactory.createSingleFileDescriptor()
                                .withTitle("Choose the OpenCode Executable on This Host")
                            val file = com.intellij.openapi.fileChooser.FileChooser.chooseFile(descriptor, project, null)
                            if (file?.isInLocalFileSystem == true) command = file.toNioPath().toString()
                        } else if (com.intellij.openapi.ui.Messages.showYesNoDialog(project,
                            "Clear the saved OpenCode path and search for OpenCode automatically?", "OpenCode Setup",
                            "Clear Path", "Cancel", com.intellij.openapi.ui.Messages.getWarningIcon()) == com.intellij.openapi.ui.Messages.YES) {
                            command = ""
                        }
                    }
                    val selected = command ?: return
                    if (selected.isNotEmpty()) OpenCodeCli.validateSelection(java.nio.file.Path.of(selected))
                    if (!current() || settings.serverCommand != original) return
                    settings.serverCommand = selected
                    ApplicationManager.getApplication().messageBus.syncPublisher(VarroSettings.TOPIC).settingsChanged()
                }
                "detect", "check" -> {
                    if (!checkingInstall.compareAndSet(false, true)) return
                    try {
                        server.cli.clearCache()
                        val found = server.cli.resolve().found
                        if (!found || server.cli.readInstalledVersion() == null) {
                            if (action == "check" && current()) notify(
                                if (found) "OpenCode is not ready yet. Check the install terminal for errors."
                                else "OpenCode was not found. Check the terminal or choose the installed file.", NotificationType.INFORMATION)
                            return
                        }
                    } finally { checkingInstall.set(false) }
                }
                else -> return
            }
            if (current()) restartServer(false)
        } catch (failure: Exception) {
            if (current()) notify("OpenCode setup failed: ${failure.message}", NotificationType.ERROR)
        }
    }

    private val restartCheck = RestartCheck(server::isAttachOnly, server::readRestartBlockers, { restartServer(false) },
        showBlockers = { broadcast("server/restart-blocked", it) },
        // The page closes the screen when it learns that the server is running.
        closeScreen = { broadcast("server/status", lastStatus.get().toJson()) })

    /** Returns false when the server was not restarted and no running chat prevented it. */
    fun restartServer(force: Boolean): Boolean {
        if (server.isAttachOnly() && server.currentStatus() is ServerStatus.Running) {
            explainAttachOnly("Restarting OpenCode")
            return false
        }
        val outcome = try {
            server.restart(force)
        } catch (failure: Exception) {
            log.warn("OpenCode restart failed", failure)
            notify("OpenCode could not be restarted: ${failure.message ?: "unknown error"}", NotificationType.WARNING)
            return false
        }
        when (outcome) {
            OpenCodeServer.RestartOutcome.BLOCKED -> broadcast("server/restart-blocked", server.readRestartBlockers())
            OpenCodeServer.RestartOutcome.NOT_MANAGED -> notify(
                "The OpenCode server is not managed by a Varro product. Restart it where you launched it.",
                NotificationType.INFORMATION,
            )
            OpenCodeServer.RestartOutcome.BUSY -> notify(
                "A restart is already in progress.",
                NotificationType.INFORMATION,
            )
            OpenCodeServer.RestartOutcome.RESTARTED -> Unit
        }
        return outcome == OpenCodeServer.RestartOutcome.RESTARTED || outcome == OpenCodeServer.RestartOutcome.BLOCKED
    }

    fun forgetTrustedServers() {
        server.forgetTrustedServers()
        notify("Varro forgot the trusted servers of this workspace. It will ask again when a connection needs approval.", NotificationType.INFORMATION)
    }

    fun newSession() {
        sidebarCommand("command/new-session")
    }

    fun focusInput() {
        sidebarCommand("command/focus-input")
    }

    /** Clicks the mic for the chat that has focus, or that last had it when run from elsewhere. */
    fun toggleDictation() {
        val target = focusedHost?.takeIf { it in panels }
        when {
            // Revealing a chat that already has focus would briefly take it from the composer.
            target?.isChatFocused == true -> target.post("command/toggle-dictation")
            target?.surface == WebviewHost.Surface.EDITOR -> ApplicationManager.getApplication().invokeLater({
                val manager = com.intellij.openapi.fileEditor.FileEditorManager.getInstance(project)
                manager.openFiles.filterIsInstance<VarroChatFile>().firstOrNull { it.viewId == target.viewId }
                    ?.let { manager.openFile(it, true, true) }
                target.requestFocus()
                target.post("command/toggle-dictation")
            }, project.disposed)
            else -> sidebarCommand("command/toggle-dictation")
        }
    }

    /** Whether [component] belongs to a chat, so a shortcut there is meant for Varro. */
    fun isChatComponent(component: java.awt.Component?): Boolean =
        component != null && panels.any { javax.swing.SwingUtilities.isDescendingFrom(component, it.component) }

    fun serverVersion(): String? = server.version()

    fun serverVersionInfo() = server.readVersionInfo()

    fun statusBarText(): String {
        val attention = server.transport.attentionCount()
        val unread = store.unreadCompletionCount
        return when {
            attention > 0 -> "Varro: $attention need attention"
            lastStatus.get() is ServerStatus.Error -> "Varro: server error"
            busySessions.isNotEmpty() || ralph.isActive() -> "Varro: running"
            unread > 0 -> "Varro: $unread unread"
            lastStatus.get() is ServerStatus.Starting -> "Varro: starting"
            else -> "Varro"
        }
    }

    fun searchSessions() {
        sidebarCommand("command/search-sessions")
    }

    /** Port of `varro.chat.openSkillSettings`. */
    fun openSkillSettings() {
        sidebarCommand("command/open-skill-settings")
    }

    /** Port of `varro.chat.openMcpSettings`. */
    fun openMcpSettings() {
        sidebarCommand("command/open-mcp-settings")
    }

    fun openCompletedSessions() {
        sidebarCommand("command/open-completed-sessions")
    }

    fun openRunningSessions() {
        sidebarCommand("command/open-running-sessions")
    }

    fun abort() { focusedHost?.post("command/abort") ?: sidebarCommand("command/abort") }

    fun switchSession(direction: String) {
        navigationCommand(commandTarget(), "command/switch-session", direction)
    }

    private fun commandTarget() = focusedHost ?: panels.firstOrNull { it.surface == WebviewHost.Surface.SIDEBAR }

    /** Whether [host], or the focused chat by default, reported a Back/Forward entry. */
    fun canNavigateHistory(direction: SessionHistoryDirection, host: WebviewHost? = null): Boolean {
        val target = host ?: commandTarget() ?: return false
        return commandHistory[target]?.allows(direction) == true
    }

    /** Port of `varro.chat.navigateBack` / `navigateForward`; the webview owns the history. */
    fun navigateHistory(direction: SessionHistoryDirection, host: WebviewHost? = null) {
        val target = host ?: commandTarget() ?: return
        navigationCommand(target, "command/navigate-history", direction.wire)
    }

    /** Switches, reveals, then focuses: revealing the view drops the focus the switched chat just took. */
    private fun navigationCommand(target: WebviewHost?, type: String, direction: String) {
        val payload = Json.obj("direction" to direction)
        if (target != null && target.surface == WebviewHost.Surface.EDITOR) {
            target.post(type, payload)
            target.post("command/focus-input")
            target.requestFocus()
        } else {
            target?.post(type, payload)
            sidebarCommand("command/focus-input")
        }
    }

    fun addProblems(diagnostics: JsonArray) {
        if (!settings.chatEnableProblemsContext || diagnostics.isEmpty) return
        val target = focusedHost
        val payload = Json.obj("diagnostics" to diagnostics.deepCopy())
        if (target != null && target.surface == WebviewHost.Surface.EDITOR) {
            target.post("command/attach-problems", payload)
            target.post("command/focus-input")
            target.requestFocus()
        } else {
            sidebarCommand("command/attach-problems", payload)
            sidebarCommand("command/focus-input")
        }
    }

    /** Saves the grid selection before changing focus or doing background I/O. */
    fun addDatabaseContext(snapshot: JsonObject) {
        // Store a durable, independent snapshot. Existing attachment handling preserves
        // it across table switches, queued sends, draft restoration and server restarts.
        val target = focusedHost
        val content = AttachmentStore.databaseContent(snapshot)
        ApplicationManager.getApplication().executeOnPooledThread {
            try {
                val file = attachments.store(content)
                ApplicationManager.getApplication().invokeLater({
                    if (target != null && target.surface == WebviewHost.Surface.EDITOR) {
                        target.drafts.postToSelected("files/dropped", Json.array(listOf(file)))
                        target.post("command/focus-input")
                        target.requestFocus()
                    } else {
                        attachToSidebar(Json.array(listOf(file)))
                        sidebarCommand("command/focus-input")
                    }
                }, project.disposed)
            } catch (failure: Exception) {
                notify("Could not attach database context: ${failure.message}", NotificationType.ERROR)
            }
        }
    }

    /** Adds the current editor selection (or file) to the composer's context. */
    fun addToContext(files: List<com.intellij.openapi.vfs.VirtualFile> = emptyList()) {
        context.refresh()
        val snapshot = context.context
        val paths = files.map { it.path }.ifEmpty { listOfNotNull(snapshot.obj("activeFile").str("path")) }
        val dropped = paths.mapNotNull { path -> attachments.describe(path)?.apply {
            if (path == snapshot.obj("activeFile").str("path")) {
                snapshot.obj("selection")?.let { add("lineRanges", Json.array(listOf(it))) }
            }
        } }
        val target = focusedHost
        if (target != null && target.surface == WebviewHost.Surface.EDITOR) {
            target.drafts.postToSelected("files/dropped", Json.array(dropped))
            target.post("command/focus-input")
            target.requestFocus()
        } else {
            attachToSidebar(Json.array(dropped))
            sidebarCommand("command/focus-input")
        }
    }

    private fun exportSession(sessionId: String?) {
        if (sessionId == null) return
        ApplicationManager.getApplication().executeOnPooledThread {
            try {
                val path = "/session/${java.net.URLEncoder.encode(sessionId, Charsets.UTF_8)}"
                val session = server.transport.request("GET", path).data.asObjectOrNull() ?: error("Missing session")
                val messages = server.transport.request("GET", "$path/message").data
                    ?.takeIf { it.isJsonArray }?.asJsonArray ?: error("Missing transcript")
                editor.openText(SessionTranscript.render(session, messages), "varro-session-$sessionId.md", "markdown")
            } catch (failure: Exception) {
                notify("Could not export session: ${failure.message}", NotificationType.ERROR)
            }
        }
    }

    fun importLegacySession(sessionID: String? = null, requestedDirectory: String? = null) {
        if (explainAttachOnly("Importing local v1 history")) return
        ApplicationManager.getApplication().executeOnPooledThread {
            try {
                check(lastStatus.get() is ServerStatus.Running && server.transport.apiVersion == 2) { "Connect to OpenCode v2 before importing v1 history" }
                val directory = project.guessProjectDir()?.path ?: project.basePath ?: error("Project has no workspace directory")
                require(requestedDirectory == null || varro.server.WorkspacePaths.isSame(directory, requestedDirectory)) { "Import must use this project's workspace" }
                val importer = LegacySessionImport(LocalUsageDatabase.defaultPath(server.cli.serverEnvironment())) { method, path, body ->
                    server.transport.request(method, path, body, varro.server.RequestOptions(unscoped = true)).data
                }
                val choices = importer.list(directory)
                fun copy(choice: LegacySessionImport.Choice) {
                    ApplicationManager.getApplication().executeOnPooledThread {
                        try {
                            val id = importer.importCopy(choice)
                            sidebarCommand("command/open-session", Json.obj("sessionId" to id, "directory" to directory))
                        } catch (failure: Exception) { notify("Could not import v1 session: ${failure.message}", NotificationType.ERROR) }
                    }
                }
                if (sessionID != null) copy(choices.firstOrNull { it.id == sessionID } ?: error("The selected v1 session is no longer available"))
                else {
                    check(choices.isNotEmpty()) { "No local OpenCode v1 conversations found for this workspace" }
                    ApplicationManager.getApplication().invokeLater {
                        if (!project.isDisposed) com.intellij.openapi.ui.popup.JBPopupFactory.getInstance()
                            .createPopupChooserBuilder(choices).setTitle("Import OpenCode v1 Session into v2")
                            .setItemChosenCallback(::copy).createPopup().showCenteredInCurrentWindow(project)
                    }
                }
            } catch (failure: Exception) { notify("Could not import v1 session: ${failure.message}", NotificationType.ERROR) }
        }
    }

    private fun usageReport(indicator: com.intellij.openapi.progress.ProgressIndicator) = UsageReport(
        attachOnly = server.isAttachOnly(), apiVersion = { server.transport.apiVersion },
        showCacheWrite = settings.usageReportsShowCacheWrite, ensureServerStarted = { awaitServer(indicator::checkCanceled) },
    ) { path, options -> server.transport.request("GET", path, options = options) }

    private val sessionUsageReports = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    /** Usage for a conversation's root session and its nested sessions, limited to this workspace's sessions. */
    fun generateSessionUsageReport(sessionId: String, directory: String?) {
        if (!sessionUsageReports.add(sessionId)) return
        com.intellij.openapi.progress.ProgressManager.getInstance().run(
            object : com.intellij.openapi.progress.Task.Backgroundable(project, "Building OpenCode session usage report", true) {
                override fun run(indicator: com.intellij.openapi.progress.ProgressIndicator) {
                    try {
                        val report = usageReport(indicator)
                        awaitServer(indicator::checkCanceled)
                        val location = sessionLocations.location(sessionId, directory, transfers.get(sessionId),
                            store.sessionHistoryScope, sessionId in store.hiddenSessionIds, indicator::isCanceled)
                        val result = report.buildSession(sessionId, location.str("directory"), checkCancelled = indicator::checkCanceled)
                        editor.openText(result.content, "OpenCode Session Usage - ${result.title.take(80)}.md", "markdown")
                    } catch (cancelled: com.intellij.openapi.progress.ProcessCanceledException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        notify("Could not build OpenCode session usage report: ${failure.message}", NotificationType.ERROR)
                    } finally {
                        sessionUsageReports.remove(sessionId)
                    }
                }
            },
        )
    }

    fun generateUsageReport(includeAllTime: Boolean = false) {
        com.intellij.openapi.progress.ProgressManager.getInstance().run(
            object : com.intellij.openapi.progress.Task.Backgroundable(project, "Building OpenCode usage report", true) {
                override fun run(indicator: com.intellij.openapi.progress.ProgressIndicator) {
                    try {
                        val report = usageReport(indicator).build(includeAllTime, checkCancelled = indicator::checkCanceled)
                        editor.openText(report, "OpenCode Usage Report.md", "markdown")
                    } catch (cancelled: com.intellij.openapi.progress.ProcessCanceledException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        notify("Could not build usage report: ${failure.message}", NotificationType.ERROR)
                    }
                }
            },
        )
    }

    private val historyMaintenance by lazy { HistoryMaintenance(project, server) { message, error ->
        notify(message, if (error) NotificationType.ERROR else NotificationType.INFORMATION)
    } }
    fun exportUsageCsv() = historyMaintenance.exportCsv()

    /** Port of `varro.chat.openOpenCodeConfig`; file work and the editor hop run off the EDT. */
    fun openGlobalOpenCodeConfig() {
        ApplicationManager.getApplication().executeOnPooledThread {
            try {
                if (!hostServices.openGlobalConfig()) notify(
                    "Open the OpenCode configuration on the server host. This connection is managed elsewhere.",
                    NotificationType.INFORMATION,
                )
            } catch (failure: Exception) {
                log.warn("Failed to open OpenCode config", failure)
                notify("Failed to open OpenCode config: ${failure.message ?: failure}", NotificationType.ERROR)
            }
        }
    }
    fun deleteOldSessions() = historyMaintenance.cleanup()
    fun compactDatabase() = historyMaintenance.compact()

    fun showAbout() {
        val ide = com.intellij.openapi.application.ApplicationInfo.getInstance()
        ApplicationManager.getApplication().executeOnPooledThread {
            val diagnostics = server.readVersionInfo(refresh = true)
            val database = AboutDatabase.markdown(LocalUsageDatabase.defaultPath(), server.isAttachOnly())
            val otherServers = outdatedServices.describe()
            if (project.isDisposed) return@executeOnPooledThread
            editor.openText(
                """
                # Varro OpenJet ${VarroBuild.version}

                OpenCode workbench for JetBrains IDEs. Port of [Varro for VS Code](https://github.com/koltyakov/varro).

                - IDE: ${ide.fullApplicationName}, build ${ide.build}
                - Runtime: ${System.getProperty("java.runtime.version")}
                - JCEF available: ${JcefSupport.isAvailable()}
                - Server: ${Json.stringify(lastStatus.get().toJson())}
                - Server PID: ${diagnostics?.processId ?: "Unknown"}
                - Webview revision: ${WebviewAssets.assetVersion}
                - Other servers: __OTHER_SERVERS__

                Use Tools | Varro | Stop Outdated OpenCode Service to stop a verified idle outdated shared service.

                __DATABASE_DETAILS__

                ## Links

                - [Varro OpenJet and issue tracker](https://github.com/koltyakov/varro-openjet)
                - [Upstream Varro](https://github.com/koltyakov/varro)
                - [OpenCode documentation](https://opencode.ai/docs)

                Licensed under MIT. Settings are under Settings | Tools | Varro.
                IDE diagnostics are available under Help | Show Log in Finder/Explorer.
                """.trimIndent().replace("__DATABASE_DETAILS__", database).replace("__OTHER_SERVERS__", otherServers),
                "About Varro OpenJet.md", "markdown",
                previewOnly = true,
            )
        }
    }

    private fun explainAttachOnly(action: String): Boolean {
        if (!server.isAttachOnly()) return false
        notify("$action is not supported in attach-only mode. Run this action on the OpenCode server host or inside the container.", NotificationType.INFORMATION)
        return true
    }

    fun setShowFileDiffs(enabled: Boolean) {
        settings.chatShowFileDiffs = enabled
        ApplicationManager.getApplication().messageBus.syncPublisher(VarroSettings.TOPIC).settingsChanged()
    }

    private fun openExternal(url: String) {
        val target = externalBrowserUrl(url) ?: return
        com.intellij.ide.BrowserUtil.browse(target)
    }

    fun openSettings() = ApplicationManager.getApplication().invokeLater {
        com.intellij.openapi.options.ShowSettingsUtil.getInstance()
            .showSettingsDialog(project, "Varro")
    }

    private fun showLog() = notify(
        "Varro logs are written to the IDE log. Use Help | Show Log in Finder/Explorer.",
        NotificationType.INFORMATION,
    )

    /** Opens JCEF devtools on every attached surface, for debugging the webview. */
    fun openDevTools() = panels.forEach { it.openDevTools() }

    fun showToolWindow() = ApplicationManager.getApplication().invokeLater {
        ToolWindowManager.getInstance(project).getToolWindow(TOOL_WINDOW_ID)?.show(null)
    }

    /** Open a known chat from another plugin in this project. Errors are reported through the future. */
    @JvmOverloads
    fun openSession(sessionId: String, directory: String? = null): CompletableFuture<Void> =
        revealSession(sessionId, directory) { false }

    /** Shows a conversation that a link in another project's window points to. */
    internal fun revealReferencedSession(sessionId: String, directory: String) {
        openSession(sessionId, directory).exceptionally {
            notify(it.cause?.message ?: "Could not open the sending session", NotificationType.WARNING)
            null
        }
    }

    private fun revealSession(sessionId: String, directory: String?, authorized: (String) -> Boolean): CompletableFuture<Void> {
        val app = ApplicationManager.getApplication()
        return CompletableFuture.supplyAsync({
            check(!project.isDisposed) { "Project is closed" }
            ensureServerStarted(askAgain = true)
            server.awaitStartup { check(!project.isDisposed) { "Project is closed" } }
            val session = sessionLocations.chatSession(sessionId, directory, { isHiddenOrRecycled(sessionId) }, project::isDisposed, authorized)
            sessionGrants.observe(session)
            session.text("directory")!!
        }, com.intellij.util.concurrency.AppExecutorUtil.getAppExecutorService()).thenCompose { resolved ->
            val opened = CompletableFuture<Void>()
            app.invokeLater {
                runCatching {
                    check(!project.isDisposed) { "Project is closed" }
                    val manager = com.intellij.openapi.fileEditor.FileEditorManager.getInstance(project)
                    val editors = manager.openFiles.filterIsInstance<VarroChatFile>()
                    val file = sessionEditor(editors, sessionGrants.lineage(sessionId), resolved) { routes[it.viewId] ?: it.route }
                    val payload = Json.obj("sessionId" to sessionId, "directory" to resolved)
                    if (file != null) {
                        manager.openFile(file, true, true)
                        panels.first { it.viewId == file.viewId }.openSession(payload)
                        opened.complete(null)
                    } else {
                        val window = ToolWindowManager.getInstance(project).getToolWindow(TOOL_WINDOW_ID) ?: error("Varro tool window is unavailable")
                        window.activate {
                            val host = panels.firstOrNull { it.surface == WebviewHost.Surface.SIDEBAR }
                            if (host == null) opened.completeExceptionally(IllegalStateException("Varro chat is unavailable"))
                            else {
                                host.openSession(payload)
                                opened.complete(null)
                            }
                        }
                    }
                }.onFailure(opened::completeExceptionally)
            }
            opened
        }
    }

    private fun sidebarCommand(type: String, payload: Any? = Unit) = withSidebar { it.post(type, payload) }

    private fun attachToSidebar(files: JsonArray) = withSidebar { it.drafts.postToSelected("files/dropped", files) }

    private fun withSidebar(action: (WebviewHost) -> Unit) = ApplicationManager.getApplication().invokeLater {
        ToolWindowManager.getInstance(project).getToolWindow(TOOL_WINDOW_ID)?.show {
            panels.firstOrNull { it.surface == WebviewHost.Surface.SIDEBAR }?.let {
                action(it)
                it.requestFocus()
            }
        }
    }

    fun openEditor(payload: JsonObject? = null, inWindow: Boolean = false) = ApplicationManager.getApplication().invokeLater {
        if (project.isDisposed) return@invokeLater
        if (!JcefSupport.isAvailable()) {
            notify("The editor view requires an IDE runtime with JCEF.", NotificationType.WARNING)
            return@invokeLater
        }
        val manager = com.intellij.openapi.fileEditor.FileEditorManager.getInstance(project)
        val sessionId = payload.str("sessionId")
        val existing = manager.openFiles.filterIsInstance<VarroChatFile>().firstOrNull {
            sessionId != null && routes[it.viewId].str("sessionId") == sessionId
        }
        val route = payload?.deepCopy()?.apply {
            remove("inWindow")
            addProperty("type", "session")
        } ?: Json.obj("type" to "new-session")
        val rememberedId = sessionId?.let { id -> routes.entries.firstOrNull {
            it.key != "sidebar" && it.value.str("sessionId") == id
        }?.key }
        val viewId = rememberedId ?: "editor-${sessionId ?: java.util.UUID.randomUUID()}"
        if (existing == null) rememberRoute(viewId, route)
        val file = existing ?: com.intellij.openapi.vfs.VirtualFileManager.getInstance()
            .getFileSystem(VarroChatFileSystem.PROTOCOL).findFileByPath("/${project.locationHash}/$viewId")
            ?: return@invokeLater
        // The composer of a new tab cannot take focus before its page has mounted.
        if (sessionId != null) panels.firstOrNull { it.viewId == viewIdOf(file) && it.isReady && commandHistory.containsKey(it) }
            ?.let(::focusComposer) ?: focusWhenMounted.add(viewIdOf(file))
        if (!inWindow || !ChatEditorCompatibility.openDetached(manager, file)) {
            manager.openFile(file, true, true)
            if (inWindow) notify(
                "Chat opened in an editor tab. On this IDE version, drag the tab out of the IDE window to detach it.",
                NotificationType.INFORMATION,
            )
        }
    }

    private fun viewIdOf(file: com.intellij.openapi.vfs.VirtualFile) = (file as VarroChatFile).viewId

    private fun focusComposer(host: WebviewHost) = ApplicationManager.getApplication().invokeLater({
        host.requestFocus()
        host.post("command/focus-input")
    }, project.disposed)

    private fun editorTabsState(): JsonObject {
        val editors = panels.filter { it.surface == WebviewHost.Surface.EDITOR }
        fun root(host: WebviewHost) = routes[host.viewId]?.takeIf { it.str("type") == "session" }
            ?.let { it.text("rootSessionId") ?: it.text("sessionId") }
        val visible = editors.filter { it.component.isShowing }
        return Json.obj(
            "open" to editors.isNotEmpty(),
            "sessionIds" to Json.array(visible.mapNotNull(::root).distinct()),
            "openSessionIds" to Json.array(editors.mapNotNull(::root).distinct()),
        ).apply { visible.firstOrNull { it.viewId == activeEditorViewId }?.let(::root)?.let { addProperty("activeSessionId", it) } }
    }

    private fun refreshActiveEditor() = ApplicationManager.getApplication().invokeLater({
        val active = (com.intellij.openapi.fileEditor.FileEditorManager.getInstance(project).selectedEditor?.file as? VarroChatFile)?.viewId
        if (active != activeEditorViewId) {
            activeEditorViewId = active
            broadcastEditorTabs()
        }
    }, project.disposed)

    private fun rememberRoute(viewId: String, route: JsonObject) {
        routes[viewId] = route
        synchronized(store) {
            val saved = store.editorRoutes
            saved.add(viewId, route)
            store.editorRoutes = saved
        }
        if (viewId != "sidebar") ApplicationManager.getApplication().invokeLater({
            val manager = com.intellij.openapi.fileEditor.FileEditorManager.getInstance(project)
            val file = manager.openFiles.filterIsInstance<VarroChatFile>().firstOrNull { it.viewId == viewId }
                ?: return@invokeLater
            file.route = route
            val title = route.str("title")?.takeIf { it.isNotBlank() } ?: "Varro Chat"
            if (file.name != title) ApplicationManager.getApplication().runWriteAction {
                file.rename(this, title.replace('/', ' ').replace('\\', ' '))
                (manager as? com.intellij.openapi.fileEditor.ex.FileEditorManagerEx)?.updateFilePresentation(file)
            }
        }, project.disposed)
    }

    /** Prefers the tool window, then the current owner, matching upstream's sidebar-first rule. */
    @Synchronized
    private fun reconcilePermissionOwner() {
        val current = permissionOwner
        val next = panels.firstOrNull { it.isAutomationReady && it.surface == WebviewHost.Surface.SIDEBAR }
            ?: current?.takeIf { it.isAutomationReady && it in panels }
            ?: panels.firstOrNull { it.isAutomationReady }
        if (next === current) return
        permissionOwner = next
        if (next != null) permissionLease++
        panels.forEach { it.post("permission-automation/update", permissionAutomation(it)) }
    }

    private fun permissionAutomation(host: WebviewHost): JsonObject =
        Json.obj("owner" to (host === permissionOwner), "lease" to permissionLease)

    @Synchronized
    private fun isPermissionAutomationLeaseCurrent(host: WebviewHost, lease: Long): Boolean =
        !project.isDisposed && host.isAutomationReady && host in panels && host === permissionOwner && lease == permissionLease

    private fun broadcastEditorTabs() = broadcast("editor-tabs/state", editorTabsState())

    private fun hideToolWindow() = ApplicationManager.getApplication().invokeLater {
        ToolWindowManager.getInstance(project).getToolWindow(TOOL_WINDOW_ID)?.hide(null)
    }

    private fun notify(message: String, type: NotificationType) {
        NotificationGroupManager.getInstance()
            .getNotificationGroup(NOTIFICATION_GROUP)
            .createNotification("Varro", message, type)
            .notify(project)
    }

    override fun dispose() {
        quotaContinuations.close()
        continuationWorker.shutdown()
        if (projectProxyDelegate.isInitialized()) projectProxyDelegate.value.dispose()
        closeInspector()
        schedules.close()
        outdatedServices.close()
        schedulesDialog?.let { dialog -> ApplicationManager.getApplication().invokeLater { dialog.close(0) } }
        auxiliaryExecutor.shutdownNow()
        promptCacheObserver.dispose()
        pinnedProviderLimits.close()
        dailyUsage.close()
        streamingToolContent.clear()
        ralph.close()
        hostServices.dispose()
        proxies.values.forEach { it.dispose() }
        proxies.clear()
        panels.clear()
    }

    companion object {
        private val SLOW_MESSAGES = setOf(
            "files/pick", "files/drop", "files/drop-content", "pdfs/store", "images/store", "files/search",
            "database/attach", "file/read", "vscode/open", "server/restart/check", "server/setup",
            "permission-mode/update", "session-model/update", "session-plan-state/update",
            "quota-continuation/update", "queued-messages/claim",
        )
        const val TOOL_WINDOW_ID = "Varro"
        const val NOTIFICATION_GROUP = "Varro Notifications"

        private val dictationIntegration get() = com.intellij.openapi.components.service<DictationIntegration>()

        /** OpenCode session id alphabet, matching upstream's own validation. */
        private val SESSION_ID = Regex("""^[A-Za-z0-9_-]+$""")

        fun getInstance(project: Project): VarroProjectService = project.service()

        /** Learned cache lifetimes span projects, like upstream's global state. */
        private val sharedPromptCacheLearner by lazy {
            val store = varro.store.PromptCacheLearningStore.getInstance()
            PromptCacheLearner(object : PromptCacheLearner.Storage {
                override fun load() = store.load()
                override fun save(value: JsonElement) = store.save(value)
            })
        }
    }
}
