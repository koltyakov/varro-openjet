package varro.host

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonNull
import com.google.gson.JsonObject
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import varro.protocol.Json
import varro.protocol.arr
import varro.protocol.asArrayOrNull
import varro.protocol.asObjectOrNull
import varro.protocol.bool
import varro.protocol.int
import varro.protocol.long
import varro.protocol.num
import varro.protocol.obj
import varro.protocol.str
import varro.protocol.strings
import varro.protocol.text
import varro.protocol.hasNonNull
import varro.server.OpenCodeRequestScope
import varro.server.OpenCodeResponse
import varro.server.OpenCodeServer
import varro.server.PromptAdmissions
import varro.server.RequestOptions
import varro.server.StandingApproval
import varro.server.StoppedBeforeAdmissionException
import varro.server.WorkspacePaths
import varro.store.VarroStore
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Resolves `api/request` messages.
 *
 * Port of `src/extension/rest-proxy.ts`. Two kinds of request arrive on the same
 * channel:
 *
 *  - Paths under the `/varro` prefix are the host's own API namespace. These
 *    never reach OpenCode; the host answers them from IDE state and its stores.
 *  - Everything else is forwarded to OpenCode, after the [ApiRoutes] allowlist
 *    has approved it.
 *
 * Upstream additionally aggregates session catalogs across several VS Code
 * workspace folders. A JetBrains project has one primary root, so the catalog
 * here is scoped to that root plus the project's other content roots, which
 * removes most of upstream's cross-root authorization machinery while keeping
 * the same externally visible behaviour.
 */
class RestProxy internal constructor(
    private val backend: Backend,
    private val workspace: Workspace,
    private val store: VarroStore,
    private val services: HostServices,
    private val marks: varro.store.SharedSessionMarks,
    private val postResponse: (JsonObject) -> Unit,
    private val admitQueuedDispatch: (JsonObject) -> Boolean = { true },
    private val completeQueuedDispatch: (JsonObject, Boolean, Boolean) -> Unit = { _, _, _ -> },
    private val selections: SessionSelections = sessionSelections(backend, store),
    private val isPermissionAutomationLeaseCurrent: (Long) -> Boolean = { false },
    private val transfers: SessionTransfers? = null,
    private val grants: SessionGrants? = null,
    private val catalog: SessionCatalog? = null,
    /** Server-wide sessions per scoped catalog page; tests page through small released lists. */
    private val scopedCatalogPage: Int = SCOPED_CATALOG_PAGE,
    private val rejectionGuidance: () -> String = {
        val preferences = com.intellij.openapi.application.ApplicationManager.getApplication()
            ?.getService(varro.settings.VarroSettings::class.java)
        PermissionReviewPolicy.guidance(preferences?.permissionRejectionMode ?: "default", preferences?.permissionRejectionCustom.orEmpty())
    },
    private val titleFallback: SessionTitleFallback = SessionTitleFallback(backend::request, { backend.apiVersion },
        { varro.settings.VarroSettings.getInstance().chatAutoRenameUntitledSessions }, store::hideSession),
    private val setupGuides: SessionSetupGuides = SessionSetupGuides(),
    private val openContextInspector: (ContextInspection) -> Unit = { error("Context inspector unavailable") },
    private val continuations: ContinuationPool? = null,
    private val onPromptAdmitted: (String, String?, Long) -> Unit = { _, _, _ -> },
    private val onStopRequested: (String, Boolean, Long) -> java.util.concurrent.Future<*>? = { _, _, _ -> null },
    private val queuedDispatchCurrent: (String, String, Long) -> Boolean = { _, _, _ -> false },
    private val now: () -> Long = System::currentTimeMillis,
    private val waitForClaim: (Long) -> Unit = Thread::sleep,
    private val historyChanged: (Boolean) -> Unit = {},
    private val folders: SessionFolders = SessionFolders.Unavailable,
    /** Shared by every view of the project, so a Stop in one orders the sends of another. */
    private val promptAdmissions: PromptAdmissions = PromptAdmissions(),
    /** Shared by every view of the project. */
    private val missingDirectories: MissingDirectories = MissingDirectories(),
    /** Shared by every view of the project, so an event is recognized as Varro's own. */
    private val creations: SessionCreations = SessionCreations(),
) {
    internal constructor(
        project: Project,
        server: OpenCodeServer,
        store: VarroStore,
        context: ContextProvider,
        services: HostServices,
        marks: varro.store.SharedSessionMarks,
        postResponse: (JsonObject) -> Unit,
        admitQueuedDispatch: (JsonObject) -> Boolean = { true },
        completeQueuedDispatch: (JsonObject, Boolean, Boolean) -> Unit = { _, _, _ -> },
        selections: SessionSelections,
        isPermissionAutomationLeaseCurrent: (Long) -> Boolean = { false },
        transfers: SessionTransfers? = null,
        grants: SessionGrants? = null,
        catalog: SessionCatalog? = null,
        titleFallback: SessionTitleFallback,
        setupGuides: SessionSetupGuides,
        openContextInspector: (ContextInspection) -> Unit = { error("Context inspector unavailable") },
        continuations: ContinuationPool,
        onPromptAdmitted: (String, String?, Long) -> Unit = { _, _, _ -> },
        onStopRequested: (String, Boolean, Long) -> java.util.concurrent.Future<*>? = { _, _, _ -> null },
        queuedDispatchCurrent: (String, String, Long) -> Boolean = { _, _, _ -> false },
        historyChanged: (Boolean) -> Unit = {},
        folders: SessionFolders = SessionFolders.Unavailable,
        promptAdmissions: PromptAdmissions = PromptAdmissions(),
        missingDirectories: MissingDirectories = MissingDirectories(),
        creations: SessionCreations = SessionCreations(),
    ) : this(ServerBackend(server), ProjectWorkspace(project, context), store, services, marks, postResponse, admitQueuedDispatch,
        completeQueuedDispatch, selections, isPermissionAutomationLeaseCurrent, transfers, grants, catalog,
        titleFallback = titleFallback, setupGuides = setupGuides, openContextInspector = openContextInspector, onPromptAdmitted = onPromptAdmitted,
        queuedDispatchCurrent = queuedDispatchCurrent,
        continuations = continuations, onStopRequested = onStopRequested,
        historyChanged = historyChanged, folders = folders, promptAdmissions = promptAdmissions,
        missingDirectories = missingDirectories, creations = creations)

    /** The OpenCode server as the proxy uses it. Tests supply a recording fake. */
    interface Backend {
        val apiVersion: Int
        fun request(method: String, path: String, body: JsonElement? = null, options: RequestOptions = RequestOptions()): OpenCodeResponse
        fun workspaceDirectory(): String?
        fun url(): String
        fun requestGeneration(): Int
        fun isRunning(): Boolean
        fun isAttachOnly(): Boolean
        fun localDirectories(root: String, projectID: String?, hidden: Set<String>, checkCancelled: () -> Unit): List<Pair<String, String?>>? = null
        /** Other spellings of a directory that sessions were saved under; responses then report them as [directory]. */
        fun savedDirectories(directory: String, options: RequestOptions = RequestOptions()): List<String> = emptyList()
        /** Matches sessions in loaded V2 locations to their workspace before a pending snapshot. */
        fun learnLoadedDirectories(options: RequestOptions) {}
        /** The workspace spelling of a directory that was recorded before its other spellings were known. */
        fun reportedDirectory(directory: String): String = directory
        fun observedSessionDirectories(): Map<String, String>
        fun pendingAttentionSessionId(requestId: String): String?
        /** Sessions this host knows have a pending permission or question. */
        fun pendingAttentionSessionIds(): Collection<String>
        fun savedPermissions(method: String, sessionID: String?, body: JsonElement?, options: RequestOptions): JsonObject
        /** The request a permission reply would approve for the whole project, or null for any other reply. */
        fun standingApproval(path: String, body: JsonElement?, options: RequestOptions): StandingApproval? = null
        fun activateDirectory(directory: String?)
    }

    /** The IDE project the proxy serves. Tests supply fixed roots. */
    interface Workspace {
        val basePath: String?
        /** Open content roots beyond [basePath]. */
        fun folders(): List<String>
        /** The persistent recycle-bin journal. */
        fun trashJournal(): java.nio.file.Path
        fun citationSymbols(body: JsonElement?, directory: String?, authorize: (String?, String) -> Boolean, isCancelled: () -> Boolean): JsonElement
        fun matchCopiedSelection(text: String, plainTextOnly: Boolean): JsonElement?
        fun problems(): JsonElement
    }

    private class ServerBackend(private val server: OpenCodeServer) : Backend {
        override val apiVersion get() = server.transport.apiVersion
        override fun request(method: String, path: String, body: JsonElement?, options: RequestOptions): OpenCodeResponse {
            server.awaitStartup(options::checkCancelled)
            return server.transport.request(method, path, body, options)
        }
        override fun workspaceDirectory() = server.workspaceDirectory()
        override fun url() = server.url()
        override fun requestGeneration() = server.requestGeneration()
        override fun isRunning() = server.currentStatus() is varro.server.ServerStatus.Running
        override fun isAttachOnly() = server.isAttachOnly()
        override fun localDirectories(root: String, projectID: String?, hidden: Set<String>, checkCancelled: () -> Unit): List<Pair<String, String?>>? {
            if (server.isAttachOnly() || !isRunning()) return null
            val path = LocalUsageDatabase.defaultPath(com.intellij.util.EnvironmentUtil.getEnvironmentMap())
            return LocalSessionDirectories.read(path, server.transport.storedDirectory(root), projectID, apiVersion, hidden, checkCancelled)
                .map { (directory, id) -> server.transport.workspaceDirectory(directory) to id }
        }
        // The API version and the server's ownership are only known once startup has finished.
        override fun savedDirectories(directory: String, options: RequestOptions): List<String> {
            server.awaitStartup(options::checkCancelled)
            return server.transport.savedDirectories(directory, options)
        }
        override fun learnLoadedDirectories(options: RequestOptions) {
            server.awaitStartup(options::checkCancelled)
            server.transport.learnLoadedDirectories(options)
        }
        override fun reportedDirectory(directory: String) = server.transport.workspaceDirectory(directory)
        override fun observedSessionDirectories() = server.transport.observedSessionDirectories()
        override fun pendingAttentionSessionId(requestId: String) = server.transport.pendingAttentionSessionId(requestId)
        override fun pendingAttentionSessionIds(): Collection<String> = server.transport.pendingAttentionSessionIds()
        override fun savedPermissions(method: String, sessionID: String?, body: JsonElement?, options: RequestOptions) =
            server.transport.savedPermissions.handle(method, sessionID, body, options)
        override fun standingApproval(path: String, body: JsonElement?, options: RequestOptions) =
            server.transport.savedPermissions.prepare("POST", path, body, options)
        override fun activateDirectory(directory: String?) = server.activateDirectory(directory)
    }

    private class ProjectWorkspace(private val project: Project, private val context: ContextProvider) : Workspace {
        override val basePath: String? get() = project.basePath
        override fun folders() = context.context.arr("workspaceFolders")?.mapNotNull { it.asObjectOrNull().text("path") }.orEmpty()
        override fun trashJournal(): java.nio.file.Path = java.nio.file.Path.of(
            com.intellij.openapi.application.PathManager.getConfigPath(), "varro", project.locationHash, "trash.json")
        override fun citationSymbols(body: JsonElement?, directory: String?, authorize: (String?, String) -> Boolean, isCancelled: () -> Boolean): JsonElement =
            context.citationSymbols.find(body, directory, authorize, isCancelled)
        override fun matchCopiedSelection(text: String, plainTextOnly: Boolean): JsonElement? = context.matchCopiedSelection(text, plainTextOnly)
        override fun problems(): JsonElement = WorkspaceProblems.snapshot(project)
    }

    private val log = logger<RestProxy>()
    private val modelPricing = ModelPricingCatalog()
    // One decoder and cache for every view, as the architecture guide documents.
    private val remoteImagesDelegate = lazy { RemoteImages(thumbnails = service<ImageThumbnails>(), ownsThumbnails = false) }
    private val remoteImages by remoteImagesDelegate
    private val localImagesDelegate = lazy { LocalImages(service<ImageThumbnails>(), ownsThumbnails = false) }
    private val localImages by localImagesDelegate
    private val citationPaths = CitationPaths()
    private val sideQuestions = SideQuestions(backend::request, { backend.apiVersion },
        { backend.isRunning() }, { backend.requestGeneration() to backend.url() },
        { (listOfNotNull(workspace.basePath) + workspace.folders()).distinct() },
        authorizeSessionDirectory = ::authorizedTransfer)
    private val settings get() = varro.settings.VarroSettings.getInstance()
    private fun workspaceRoots() = (listOfNotNull(workspace.basePath) +
        workspace.folders()).distinct()
    private val followupUsage = FollowupUsage(backend::request, { backend.apiVersion },
        { backend.requestGeneration() to backend.url() }, ::workspaceRoots,
        { it in store.hiddenSessionIds || trash.isHidden(it) }, ::authorizedTransfer)
    private val stepFiles = SessionStepFileReader(backend,
        { id, dir -> workspaceRoots().any { WorkspacePaths.isSame(it, dir) } || authorizedGrant(id, dir) || WorkspacePaths.isSame(catalogDirectory(id), dir) },
        { it in store.hiddenSessionIds || trash.isHidden(it) },
        { LocalUsageDatabase.defaultPath(com.intellij.util.EnvironmentUtil.getEnvironmentMap()) },
        ::snapshotDirectory)
    private fun snapshotDirectory() = LocalUsageDatabase.defaultPath(com.intellij.util.EnvironmentUtil.getEnvironmentMap() - "OPENCODE_DB").parent
    /** Asks OpenCode to reconcile the open projects' saved worktrees; `worktree.updated` reports changes. */
    fun refreshOpenProjectWorktrees() = locations.refreshOpenProjectWorktrees()

    private val locations = SessionLocations(backend::request, { backend.apiVersion },
        { Triple(backend.requestGeneration(), backend.url(), store.sessionHistoryScope) }, ::workspaceRoots)
    internal val history = SessionHistory(backend, ::workspaceRoots, store, locations, catalog, transfers, { trash.hiddenIds() }) { session ->
        catalog?.observe(session)
        grants?.observe(session)
        setupGuides.observe(backend.url(), session)
    }
    private fun authorizedTransfer(id: String, directory: String): Boolean = transfers?.get(id)?.let {
        WorkspacePaths.isSame(it.str("directory"), directory) && it.obj("transfer").bool("available") == true
    } == true
    /** A retained conversation's destination, or a subagent inheriting it, learning missing ancestry on demand. */
    private fun authorizedGrant(id: String, directory: String): Boolean = authorizedTransfer(id, directory) ||
        grants?.let { it.isGranted(id, directory) || (it.isGrantedDirectory(directory) &&
            it.resolve(listOf(id), directory) == SessionGrants.Resolution.GRANTED) } == true

    /** The directory that scopes a session request: its retained destination or inherited grant. */
    private fun sessionScope(id: String): String? = transfers?.get(id).str("directory") ?: grants?.grant(id)?.directory
        ?: catalogDirectory(id)

    /** Where a pending prompt lives when it belongs to a retained, inherited or catalog session outside the open roots. */
    private fun attentionScope(sessionId: String): String? = grants?.grant(sessionId)?.directory ?: catalogDirectory(sessionId)

    /** Request threads may block, so a `project` catalog loads its roots' identities before deciding. */
    private fun catalogDirectory(id: String): String? = catalog?.let { it.loadProjects(); it.ownedDirectory(id) }

    private val access: EventAccess? get() = when {
        grants != null && catalog != null -> EventAccesses(grants, catalog)
        else -> grants ?: catalog
    }

    private val requestDirectories = RequestDirectories(::workspaceRoots, { backend.observedSessionDirectories() },
        ::authorizedGrant, authorizeSession = { session, directory ->
            val options = RequestOptions(unscoped = true, timeoutMs = 15_000, maxResponseBytes = 2 * 1024 * 1024)
            FileReferences.authorizeDirectory(session, directory, workspaceRoots(), store.sessionHistoryScope,
                { backend.request("GET", "/session/${encode(session)}", options = options).data.asObjectOrNull() },
                { root -> SessionCatalog.currentProject({ path, directory -> backend.request("GET", path, options = options.copy(unscoped = false, directory = directory)).data }, root) })
        }, cacheKey = { "${backend.requestGeneration()}|${backend.url()}|${store.sessionHistoryScope}" })
    private val childTasks = ChildTasks(backend::request, { backend.apiVersion },
        { backend.requestGeneration() to backend.url() },
        { (listOfNotNull(workspace.basePath) + workspace.folders()).distinct() },
        { it in store.hiddenSessionIds }, ::authorizedTransfer)
    private val settingsSubscription = com.intellij.openapi.application.ApplicationManager.getApplication()?.messageBus?.connect()?.apply {
        subscribe(varro.settings.VarroSettings.TOPIC, varro.settings.VarroSettings.Listener {
            if (settings.remoteImageMode() != "on" && remoteImagesDelegate.isInitialized()) remoteImages.cancel()
        })
    }
    private val contentReader by lazy { MessageContentReader(service<ImageThumbnails>(), {
        if (backend.apiVersion == 2 && !backend.isAttachOnly()) snapshotDirectory() else null
    }) { path, options ->
        backend.request("GET", path, options = options).data
    } }

    /** In-flight requests, keyed by the webview's cancel key. */
    private val activeRequests = RequestTasks()
    private val disposed = AtomicBoolean(false)
    private val trash = SessionTrash(store, request = { method, path, body, directory ->
        val options = RequestOptions(directory = directory)
        fun dispatch() = backend.request(method, path, body, options).data
        if (method == "POST" && path.endsWith("/abort")) {
            val id = requireNotNull(ApiRoutes.parse(method, path)).segments[1]
            stopSession(id, StopRequest(promptAdmissions.reserveStop(id), now()), true, options, ::dispatch)
        } else dispatch()
    }, journal = varro.store.JsonJournal(workspace.trashJournal()), legacyUnarchive = { backend.apiVersion == 1 }, marks = marks, inScope = ::isInHistory,
        supportsSideThreads = { backend.apiVersion == 2 })

    /** Whether the open roots or the selected history scope cover [session]'s folder. */
    private fun isInHistory(session: JsonObject): Boolean =
        workspaceRoots().any { WorkspacePaths.isSame(it, session.text("directory")) } ||
            catalog?.takeIf { it.isScoped() }?.scopes().orEmpty().any { matchesScope(it, session) }

    /**
     * Services the proxy needs from the rest of the host. Kept as an interface so
     * the routing logic stays testable without a live project.
     */
    interface HostServices {
        fun followups(sessionId: String, body: JsonElement?, directory: String?, dismiss: Boolean, isCancelled: () -> Boolean): JsonElement
        fun linkFollowupSession(sessionId: String, body: JsonElement?, directory: String?, isCancelled: () -> Boolean): JsonElement = error("Follow-up links unavailable")
        fun clearFollowups(sessionId: String, directory: String?, messageId: String?)
        fun promptCompletionModels(isCancelled: () -> Boolean): JsonObject
        fun completePrompt(body: JsonElement?, directory: String?, isCancelled: () -> Boolean): JsonObject
        fun testPromptCompletion(body: JsonElement?, isCancelled: () -> Boolean): JsonObject
        fun polishDictation(body: JsonElement?, directory: String?, isCancelled: () -> Boolean): JsonObject
        fun shellTitle(body: JsonElement?, directory: String?, isCancelled: () -> Boolean): JsonObject
        fun openPlanDocument(content: String, title: String?): String?
        fun pickWorkspaceFile(): JsonObject?
        fun readWorkspaceFile(path: String): JsonObject?
        fun resolveWorkspacePath(path: String): JsonObject?
        fun readOpenCodeConfig(): JsonObject
        fun globalConfigDirectory(): java.nio.file.Path
        fun updateModelRouting(body: JsonElement?): JsonObject
        fun mcpDefaults(method: String, body: JsonElement?): JsonObject
        fun mcpConfig(body: JsonElement?, open: Boolean): JsonElement
        /** Null when the user cancels the confirmation. */
        fun deleteMcpConfig(body: JsonElement?): JsonObject?
        /** False when the user cancels the confirmation. */
        fun deleteSkill(body: JsonElement?): Boolean
        fun disableProvider(body: JsonElement?): JsonElement
        fun readOpenCodePermissions(): JsonObject
        fun updateOpenCodePermissions(body: JsonElement?): JsonObject
        fun globalPermissions(method: String, body: JsonElement?): JsonObject
        fun judgePermission(body: JsonElement?): JsonObject
        fun judgeModel(providerId: String?, modelId: String?, variant: String?): JsonObject
        fun decisionProviders(method: String, body: JsonElement?): JsonObject
        fun allowPermission(body: JsonObject, project: Boolean, directory: String?): JsonArray
        fun allowGlobalPermission(body: JsonObject, directory: String?): JsonArray
        fun providerLimit(providerId: String, modelId: String?): JsonObject
        fun sessionDiffSummary(sessionId: String, directory: String?, revision: String?): JsonObject
        /** Opens the folder of a conversation from another project, and with [reveal] the conversation itself. */
        fun openReferencedSession(session: JsonObject, reveal: Boolean) { error("Session opening is unavailable") }
    }

    fun submitRequest(payload: JsonObject, executor: java.util.concurrent.Executor) {
        val id = payload.int("id") ?: return
        val method = payload.str("method")?.uppercase() ?: return
        val path = payload.str("path") ?: return
        if (!ApiRoutes.isAllowed(method, path)) {
            respond(id, error = "Unsupported API request")
            return
        }
        val session = if (method == "POST") ApiRoutes.parse(method, path)?.segments?.takeIf { it.size == 3 && it[0] == "session" } else null
        val requestedAt = now()
        var stop: StopRequest? = null
        val send = session?.takeIf { it[2] in PROMPT_ACTIONS }?.let {
            val message = payload.obj("body").str("messageID")
            Send(it[1], preparing[message.orEmpty()] ?: promptAdmissions.capture(), requestedAt,
                message?.takeIf { id -> continuations?.isClaimed(id) == true },
                payload.obj("queuedMessageDispatch"), payload.bool("interruptedRecovery") == true)
        }
        try {
            activeRequests.submit(payload.text("cancelKey"), executor, admit = { ticket ->
                if (session?.get(2) == "abort") stop = StopRequest(promptAdmissions.reserveStop(session[1], ticket::isCancelled), requestedAt)
                stop?.reservation
            }) { ticket ->
                handleRequest(payload, ticket, send, stop, session?.takeIf { it[2] == "resume-steering" }?.get(1), requestedAt)
            }
        } catch (failure: Exception) {
            respond(id, error = failure.message ?: "Request could not be scheduled")
        }
    }

    fun handleRequest(payload: JsonObject) = submitRequest(payload, java.util.concurrent.Executor { it.run() })

    /** A prompt or command, with the point its view started preparing it. */
    private class Send(val sessionId: String, val started: Long, val requestedAt: Long,
        val retry: String?, val queue: JsonObject?, val recovery: Boolean) {
        val automatic get() = retry != null || queue != null || recovery
    }
    private class StopRequest(val reservation: PromptAdmissions.Reservation, val requestedAt: Long)
    private val preparing = ConcurrentHashMap<String, Long>()

    /** A view reports a send before its first wait, so a Stop during preparation withholds it. */
    fun trackPrompt(messageId: String, pending: Boolean, previousMessageId: String? = null) {
        if (!pending) preparing.remove(messageId)
        // A Stop in another view during the history check must also cover the steer under its new ID.
        else if (preparing.size < MAX_PREPARING_PROMPTS)
            preparing.putIfAbsent(messageId, previousMessageId?.let(preparing::get) ?: promptAdmissions.capture())
    }

    /** The reloaded page has none of the sends its predecessor was preparing. */
    fun forgetPreparingPrompts() = preparing.clear()

    private fun handleRequest(payload: JsonObject, ticket: RequestTasks.Ticket, send: Send?, stop: StopRequest?,
        resume: String?, requestedAt: Long) {
        val id = payload.int("id") ?: return
        val method = payload.str("method")?.uppercase() ?: return
        val path = payload.str("path") ?: return
        val cancelled = { ticket.isCancelled() || disposed.get() }

        if (disposed.get()) {
            respond(id, error = "REST proxy disposed")
            return
        }

        // The allowlist runs before anything else touches the request.
        if (!ApiRoutes.isAllowed(method, path)) {
            respond(id, error = "Unsupported API request")
            return
        }

        var admitted = false
        var success = false
        var rejected = false
        try {
            if (cancelled()) return
            fun checkPermissionLease() = PermissionAutomationLease.assertCurrent(payload, isPermissionAutomationLeaseCurrent)
            checkPermissionLease()
            if (skipNativeRecovery(method, path, payload.bool("interruptedRecovery") == true, backend.apiVersion)) {
                log.info("interrupted-recovery native-owned, generation=${backend.requestGeneration()}")
                respond(id, data = Json.obj("skipped" to true))
                return
            }
            val referenceId = ApiRoutes.varroSessionId(path)?.takeIf {
                ApiRoutes.parse(method, path)?.segments?.lastOrNull() == "reference"
            }
            if (referenceId != null) {
                val reference = locations.reference(referenceId, { referenceId in store.hiddenSessionIds || trash.isHidden(referenceId) },
                    { directory -> transfers?.list(includeHidden = true)?.any {
                        it.str("id") == referenceId && WorkspacePaths.isSame(it.str("directory"), directory) &&
                            it.obj("transfer").bool("available") == true
                    } == true }, cancelled)
                if (method == "POST") services.openReferencedSession(reference,
                    reveal = payload.get("body").asObjectOrNull().bool("reveal") == true)
                if (!cancelled()) respond(id, data = if (method == "GET") reference else Json.toElement(true))
                return
            }
            val transferDirectory = transfers?.authorizeRequest(method, path, payload.get("body"))
            if (transferDirectory == null) authorizeRequestedDirectory(method, path, payload.get("body"))
            val forwardedPath = if (transferDirectory == null) path else {
                val request = ApiRoutes.parse(method, path)!!
                val query = request.query.filterKeys { it != "directory" }.flatMap { (key, values) -> values.map { "${encode(key)}=${encode(it)}" } } +
                    "directory=${encode(transferDirectory)}"
                "${request.pathname}?${query.joinToString("&")}"
            }
            if (payload.obj("queuedMessageDispatch") != null && !admitQueuedDispatch(payload)) {
                error("Queued message dispatch lease is no longer current")
            }
            admitted = payload.obj("queuedMessageDispatch") != null && method == "POST"
            val data = if (path.startsWith(ApiRoutes.NAMESPACE)) {
                handleVarroRequest(method, forwardedPath, payload.get("body"), transferDirectory, cancelled)
            } else {
                forward(method, forwardedPath, payload.get("body"), transferDirectory, send, stop) {
                    checkPermissionLease()
                    cancelled()
                }
            }
            success = true
            if (resume != null && data == Json.toElement(true)) onPromptAdmitted(resume, null, requestedAt)
            if (admitted) completeQueuedDispatch(payload, true, false)
            if (!cancelled()) respond(id, data = data)
        } catch (failure: Exception) {
            rejected = failure is StoppedBeforeAdmissionException || failure is varro.server.HeldBeforeAdmissionException || isRejected(failure)
            log.warn("api/request failed: $method ${path.substringBefore('?')}: ${failure.message}")
            // A view can claim the queued message again as soon as it reads this response.
            if (admitted) {
                admitted = false
                runCatching { completeQueuedDispatch(payload, false, rejected) }.onFailure { log.warn("Could not release a queued message", it) }
            }
            if (!cancelled()) {
                respond(id, error = failure.message ?: "Request failed")
            }
        } finally {
            if (admitted && !success) completeQueuedDispatch(payload, false, rejected)
        }
    }

    /**
     * Checks the page-supplied `directory` before it can rescope OpenCode. Retained
     * transfers were already authorized by [SessionTransfers.authorizeRequest].
     */
    private fun authorizeRequestedDirectory(method: String, path: String, body: JsonElement?) {
        val request = ApiRoutes.parse(method, path) ?: return
        if (request.pathname == ApiRoutes.Endpoints.SESSION_HISTORY_SCOPE) {
            openHistoryRoot(request.query["directory"]?.singleOrNull())
            return
        }
        val varroSession = ApiRoutes.varroSessionId(path)
        val sessionId = varroSession ?: request.segments.takeIf { it.size >= 2 && it[0] == "session" }?.get(1)?.takeIf { it != "status" }
        request.query["directory"]?.firstOrNull()?.let {
            if (method != "POST" || request.pathname != "/session" || requestDirectories.isAuthorized(null, it) || !locations.isProjectWorktree(it, store.sessionHistoryScope))
                requestDirectories.require(sessionId, it)
        }
        if (varroSession != null && request.segments.lastOrNull() == "activate") {
            body.asObjectOrNull().text("directory")?.let { requestDirectories.require(varroSession, it) }
        }
        if (sessionId != null && request.pathname.matches(Regex("^/session/[^/]+/message$"))) {
            body.asObjectOrNull().str("workspaceDirectory")?.let { requestDirectories.require(sessionId, it) }
        }
    }

    /**
     * Cancellation stops subsequent adapter requests and suppresses late responses.
     */
    fun cancelRequest(payload: JsonObject) {
        val cancelKey = payload.text("cancelKey") ?: return
        activeRequests.cancel(cancelKey)
    }

    fun dispose() {
        disposed.set(true)
        activeRequests.close()
        history.clear()
        if (remoteImagesDelegate.isInitialized()) remoteImages.close()
        if (localImagesDelegate.isInitialized()) localImages.close()
        settingsSubscription?.disconnect()
    }

    private fun respond(id: Int, data: JsonElement? = null, error: String? = null) {
        val payload = JsonObject().apply {
            addProperty("id", id)
            if (error != null) addProperty("error", error) else add("data", data ?: JsonNull.INSTANCE)
        }
        postResponse(Json.message("api/response", payload).asJsonObject)
    }

    // --- OpenCode forwarding --------------------------------------------------

    private fun forward(method: String, path: String, body: JsonElement?, transferDirectory: String?,
        send: Send?, stop: StopRequest?, isCancelled: () -> Boolean): JsonElement? {
        return try { forwardRequest(method, path, body, transferDirectory, send, stop, isCancelled) }
        catch (failure: StoppedBeforeAdmissionException) { throw failure }
        catch (failure: varro.server.HeldBeforeAdmissionException) { throw failure }
        catch (failure: Exception) {
            val directory = transferDirectory ?: ApiRoutes.parse(method, path)?.query?.get("directory")?.firstOrNull() ?: backend.workspaceDirectory().orEmpty()
            WorkspaceDirectoryErrors.recover(method, path, directory, failure)
        }
    }

    private fun forwardRequest(method: String, path: String, body: JsonElement?, transferDirectory: String?,
        send: Send?, stop: StopRequest?, isCancelled: () -> Boolean): JsonElement? {
        val request = ApiRoutes.parse(method, path)
        require(!(method == "POST" && request?.segments?.firstOrNull() == "question" &&
            body.asObjectOrNull().str("kind") == "native-form" && backend.apiVersion != 2)) { "Native forms require OpenCode V2" }
        val sessionId = request?.segments?.takeIf { it.size >= 2 && it[0] == "session" }?.get(1)
        if (sessionId != null && request.segments.size == 3 &&
            request.segments[2] in setOf("context-usage", "context-inspector", "editor-mcp")) {
            require(backend.apiVersion == 2) { "This action requires OpenCode V2" }
            val directory = transferDirectory ?: request.query["directory"]?.firstOrNull()
                ?: sessionScope(sessionId) ?: backend.workspaceDirectory() ?: error("404 Session not found")
            require(sessionId.matches(Regex("[A-Za-z0-9_-]{1,512}")) && sessionId !in setOf("__proto__", "constructor", "prototype")) {
                "404 Session not found"
            }
            val inspection = ContextInspection(backend, sessionId, directory) { session ->
                sessionId !in store.hiddenSessionIds && !trash.isHidden(sessionId) && !InternalHelperSessions.isHidden(session) &&
                    (authorizedGrant(sessionId, directory) || FileReferences.authorizeDirectory(sessionId, directory, workspaceRoots(),
                        store.sessionHistoryScope, { session }, { root ->
                            SessionCatalog.currentProject({ path, dir ->
                                backend.request("GET", path, options = RequestOptions(directory = dir, timeoutMs = 5000)).data
                            }, root)
                        }))
            }
            if (method == "GET") return Json.toElement(inspection.usage(isCancelled, popup = true).second)
            inspection.authorize(isCancelled)
            if (request.segments[2] == "context-inspector") openContextInspector(inspection)
            // The optional VS Code provider is absent in JetBrains. Preparation is a no-op.
            return Json.toElement(true)
        }
        if (request?.segments?.size == 3 && request.segments[0] == "session" &&
            request.segments[2] in setOf("child-task-controls", "interrupt-child", "background-parent")) {
            return childTasks.request(method, path, body, transferDirectory ?: request.query["directory"]?.firstOrNull()
                ?: backend.workspaceDirectory(), isCancelled)
        }
        if (sessionId != null && sessionId != "status" && method != "GET") {
            transfers?.checkWritable(sessionId)
            // A subagent of a moved conversation is writable only while that conversation is.
            grants?.linkedOwner(sessionId)?.takeIf { it != sessionId }?.let { owner -> transfers?.checkWritable(owner) }
            if (isCancelled()) throw java.util.concurrent.CancellationException("OpenCode request cancelled")
        }
        if (method == "GET" && request?.query?.containsKey("directory") == false &&
            (request.pathname == "/permission" || request.pathname == "/question")) {
            return pendingSnapshot(path, isCancelled).response()
        }
        val reply = request?.segments?.takeIf { it.size == 3 && it[0] in setOf("permission", "question") && it[2] in setOf("reply", "reject") }
        if (method == "POST" && reply != null && !request.query.containsKey("directory")) {
            // A prompt from a retained conversation or its subagent is answered in its own location,
            // where the adapter can find it again after a reconnect.
            backend.pendingAttentionSessionId(reply[1])?.let(::attentionScope)?.let { directory ->
                val options = RequestOptions(directory = directory, isCancelled = isCancelled)
                return backend.request(method, path, limitApproval(path, body, options), options).data
            }
        }

        if (method == "POST" && request?.segments?.size == 3 && request.segments[2] == "side-question" && sessionId != null) {
            val directory = transferDirectory ?: request.query["directory"]?.firstOrNull()
                ?: sessionScope(sessionId) ?: backend.workspaceDirectory()
            return sideQuestions.ask(path, body, directory, isCancelled)
        }

        if (method == "GET" && request != null && request.segments.size == 6 &&
            request.segments[0] == "session" && request.segments[2] == "message" && request.segments[4] == "part") {
            return readContent(request, transferDirectory, isCancelled)
        }

        if (method == "GET" && request != null && Regex("^/session/[^/]+/message$").matches(request.pathname)) {
            val directory = transferDirectory ?: request.query["directory"]?.firstOrNull()
                ?: sessionScope(request.segments[1])
                ?: body.asObjectOrNull().str("workspaceDirectory") ?: backend.workspaceDirectory()
            val response = backend.request(method, path, options = RequestOptions(
                directory = directory, captureNextCursor = true, isCancelled = isCancelled,
                maxResponseBytes = 256L * 1024 * 1024,
            ))
            val messages = MessageContent.messages(response.data, directory)
            return if (request.query.containsKey("limit")) Json.obj("items" to messages).apply {
                response.nextCursor?.let { addProperty("nextCursor", it) }
            } else messages
        }

        // `GET /session?limit=` is a paginated read in the client's contract even
        // though OpenCode answers with a plain array, so the host builds the page.
        if (method == "GET" && request?.pathname == "/session" && request.query.containsKey("limit")) {
            return sessionPage(path, request, isCancelled)
        }
        if (method == "GET" && request?.pathname == "/session/status") {
            return transferredStatuses(isCancelled)
        }

        val sessionDirectory = sessionId?.takeIf { it != "status" }?.let(::sessionScope)
        val options = RequestOptions(isCancelled = isCancelled, directory = sessionDirectory)
        send?.let { promptAdmissions.check(it.sessionId, it.started, options::checkCancelled) }
        var preparedTurn: SessionSend? = null
        val outgoing = if (method == "POST" && sessionId != null && request.segments.size == 3 && request.segments[2] in PROMPT_ACTIONS) {
            val directory = transferDirectory ?: request.query["directory"]?.firstOrNull() ?: sessionDirectory ?: backend.workspaceDirectory()
            val message = body.asObjectOrNull()
            val turn = SessionSend(message, isCommand = request.segments[2] == "command",
                returnsHeld = message.str("messageID") != null, isCancelled = isCancelled).also { preparedTurn = it }
            if (selections.rules.prepareTurn(sessionId, directory, turn) && turn.returnsHeld) {
                send?.let { promptAdmissions.check(it.sessionId, it.started, options::checkCancelled) }
                // The view, the queue and later checks all find a message by its ID, so its sender renews it.
                throw varro.server.HeldBeforeAdmissionException()
            }
            withPromptGuidance(body, sessionId, directory)
        } else if (method == "POST" && reply?.first() == "permission") {
            limitApproval(path, body, options.copy(directory = request.query["directory"]?.firstOrNull() ?: backend.workspaceDirectory()))
        } else body
        if (method == "PATCH" && sessionId != null && request.segments.size == 2 && body.asObjectOrNull().str("title") != null) {
            titleFallback.onExplicitRename(sessionId)
        }
        fun dispatch(scoped: RequestOptions = options) = backend.request(method, path, outgoing, scoped).data
        var posted = false
        fun beforePrompt(send: Send) {
            if (send.automatic) {
                val pool = checkNotNull(continuations)
                val id = send.sessionId
                if (send.retry != null && !pool.mayContinue(id, send.retry)) throw StoppedBeforeAdmissionException()
                if (send.recovery && !pool.mayStart(id)) throw StoppedBeforeAdmissionException()
                send.queue?.let { queue ->
                    // A person wrote it, so an unreadable file alone does not block it, as in VS Code.
                    pool.sync()
                    if (!queuedDispatchCurrent(id, queue.str("itemId")!!, queue.long("lease")!!)) throw StoppedBeforeAdmissionException()
                }
            }
            options.checkCancelled()
            posted = true
        }
        fun <T> admit(send: Send, post: () -> T): T {
            val response = promptAdmissions.admit(send.sessionId, send.started, options::checkCancelled, post)
            // The adapter has released its own barrier. A follow-up interrupt cannot wait on itself.
            if (send.automatic) interruptIfStopped(send.sessionId, send.requestedAt,
                transferDirectory ?: request?.query?.get("directory")?.firstOrNull() ?: sessionDirectory)
            if (send.retry == null && !send.recovery)
                onPromptAdmitted(send.sessionId, body.asObjectOrNull().str("messageID"), send.requestedAt)
            return response
        }
        val result = try { when {
            stop != null -> stopSession(requireNotNull(sessionId), stop, body.asObjectOrNull().bool("hold") == true, options) { dispatch() }
            method == "POST" && (request?.pathname == "/session" ||
                sessionId != null && request.segments.size == 3 && request.segments[2] == "fork") -> creations.track { dispatch() }
            send == null -> dispatch()
            // V2 session setup and `/wait` must not hold an interrupt; only its admission POST is ordered.
            backend.apiVersion == 2 -> dispatch(options.copy(admitPrompt = { post -> admit(send, post) }, beforePrompt = { beforePrompt(send) }))
            else -> admit(send) { dispatch(options.copy(beforePrompt = { beforePrompt(send) })) }
        } } catch (failure: Exception) {
            // An uncertain send can still have started a turn.
            preparedTurn?.takeIf { send != null && (!posted || startedNoTurn(failure)) }?.let { selections.rules.turnNotSent(sessionId!!, it) }
            throw failure
        }
        if (method == "GET" && request?.pathname == "/mcp") {
            // Only a host-owned editor connection can mark a tool as eligible for automatic lookup.
            result.asObjectOrNull()?.entrySet()?.forEach { it.value.asObjectOrNull()?.remove("editorBridge") }
        }
        if (method == "POST" && request?.pathname == "/session" && body.asObjectOrNull().str("title").isNullOrEmpty()) {
            val session = result.asObjectOrNull()
            if (session.text("parentID") == null) session.text("id")?.let(titleFallback::trackUntitledCreation)
        }
        if (method == "POST" && sessionId != null && request.segments.size == 3 && request.segments[2] in PROMPT_ACTIONS) {
            runCatching { services.clearFollowups(sessionId, transferDirectory ?: request.query["directory"]?.firstOrNull()
                ?: backend.workspaceDirectory(), body.asObjectOrNull().str("messageID")) }
                .onFailure { log.warn("Could not clear previous-turn follow-up cache") }
        }
        if (method == "GET" && request?.pathname == "/session") return locations.annotate(Json.array(
            mergeTransfers(result.asArrayOrNull() ?: JsonArray(), request).filter { it.asObjectOrNull().str("id") !in store.hiddenSessionIds },
        ), isCancelled)
        if (method == "GET" && sessionId != null && request.segments.size == 2) {
            result.asObjectOrNull()?.let { session ->
                transfers?.get(sessionId).obj("transfer")?.let { session.add("transfer", it) }
            }
        }
        return result
    }

    private fun <T> stopSession(id: String, stop: StopRequest, hold: Boolean, options: RequestOptions, dispatch: () -> T): T {
        val deadline = System.nanoTime() + 250_000_000L
        val saved = runCatching { onStopRequested(id, hold, stop.requestedAt) }
            .onFailure { log.warn("Could not share Stop", it) }.getOrNull()
        return stop.reservation.run(options::checkCancelled, whole = hold) {
            try { saved?.get(maxOf(0, deadline - System.nanoTime()), java.util.concurrent.TimeUnit.NANOSECONDS) }
            catch (_: java.util.concurrent.TimeoutException) { /* Keep writing in the background. */ }
            catch (failure: Exception) { log.warn("Could not share Stop", failure) }
            dispatch()
        }
    }

    private fun interruptIfStopped(id: String, since: Long, directory: String?) {
        // The prompt was accepted. Failure to confirm a follow-up interrupt must never replay it.
        try {
            val stop = continuations?.stopSince(id, since) ?: return
            backend.request("POST", "/session/${encode(id)}/abort", if (stop.hold) Json.obj("hold" to true) else null,
                RequestOptions(directory = directory))
        } catch (failure: Exception) { log.warn("Could not check or interrupt an automatic prompt", failure) }
    }

    /** Keeps a V1 approval from overriding the user's deny rules in this and other sessions of the project. */
    private fun limitApproval(path: String, body: JsonElement?, options: RequestOptions): JsonElement? {
        if (backend.apiVersion != 1) return body
        val approval = backend.standingApproval(path, body, options) ?: return body
        return if (selections.rules.limitV1Approval(approval.sessionID, approval.permission, approval.patterns, options.directory))
            Json.obj("reply" to "once") else body
    }

    private fun withPromptGuidance(body: JsonElement?, id: String, directory: String?): JsonElement? {
        val processGuidance = if (backend.apiVersion == 2)
            """A background shell result with state="cancelled" and the message "Cancelled" means the process was stopped intentionally. Older servers may report a manual stop as Shell.NotFoundError. In either case, do not investigate, restart, or replace the process unless the user asks. Continue unrelated work. A command that ended with a signal, or with exit code 137 or 143, was killed from outside unless you stopped it yourself. Someone or the system may have stopped it on purpose, for example because the machine was overloaded. It is not a test or build failure. You may run it once more, with less load if possible. If it is killed again, do not run it or a variant of it in any form, including through a subagent. Stop, report what was killed, and ask the user how to proceed."""
        else ""
        return CitationPaths.withGuidance(body, directory, rejectionGuidance(), processGuidance,
            setupGuides.prompt(backend.url(), id, directory, services::globalConfigDirectory))
    }

    /** Read-only checks return a single-use send, after QuotaContinuations durably consumes the entry. */
    internal fun prepareQuotaContinuation(entry: JsonObject, cancelled: () -> Boolean): (() -> Unit)? {
        val started = promptAdmissions.capture()
        val value = QuotaContinuations.parse(entry) ?: error("Invalid scheduled Continue")
        val id = value.str("sessionId")!!
        val directory = value.str("directory") ?: return null
        val model = value.obj("model")!!
        val agent = value.str("agent")!!
        requestDirectories.require(id, directory)
        val key = backend.requestGeneration() to backend.url()
        fun disconnected() = disposed.get() || !backend.isRunning() || key != (backend.requestGeneration() to backend.url())
        val options = RequestOptions(directory = directory, timeoutMs = 15_000, maxResponseBytes = 2 * 1024 * 1024,
            isCancelled = { cancelled() || disconnected() })
        fun read(path: String) = backend.request("GET", path, options = options).data
        val path = "/session/${encode(id)}"
        val session = read(path).asObjectOrNull() ?: return null
        if (session.str("id") != id || !WorkspacePaths.isSame(session.str("directory"), directory) ||
            id in store.hiddenSessionIds || trash.isHidden(id) || session.hasNonNull("revert") ||
            (session.obj("time").num("archived") ?: 0.0) > 0) return null
        val saved = session.obj("metadata").obj("varro")
        val native = session.obj("model")
        val stored = saved.obj("model")
        for ((selected, providerKey, modelKey) in listOf(Triple(native, "providerID", "modelID"), Triple(stored, "provider", "model"))) {
            if (selected != null && (selected.str(providerKey) != model.str("providerID") ||
                selected.str(modelKey) != model.str("modelID") ||
                !ModelVariant.same(model.str("modelID"), selected, model))) return null
        }
        if (listOfNotNull(session.str("agent"), saved.str("agent")).any { it != agent }) return null
        val statuses = read("/session/status").asObjectOrNull() ?: error("Cannot verify idle sessions")
        if (statuses.has(id)) {
            val status = statuses.obj(id).str("type")
            check(status in setOf("idle", "busy", "retry")) { "Cannot verify the session status" }
            if (status != "idle") return null
        }
        for (route in listOf("/permission", "/question")) {
            val pending = read(route)?.takeIf { it.isJsonArray }?.asJsonArray ?: error("Cannot verify pending requests")
            for (item in pending) {
                val owner = item.asObjectOrNull().text("sessionID") ?: error("Cannot verify pending request ownership")
                if (owner == id) return null
            }
        }
        if (backend.apiVersion == 2) {
            val inbox = read("/api/session/${encode(id)}/inbox").asObjectOrNull()?.arr("data") ?: error("Cannot verify the session inbox")
            if (!inbox.isEmpty) return null
        }
        val history = read("$path/message?limit=2")?.takeIf { it.isJsonArray }?.asJsonArray ?: return null
        val info = history.lastOrNull().asObjectOrNull().obj("info")
        val error = info.obj("error").obj("data")
        if (info.str("id") != value.str("messageId") || info.str("sessionID") != id || info.str("role") != "assistant" ||
            listOf("agent" to agent, "providerID" to model.str("providerID"), "modelID" to model.str("modelID")).any { (field, expected) ->
                info.str(field)?.let { it != expected } == true
            } || !(error.int("statusCode") == 429 || QuotaContinuations.exhausted(error.str("message").orEmpty()))) return null
        val body = Json.obj("messageID" to OpenCodeId.automaticMessage(),
            "agent" to agent, "model" to Json.obj("providerID" to model.str("providerID"), "modelID" to model.str("modelID")),
            "parts" to listOf(Json.obj("type" to "text", "text" to "Continue"))).apply {
            model.str("variant")?.let { addProperty("variant", it) }
        }
        return {
            options.checkCancelled()
            requestDirectories.require(id, directory)
            if (id !in store.hiddenSessionIds && !trash.isHidden(id)) {
                transfers?.checkWritable(id)
                val turn = SessionSend(body, isCancelled = options.isCancelled)
                if (selections.rules.prepareTurn(id, directory, turn))
                    body.addProperty("messageID", OpenCodeId.renew(body.str("messageID")!!))
                val posting = AtomicBoolean(false)
                fun beforePrompt() {
                    if (continuations?.mayStart(id) != true) throw StoppedBeforeAdmissionException()
                    options.checkCancelled()
                    // Once posted, observe the response even if Stop cancels the preparation token.
                    posting.set(true)
                }
                val send = options.copy(timeoutMs = 35_000, deadlineNanos = null, beforePrompt = ::beforePrompt,
                    isCancelled = { disconnected() || (!posting.get() && cancelled()) })
                try {
                    options.checkCancelled()
                    val outgoing = withPromptGuidance(body, id, directory)
                    if (backend.apiVersion == 2) {
                        backend.request("POST", "$path/prompt_async", outgoing, send.copy(
                            admitPrompt = { post -> promptAdmissions.admit(id, started, options::checkCancelled, post) }))
                    } else promptAdmissions.admit(id, started, options::checkCancelled) {
                        backend.request("POST", "$path/prompt_async", outgoing, send)
                    }
                } catch (failure: Exception) {
                    if (!posting.get() || startedNoTurn(failure)) selections.rules.turnNotSent(id, turn)
                    throw failure
                }
                interruptIfStopped(id, 0, directory)
            }
        }
    }

    private fun readContent(request: ApiRoutes.Request, transferDirectory: String?, isCancelled: () -> Boolean): JsonElement {
        val sessionID = request.segments[1]
        require(sessionID !in store.hiddenSessionIds) { "404 Session not found" }
        val directory = transferDirectory ?: request.query["directory"]?.firstOrNull() ?: sessionScope(sessionID) ?: backend.workspaceDirectory()
        return contentReader.read(request, directory, backend.url(), isCancelled)
    }

    /**
     * Projects OpenCode's session array into the `SessionListPage` the client
     * expects: `{ items, hasMore }`.
     *
     * This is the host's job upstream too. OpenCode has no notion of Varro's
     * recycle bin or hidden helper sessions, so they are filtered out here before
     * the page is cut — otherwise a page could be filled entirely with sessions
     * the user cannot see, and look empty.
     */
    private fun sessionPage(path: String, request: ApiRoutes.Request, isCancelled: () -> Boolean): JsonElement {
        val archivedOnly = request.query["archivedOnly"]?.singleOrNull() == "true"
        val limit = request.query["limit"]?.firstOrNull()?.toIntOrNull()?.coerceIn(1, if (archivedOnly) ApiRoutes.MAX_SESSION_PAGE_LIMIT else 1_000) ?: 100
        val directory = request.query["directory"]?.singleOrNull()
        val continuation = request.query["continuation"]?.singleOrNull()?.toInt()
        if (directory != null && request.query["search"]?.singleOrNull() == "*" && store.sessionHistoryScope != "directory") {
            val page = history.search(openHistoryRoot(directory), limit, continuation, isCancelled)
            transfers?.merge(page.arr("items")!!, request, scopeSearch = true)?.let { page.add("items", it) }
            return page
        }
        require(continuation == null) { "The session search scope has changed" }
        val recycled = trash.hiddenIds()
        val hidden = store.hiddenSessionIds
        fun isVisible(entry: JsonElement): Boolean {
            val session = entry.asObjectOrNull()
            val id = session.str("id") ?: return false
            if (archivedOnly && !isArchivedRoot(session)) return false
            return id !in recycled && id !in hidden && session != null && !InternalHelperSessions.isHidden(session)
        }
        val scoped = scopedCatalogRows(request, limit, archivedOnly, ::isVisible, isCancelled)
        val (listed, more) = scoped?.let { it.rows to it.more } ?: run {
            val root = directory ?: backend.workspaceDirectory()
            // A cursor belongs to one spelling of the folder. Merged lists read one row past the page instead.
            val merged = root != null && backend.savedDirectories(root, RequestOptions(isCancelled = isCancelled)).isNotEmpty()
            val response = backend.request("GET", if (merged) withLimit(path, limit + 1) else path,
                options = RequestOptions(captureNextCursor = !merged, isCancelled = isCancelled))
            val rows = response.data.asArrayOrNull() ?: JsonArray()
            rows to if (merged) rows.size() > limit else response.nextCursor != null
        }
        val sessions = mergeTransfers(listed, request)

        val visible = sessions.filter(::isVisible)

        // Newest first, matching how the client renders the list.
        val ordered = visible.sortedByDescending { entry ->
            entry.asObjectOrNull().obj("time").num("updated")
                ?: entry.asObjectOrNull().obj("time").num("created")
                ?: 0.0
        }

        val items = locations.annotate(JsonArray().apply { ordered.take(limit).forEach(::add) }, isCancelled)
        return Json.obj("items" to items, "hasMore" to (ordered.size > limit || more)).apply {
            if (scoped?.incomplete == true) addProperty("incomplete", true)
            if (scoped?.folderOnly == true) addProperty("folderOnly", true)
        }
    }

    private fun withLimit(path: String, limit: Int): String {
        val others = path.substringAfter('?', "").split('&').filter { it.isNotEmpty() && it.substringBefore('=') != "limit" }
        return path.substringBefore('?') + "?" + (others + "limit=$limit").joinToString("&")
    }

    /**
     * A scoped catalog read: admitted rows, whether more exist, whether the read stopped at its bound,
     * and whether it leaves out worktree chats because a project could not be identified.
     */
    private data class ScopedRows(val rows: JsonArray, val more: Boolean, val incomplete: Boolean, val folderOnly: Boolean = false)

    private fun isArchivedRoot(session: JsonObject?) =
        session.text("parentID") == null && session.obj("time").num("archived") != null

    /** V1 has no archive-only filter or session cursor. Grow the prefix until it fills a visible page. */
    private fun legacyRows(request: ApiRoutes.Request, limit: Int, isVisible: (JsonElement) -> Boolean,
        isCancelled: () -> Boolean, scope: SessionCatalog.RootScope?): ScopedRows {
        val directory = request.query["directory"]?.singleOrNull()
        val nested = scope is SessionCatalog.Descendants
        val endpoint = if (nested) "/experimental/session" else "/session"
        val filters = listOfNotNull(
            "roots=true".takeIf { request.query["roots"]?.singleOrNull() == "true" },
            request.query["search"]?.singleOrNull()?.let { "search=${encode(it)}" },
            "scope=project".takeIf { scope is SessionCatalog.Project },
            "archived=true".takeIf { nested && "archivedOnly" in request.query },
        ).joinToString("") { "&$it" }
        var size = minOf(limit + 1, ApiRoutes.MAX_SESSION_PAGE_LIMIT)
        while (true) {
            val options = RequestOptions(directory = if (nested) null else scope?.root ?: directory, unscoped = nested, isCancelled = isCancelled)
            options.checkCancelled()
            val rows = backend.request("GET", "$endpoint?limit=$size$filters", options = options)
                .data.asArrayOrNull() ?: error("Malformed session list")
            val visible = Json.array(rows.filter { row ->
                val session = row.asObjectOrNull() ?: return@filter false
                isVisible(row) && (scope == null || (matchesScope(scope, session) && catalog?.admitsListed(session) == true))
            })
            if (rows.size() < size || visible.size() > limit) return ScopedRows(visible, visible.size() > limit, false)
            if (size == ApiRoutes.MAX_SESSION_PAGE_LIMIT) return ScopedRows(visible, more = true, incomplete = true)
            size = minOf(size * 2, ApiRoutes.MAX_SESSION_PAGE_LIMIT)
        }
    }

    private fun matchesScope(scope: SessionCatalog.RootScope, session: JsonObject) = when (scope) {
        is SessionCatalog.Project -> session.text("projectID") == scope.projectID
        is SessionCatalog.Descendants -> WorkspacePaths.relativeWithin(session.text("directory"), scope.root) != null
        is SessionCatalog.Exact -> WorkspacePaths.isSame(session.text("directory"), scope.root)
    }

    /** Use a native project filter for a single Git project. Nested and combined lists need global pages. */
    private fun scopedCatalogRows(request: ApiRoutes.Request, limit: Int, archivedOnly: Boolean, isVisible: (JsonElement) -> Boolean,
        isCancelled: () -> Boolean): ScopedRows? {
        val directory = request.query["directory"]?.singleOrNull()
        val catalog = catalog?.takeIf { it.isScoped() && (directory == null || workspaceRoots().any { root -> WorkspacePaths.isSame(root, directory) }) }
        if (catalog == null && !archivedOnly) return null
        catalog?.loadProjects()
        // Read before the scopes: a project that loads in between must not make a narrower list look complete.
        val folderOnly = catalog?.isFolderOnly(workspaceRoots().filter { directory == null || WorkspacePaths.isSame(it, directory) }) == true
        val scopes = catalog?.scopes()?.filter { directory == null || WorkspacePaths.isSame(it.root, directory) }.orEmpty()
        val selected = scopes.singleOrNull()
        // These scopes list every directory at once. Learn each folder's saved spellings first, so its
        // rows arrive under the workspace path. The transport does this for one folder.
        scopes.forEach { backend.savedDirectories(it.root, RequestOptions(isCancelled = isCancelled)) }
        if (backend.apiVersion != 2) {
            val pages = scopes.ifEmpty { listOf(null) }.map { legacyRows(request, limit, isVisible, isCancelled, it) }
            val rows = pages.flatMap { it.rows.toList() }.distinctBy { it.asObjectOrNull().text("id") }
            if (catalog != null) rows.forEach {
                val session = it.asJsonObject
                catalog.observe(session)
                grants?.observe(session)
                setupGuides.observe(backend.url(), session)
            }
            return ScopedRows(Json.array(rows), pages.any { it.more }, pages.any { it.incomplete }, folderOnly)
        }
        val projectID = (selected as? SessionCatalog.Project)?.projectID
        val endpoint = if (catalog == null) "/session" else "/experimental/session"
        val first = listOfNotNull(
            "limit=${if (archivedOnly) minOf(limit + 1, scopedCatalogPage) else scopedCatalogPage}",
            request.query["search"]?.firstOrNull()?.let { "search=${encode(it)}" },
            request.query["roots"]?.firstOrNull()?.takeIf { it == "true" }?.let { "roots=true" },
            if (archivedOnly) "archivedOnly=true" else null,
        ).joinToString("&")
        val seen = HashSet<String>()
        fun read(directory: String?, exact: Boolean): ScopedRows {
            val admitted = JsonArray()
            var visible = 0
            var query = first
            for (page in 1..SCOPED_CATALOG_PAGES) {
                if (isCancelled()) throw java.util.concurrent.CancellationException("OpenCode request cancelled")
                val response = backend.request("GET", "$endpoint?$query", options = RequestOptions(unscoped = catalog != null, directory = directory,
                    exactDirectory = exact, sessionProjectID = projectID, captureNextCursor = true, isCancelled = isCancelled))
                val rows = response.data.asArrayOrNull() ?: error("Malformed session list")
                rows.forEach { value ->
                    val session = value.asObjectOrNull() ?: return@forEach
                    if (archivedOnly && !isArchivedRoot(session)) return@forEach
                    val id = session.str("id") ?: return@forEach
                    // A session updated while paging can appear on two pages.
                    if (!seen.add(id)) return@forEach
                    if (catalog != null) {
                        if (scopes.none { matchesScope(it, session) } || !catalog.admitsListed(session)) return@forEach
                        catalog.observe(session)
                        grants?.observe(session)
                        setupGuides.observe(backend.url(), session)
                    }
                    admitted.add(session)
                    if (isVisible(session)) visible++
                }
                if (visible > limit) return ScopedRows(admitted, more = true, incomplete = false)
                // The cursor carries the first page's filters; an empty page or no cursor ends the list.
                val next = response.nextCursor?.takeIf { rows.size() > 0 } ?: return ScopedRows(admitted, more = false, incomplete = false)
                query = "limit=$scopedCatalogPage&cursor=${encode(next)}"
            }
            return ScopedRows(admitted, more = true, incomplete = true)
        }
        val listed = read(directory, exact = false)
        val folder = if (catalog == null) directory ?: backend.workspaceDirectory() else null
        val saved = folder?.let { backend.savedDirectories(it, RequestOptions(isCancelled = isCancelled)) }.orEmpty()
        if (saved.isEmpty()) return listed.copy(folderOnly = folderOnly)
        // Each saved spelling has its own cursor.
        val pages = listOf(listed) + saved.map { read(it, exact = true) }
        return ScopedRows(Json.array(pages.flatMap { it.rows.toList() }), pages.any { it.more }, pages.any { it.incomplete }, folderOnly)
    }

    private fun mergeTransfers(sessions: JsonArray, request: ApiRoutes.Request): JsonArray =
        transfers?.merge(sessions, request) ?: sessions

    /** A missing folder-scoped status must not erase a retained conversation's activity. */
    private fun transferredStatuses(isCancelled: () -> Boolean): JsonObject {
        val current = backend.workspaceDirectory()
        val result = backend.request("GET", "/session/status", options = RequestOptions(directory = current,
            isCancelled = isCancelled)).data.asObjectOrNull() ?: error("Malformed session status")
        return transfers?.statuses(current, result, store.hiddenSessionIds) { directory ->
            if (isDirectoryMissing(directory)) Json.obj() else try {
                backend.request("GET", "/session/status", options = RequestOptions(directory = directory,
                    isCancelled = isCancelled)).data
            } catch (failure: Exception) {
                if (!WorkspaceDirectoryErrors.isMissing(failure.message)) throw failure
                missingDirectories.mark(directory)
                Json.obj()
            }
        } ?: result
    }

    private fun isDirectoryMissing(directory: String) = missingDirectories.isMissing(directory, sharesDisk = !backend.isAttachOnly())

    /**
     * The workspace's pending permissions or questions, plus those of conversations this project
     * retains elsewhere and the subagents inheriting their grants. OpenCode scopes pending requests
     * to their location, so each verified destination is queried. Requests there from unrelated
     * sessions are omitted; an inconclusive ancestry rejects the snapshot, because the webview
     * treats an omission as resolution. While a project cannot be identified, its worktree sessions
     * stay undecided, so they are named as unavailable instead and startup can continue.
     */
    internal fun pendingSnapshot(path: String, isCancelled: () -> Boolean): PendingRequests.Snapshot {
        val generation = backend.requestGeneration()
        val current = backend.workspaceDirectory()
        val roots = workspaceRoots()
        val scope = store.sessionHistoryScope
        val kind = path.removePrefix("/")
        fun checkCurrent() = check(generation == backend.requestGeneration() && current == backend.workspaceDirectory() &&
            scope == store.sessionHistoryScope && roots == workspaceRoots()) { "Workspace changed while loading pending requests" }
        // Wider scopes pick directories from known sessions, so loaded locations that are other
        // spellings of a folder in this workspace must be recognized first.
        if (catalog?.isScoped() == true) backend.learnLoadedDirectories(RequestOptions(isCancelled = isCancelled))
        val base = backend.request("GET", path, options = RequestOptions(isCancelled = isCancelled)).data.asArrayOrNull()
            ?: error("Malformed pending $kind response")
        val access = access ?: return PendingRequests.Snapshot(base)
        catalog?.loadProjects()
        val undecided = if (catalog?.isFolderOnly(roots) == true) mutableSetOf<String>() else null
        val destinations = (roots + (grants?.verifiedDestinations() ?: emptyList()) +
            promptDirectories(access, undecided, isCancelled) + (catalog?.ownedDirectories() ?: emptyList()))
            .filterNot { WorkspacePaths.isSame(it, current) }
            .distinctBy(WorkspacePaths::normalizeIdentity)
        checkCurrent()
        val missing = mutableSetOf<String>()
        val result = JsonArray()
        val seen = HashSet<String>()
        fun hidden(id: String) = id in store.hiddenSessionIds || trash.isHidden(id)
        fun add(value: JsonElement) {
            if (PendingRequests.sessionId(value)?.let(::hidden) == true) return
            val id = PendingRequests.id(value)
            if (id == null || seen.add(id)) result.add(value)
        }
        base.forEach(::add)
        for (directory in destinations) {
            if (isCancelled()) throw java.util.concurrent.CancellationException("OpenCode request cancelled")
            val required = roots.any { WorkspacePaths.isSame(it, directory) }
            if (!required && isDirectoryMissing(directory)) {
                missing.add(WorkspacePaths.normalizeIdentity(directory) ?: directory)
                continue
            }
            val listed = try {
                backend.request("GET", path, options = RequestOptions(directory = directory, isCancelled = isCancelled))
                    .data.asArrayOrNull() ?: error("Malformed pending $kind response")
            } catch (failure: Exception) {
                if (required || !WorkspaceDirectoryErrors.isMissing(failure.message)) throw failure
                missing.add(WorkspacePaths.normalizeIdentity(directory) ?: throw failure)
                missingDirectories.mark(directory)
                continue
            }
            if (required) listed.forEach(::add)
            else PendingRequests.granted(listed, directory, access, undecided, ::hidden).forEach(::add)
        }
        checkCurrent()
        val unavailable = undecided.orEmpty() + if (missing.isEmpty()) emptyList() else catalog?.ownedSessionsIn(missing).orEmpty() +
            grants?.grantedSessionsIn(missing, backend.pendingAttentionSessionIds()).orEmpty()
        return PendingRequests.Snapshot(result, unavailable.filterNot { access.isHiddenLineage(listOf(it), ::hidden) }.toSet())
    }

    /**
     * The folders of sessions that can hold a pending prompt now, so a prompt asked before a reload
     * is recovered however long ago its folder was last seen. OpenCode lists pending requests only
     * per location and has no server-wide list, but a prompt blocks its session, so it is among the
     * server-wide active sessions on V2; prompts this host already saw are included too. Only
     * sessions this window owns or is granted count. Their locations come from known records or one
     * canonical read each; an unreadable candidate rejects the snapshot rather than dropping its prompt.
     * A candidate that only an unidentified project could decide is added to [undecided] when given.
     */
    private fun promptDirectories(access: EventAccess, undecided: MutableSet<String>?, isCancelled: () -> Boolean): List<String> {
        val active = if (backend.apiVersion == 2) {
            backend.request("GET", "/api/session/active", options = RequestOptions(unscoped = true, isCancelled = isCancelled))
                .data.asObjectOrNull()?.obj("data")?.keySet().orEmpty()
        } else emptySet()
        val candidates = (backend.pendingAttentionSessionIds() + active).distinct()
            .filter { it !in store.hiddenSessionIds && !trash.isHidden(it) }
        val observed = backend.observedSessionDirectories()
        var reads = 0
        return candidates.mapNotNull { id ->
            if (isCancelled()) throw java.util.concurrent.CancellationException("OpenCode request cancelled")
            val directory = (observed[id] ?: catalog?.knownDirectory(id))?.let(backend::reportedDirectory) ?: run {
                check(reads++ < MAX_PROMPT_SESSION_READS) { "Could not resolve pending request session ancestry" }
                val record = backend.request("GET", "/session/${encode(id)}", options = RequestOptions(unscoped = true,
                    timeoutMs = 5_000, maxResponseBytes = 2 * 1024 * 1024, isCancelled = isCancelled)).data.asObjectOrNull()
                check(record.str("id") == id) { "Could not resolve pending request session ancestry" }
                catalog?.observe(record)
                grants?.observe(record)
                record.text("directory") ?: error("Could not resolve pending request session ancestry")
            }
            when {
                access.isGranted(id, directory) -> directory
                else -> when (access.resolve(listOf(id), directory)) {
                    SessionGrants.Resolution.GRANTED -> directory
                    SessionGrants.Resolution.UNRELATED -> null
                    SessionGrants.Resolution.UNKNOWN -> {
                        checkNotNull(undecided) { "Could not resolve pending request session ancestry" }.add(id)
                        null
                    }
                }
            }
        }
    }

    // --- Host API namespace ---------------------------------------------------

    private fun handleVarroRequest(method: String, path: String, body: JsonElement?, transferDirectory: String?, isCancelled: () -> Boolean): JsonElement? {
        val request = ApiRoutes.parse(method, path) ?: throw IllegalArgumentException("Bad request")
        val pathname = request.pathname
        val query = request.query

        fun q(key: String): String? = query[key]?.firstOrNull()?.takeIf { it.isNotBlank() }

        return when {
            pathname == ApiRoutes.Endpoints.CITATION_PATHS || pathname == ApiRoutes.Endpoints.CITATION_SYMBOLS -> {
                val authorize: (String?, String) -> Boolean = { session, directory ->
                val roots = (listOfNotNull(workspace.basePath) + workspace.folders()).distinct()
                if (session == null) roots.any { WorkspacePaths.isSame(it, directory) }
                else {
                    require(session !in store.hiddenSessionIds) { "Session not found" }
                    val options = RequestOptions(unscoped = true, timeoutMs = 15_000, maxResponseBytes = 2 * 1024 * 1024,
                        cancellableBody = true, isCancelled = isCancelled)
                    authorizedTransfer(session, directory) || FileReferences.authorizeDirectory(session, directory, roots, store.sessionHistoryScope,
                        { backend.request("GET", "/session/${encode(session)}", options = options).data.asObjectOrNull() },
                        { root -> SessionCatalog.currentProject({ path, directory -> backend.request("GET", path, options = options.copy(unscoped = false, directory = directory)).data }, root) })
                }
                }
                if (pathname == ApiRoutes.Endpoints.CITATION_SYMBOLS) workspace.citationSymbols(body, backend.workspaceDirectory(), authorize, isCancelled)
                else citationPaths.validate(body, backend.workspaceDirectory(), authorize, isCancelled)
            }
            pathname == ApiRoutes.Endpoints.LOCAL_IMAGE -> {
                require(!backend.isAttachOnly()) { "Local images are unavailable for an attached server" }
                val roots = workspaceRoots()
                val options = RequestOptions(unscoped = true, timeoutMs = 5_000, maxResponseBytes = 2 * 1024 * 1024,
                    cancellableBody = true, isCancelled = isCancelled)
                localImages.load(body, backend.workspaceDirectory(), roots, { session, directory ->
                    if (session == null) roots.any { WorkspacePaths.isSame(it, directory) }
                    else session !in store.hiddenSessionIds && (authorizedTransfer(session, directory) ||
                        FileReferences.authorizeDirectory(session, directory, roots, store.sessionHistoryScope,
                            { backend.request("GET", "/session/${encode(session)}", options = options).data.asObjectOrNull() },
                            { root -> SessionCatalog.currentProject({ path, directory -> backend.request("GET", path, options = options.copy(unscoped = false, directory = directory)).data }, root) }))
                }, isCancelled)
            }
            pathname == ApiRoutes.Endpoints.REMOTE_IMAGE -> {
                val record = body.asObjectOrNull()
                val automatic = record.bool("automatic") == true
                RemoteImages.checkMode(settings.remoteImageMode(), automatic)
                remoteImages.load(record.str("url") ?: error("Missing remote image URL")) {
                    isCancelled() || settings.remoteImageMode() == "off" || (automatic && settings.remoteImageMode() != "on")
                }.also { RemoteImages.checkMode(settings.remoteImageMode(), automatic) }
            }
            pathname == ApiRoutes.Endpoints.PROMPT_COMPLETION_MODELS -> services.promptCompletionModels(isCancelled)
            pathname == ApiRoutes.Endpoints.PROMPT_COMPLETION -> services.completePrompt(body, q("directory"), isCancelled)
            pathname == ApiRoutes.Endpoints.PROMPT_COMPLETION_TEST -> services.testPromptCompletion(body, isCancelled)
            pathname == ApiRoutes.Endpoints.DICTATION_POLISH -> services.polishDictation(body, q("directory"), isCancelled)
            pathname == ApiRoutes.Endpoints.SHELL_TITLE -> services.shellTitle(body, q("directory"), isCancelled)
            pathname == ApiRoutes.Endpoints.MODEL_PRICING ->
                modelPricing.get(q("providerID")!!, q("modelID")!!) ?: JsonNull.INSTANCE

            pathname == ApiRoutes.Endpoints.WORKSPACE_PROBLEMS -> workspace.problems()

            pathname == ApiRoutes.Endpoints.COPIED_SELECTION_MATCH -> {
                val record = body.asObjectOrNull()
                val text = record.str("text")
                require(text != null && text.isNotBlank() && text.length <= 256 * 1024) { "Invalid copied selection text" }
                workspace.matchCopiedSelection(text, record.bool("plainTextOnly") == true)
            }

            pathname == ApiRoutes.Endpoints.PROVIDER_LIMIT ->
                services.providerLimit(q("providerID")!!, q("modelID"))

            pathname == ApiRoutes.Endpoints.STARTUP_DIAGNOSTICS -> {
                val directory = q("directory") ?: backend.workspaceDirectory()
                val roots = listOfNotNull(workspace.basePath, backend.workspaceDirectory()) +
                    workspace.folders()
                require(directory == null || roots.any { WorkspacePaths.isSame(it, directory) }) { "Workspace directory is not an open project folder" }
                StartupDiagnostics({ backend.apiVersion }, backend::request).read(directory, isCancelled)
            }

            // The client types this as `string | null`: the file's text, not a
            // descriptor around it.
            pathname == ApiRoutes.Endpoints.WORKSPACE_FILE ->
                services.readWorkspaceFile(q("path")!!)?.get("content") ?: JsonNull.INSTANCE

            pathname == ApiRoutes.Endpoints.WORKSPACE_FILE_PICK ->
                services.pickWorkspaceFile() ?: JsonNull.INSTANCE

            pathname == ApiRoutes.Endpoints.WORKSPACE_PATH_RESOLVE ->
                services.resolveWorkspacePath(q("path")!!) ?: JsonNull.INSTANCE

            pathname == ApiRoutes.Endpoints.PLAN_OPEN -> {
                val record = body.asObjectOrNull()
                val content = record.str("content") ?: record.str("plan") ?: ""
                val opened = services.openPlanDocument(content, record.text("title"))
                Json.obj("path" to opened, "opened" to (opened != null))
            }

            pathname == ApiRoutes.Endpoints.OPENCODE_CONFIG -> services.readOpenCodeConfig()

            pathname == ApiRoutes.Endpoints.MCP_DEFAULTS -> services.mcpDefaults(method, body)
            pathname == ApiRoutes.Endpoints.MCP_CONFIG -> if (method == "DELETE") services.deleteMcpConfig(body) ?: JsonNull.INSTANCE
                else services.mcpConfig(body, false)
            pathname == ApiRoutes.Endpoints.MCP_CONFIG_OPEN -> services.mcpConfig(body, true)

            pathname == ApiRoutes.Endpoints.SKILL -> Json.toElement(services.deleteSkill(body))

            pathname == ApiRoutes.Endpoints.OPENCODE_CONFIG_MODEL_ROUTING ->
                services.updateModelRouting(body)

            pathname == ApiRoutes.Endpoints.OPENCODE_CONFIG_DISABLE_PROVIDER ->
                services.disableProvider(body)

            pathname == ApiRoutes.Endpoints.OPENCODE_CONFIG_PERMISSIONS ->
                if (method == "GET") services.readOpenCodePermissions()
                else services.updateOpenCodePermissions(body)

            pathname == ApiRoutes.Endpoints.OPENCODE_GLOBAL_PERMISSIONS -> services.globalPermissions(method, body)

            pathname == ApiRoutes.Endpoints.PERMISSION_JUDGE -> if (body.asObjectOrNull().bool("editorOnly") == true)
                Json.obj("decision" to "ask", "reason" to "Could not verify this editor lookup.")
            else services.judgePermission(body)

            pathname == ApiRoutes.Endpoints.DECISION_PROVIDERS -> services.decisionProviders(method, body)

            // `ChatModelSelection | null`, unwrapped.
            pathname == ApiRoutes.Endpoints.PERMISSION_JUDGE_MODEL ->
                services.judgeModel(q("providerID"), q("modelID"), q("variant"))
                    .get("model") ?: JsonNull.INSTANCE

            pathname == ApiRoutes.Endpoints.SESSION_HISTORY_SCOPE ->
                if (q("options") == "true") history.options(openHistoryRoot(q("directory")), q("older") == "true", isCancelled)
                else {
                    val scope = if (method == "POST") body.asObjectOrNull().text("scope") ?: error("Invalid session history scope") else null
                    history.selection(openHistoryRoot(q("directory")), scope, isCancelled).also {
                        if (scope != null) historyChanged(true)
                    }
                }

            pathname == ApiRoutes.Endpoints.SESSION_HISTORY_FOLDER_ONLY -> Json.toElement(catalog?.showFoldersOnly() == true)

            pathname == ApiRoutes.Endpoints.SESSION_TRANSFER_HIDE -> {
                val sessionId = body.asObjectOrNull().str("sessionID") ?: error("Invalid session ID")
                check(transfers?.hide(sessionId, q("directory")) == true) { "404 Transferred session not found" }
                Json.toElement(true)
            }

            pathname == ApiRoutes.Endpoints.SESSION_TRASH -> handleTrashCollection(method, body)

            pathname.startsWith("${ApiRoutes.Endpoints.SESSION_TRASH}/") ->
                handleTrashEntry(request, body)

            pathname.startsWith("${ApiRoutes.Endpoints.SESSION}/") ->
                handleSessionEndpoint(method, request, body, transferDirectory ?: q("directory"), isCancelled)

            // Server process memory is distinct from persisted session/project rules.
            pathname == ApiRoutes.Endpoints.PERMISSION_SERVER_MEMORY -> backend.savedPermissions(
                method, q("sessionId") ?: body.asObjectOrNull().text("sessionId"), body,
                RequestOptions(directory = q("directory"), isCancelled = isCancelled),
            )

            pathname == ApiRoutes.Endpoints.PERMISSION_SESSION_RULES -> {
                val sessionId = q("sessionId") ?: body.asObjectOrNull().text("sessionId") ?: error("Missing session id")
                val directory = q("directory")
                fun rules(name: String) = body.asObjectOrNull()?.get(name)
                    ?.let { SessionPermissionRules.read(PermissionService.validateRules(it)) }
                (if (method == "GET") selections.rules.own(sessionId, directory)
                else selections.rules.update(sessionId, rules("rules") ?: error("Missing rules"), rules("defaultPermission"), directory)).toJson()
            }
            pathname == ApiRoutes.Endpoints.PERMISSION_SESSION_ALLOW ||
                pathname == ApiRoutes.Endpoints.PERMISSION_PROJECT_ALLOW -> services.allowPermission(
                    body.asObjectOrNull() ?: error("Missing permission request"),
                    pathname == ApiRoutes.Endpoints.PERMISSION_PROJECT_ALLOW, q("directory"),
                )

            pathname == ApiRoutes.Endpoints.PERMISSION_GLOBAL_ALLOW -> services.allowGlobalPermission(
                body.asObjectOrNull() ?: error("Missing permission request"), q("directory"),
            )

            else -> throw IllegalArgumentException("Unsupported Varro API request: $pathname")
        }
    }

    private fun openHistoryRoot(directory: String?) = workspaceRoots().firstOrNull { WorkspacePaths.isSame(it, directory) }
        ?: error("403 Workspace folder is not open")

    // --- Session endpoints ----------------------------------------------------

    private fun handleSessionEndpoint(
        method: String,
        request: ApiRoutes.Request,
        body: JsonElement?,
        directory: String?,
        isCancelled: () -> Boolean,
    ): JsonElement {
        val sessionId = ApiRoutes.varroSessionId(request.pathname)
            ?: throw IllegalArgumentException("Malformed session endpoint")
        val action = request.segments.last()
        if (action in setOf("permission-mode", "rename-if-untitled", "delete", "retry")) transfers?.checkWritable(sessionId)

        return when (action) {
            "location" -> locations.location(sessionId, directory, transfers?.get(sessionId), store.sessionHistoryScope,
                sessionId in store.hiddenSessionIds, isCancelled)
            "worktree" -> Json.toElement(locations.removeWorktree(sessionId, directory, transfers?.get(sessionId),
                store.sessionHistoryScope, sessionId in store.hiddenSessionIds || trash.isHidden(sessionId), isCancelled, folders::closeFiles))
            "terminal", "files", "changes" -> {
                val folder = locations.folder(sessionId, directory, transfers?.get(sessionId), store.sessionHistoryScope,
                    sessionId in store.hiddenSessionIds || trash.isHidden(sessionId), isCancelled)
                when (action) {
                    "terminal" -> folders.openTerminal(folder)
                    "files" -> folders.showFiles(folder)
                    else -> folders.showChanges(folder)
                }
                Json.toElement(true)
            }
            "session" -> {
                require(sessionId !in store.hiddenSessionIds) { "404 Session not found" }
                val linked = body.asObjectOrNull().obj("action").str("sessionId")
                require(linked != null && linked != sessionId && linked !in store.hiddenSessionIds && Regex("[A-Za-z0-9_-]{1,200}").matches(linked)) { "Invalid follow-up session link" }
                services.linkFollowupSession(sessionId, body, directory, isCancelled)
            }
            "followups", "dismiss" -> {
                require(sessionId !in store.hiddenSessionIds) { "404 Session not found" }
                services.followups(sessionId, body, directory, action == "dismiss", isCancelled)
            }
            "activate" -> {
                // Activating a session repoints REST scoping and the event stream at
                // the directory that session actually belongs to, so subsequent
                // message and diff reads resolve against the right workspace.
                val target = directory ?: body.asObjectOrNull().text("directory")
                    ?: backend.observedSessionDirectories()[sessionId]
                backend.activateDirectory(target)
                // The client expects the Session itself, and reads it only after
                // the scope switch, so it must be fetched against the new scope.
                fetchSession(sessionId, target, isCancelled) ?: JsonNull.INSTANCE
            }

            "diff-summary" ->
                services.sessionDiffSummary(sessionId, directory, request.query["revision"]?.firstOrNull())
            "followup-usage" -> followupUsage.read(sessionId, body, directory, isCancelled) ?: JsonNull.INSTANCE
            "step-files" -> {
                require(body == null) { "Step files do not accept a body" }
                stepFiles.read(sessionId, directory, isCancelled)
            }

            "pin" -> {
                val pinned = body.asObjectOrNull().bool("pinned") ?: true
                Json.array(marks.setPinned(sessionId, pinned))
            }

            "todo" -> {
                require(sessionId !in store.hiddenSessionIds) { "404 Session not found" }
                val todo = body.asObjectOrNull()?.get("todo")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isBoolean }?.asBoolean
                    ?: throw IllegalArgumentException("Invalid todo request")
                Json.array(marks.setTodo(sessionId, todo))
            }

            "retry" -> retry(sessionId, body.asObjectOrNull(), directory, isCancelled)

            "reorder-pin" -> {
                // The client sends the session this one was dropped onto; the move
                // is "put source where target currently is".
                val targetId = body.asObjectOrNull().text("targetSessionID") ?: error("Missing reorder target")
                Json.array(marks.reorderPin(sessionId, targetId))
            }

            "permission-mode" -> {
                selections.updateMode(sessionId, body.asObjectOrNull() ?: error("Missing permission mode"), directory)
            }

            "rename-if-untitled" -> {
                require(sessionId !in store.hiddenSessionIds && !trash.isHidden(sessionId)) { "404 Session not found" }
                val generation = backend.requestGeneration()
                titleFallback.rename(sessionId, body.asObjectOrNull().text("title"), directory) {
                    isCancelled() || generation != backend.requestGeneration()
                } ?: JsonNull.INSTANCE
            }

            "delete" -> { trash.recycle(sessionId, directory); historyChanged(false); Json.toElement(true) }

            else -> throw IllegalArgumentException("Unsupported session action: $action")
        }
    }

    private fun retry(id: String, body: JsonObject?, directory: String?, cancelled: () -> Boolean): JsonElement {
        val pool = checkNotNull(continuations) { "Automatic retries unavailable" }
        val claim = body.str("claim")
        val reserved = body.str("failed")
        val unsent = body.str("unsent")
        require(ContinuationPool.valid(id) && (body?.has("claim") != true || ContinuationPool.valid(claim)) &&
            (body?.has("failed") == true) == (claim != null) && (claim == null || ContinuationPool.valid(reserved)) &&
            (body?.has("unsent") != true || ContinuationPool.valid(unsent)) && (claim == null || unsent == null)) {
            "Invalid retry request"
        }
        require(id !in store.hiddenSessionIds && !trash.isHidden(id)) { "404 Session not found" }
        val generation = backend.requestGeneration()
        val options = RequestOptions(directory = directory ?: sessionScope(id), isCancelled = {
            check(generation == backend.requestGeneration()) { "Connection changed while reserving retry" }
            cancelled()
        })
        val path = "/session/${encode(id)}"
        val session = backend.request("GET", path, options = options).data.asObjectOrNull()
        val canonical = session.text("directory")
        require(session.str("id") == id && canonical != null && !InternalHelperSessions.isHidden(session!!) &&
            (directory == null || WorkspacePaths.isSame(directory, canonical)) &&
            (authorizedGrant(id, canonical) || FileReferences.authorizeDirectory(id, canonical, workspaceRoots(),
                store.sessionHistoryScope, { session }, { root ->
                    SessionCatalog.currentProject({ url, dir ->
                        backend.request("GET", url, options = options.copy(directory = dir)).data
                    }, root)
                }))) { "404 Session not found" }
        // Views may have missed the failure or may not even have loaded this transcript.
        fun latest(): String? {
            val messages = backend.request("GET", "$path/message?limit=1", options = options.copy(directory = canonical)).data
            options.checkCancelled()
            val info = messages.asArrayOrNull()?.lastOrNull().asObjectOrNull().obj("info")
            if (info.str("role") == "assistant" && info.str("finish") == "stop" && !info.hasNonNull("error")) return null
            return info.str("id")?.takeIf(ContinuationPool::valid)
        }
        val failed = latest()
        if (claim == null) return if (failed == null) Json.obj("state" to "exhausted") else pool.reserveRetry(id, failed, unsent, now())
        if (failed == null || failed != reserved) return Json.toElement(false)
        if (!pool.sync()) return Json.toElement(false)
        val early = (pool.retryAt(id, failed) ?: return Json.toElement(false)) - now()
        if (early > 0) {
            waitForClaim(minOf(early, 20_000L))
            options.checkCancelled()
            if (latest() != failed) return Json.toElement(false)
        }
        return Json.toElement(pool.claimRetry(id, failed, claim, now()))
    }

    // --- Recycle bin ----------------------------------------------------------

    /**
     * `GET` yields the entries as a bare array and `DELETE` (empty the bin)
     * yields the deleted root IDs. The client feeds the list straight into
     * `normalizeRecycleBinEntries`, which discards anything that is not an
     * array — silently, so a wrapper object shows up as an empty bin rather
     * than an error.
     */
    private fun handleTrashCollection(method: String, body: JsonElement?): JsonElement {
        if (method == "DELETE") {
            val listed = body.asObjectOrNull().obj("deletedAt")
            // Some entries can be gone even when another one fails.
            return try { Json.array(trash.empty(listed?.keySet().orEmpty().mapNotNull { id -> listed.long(id)?.let { id to it } }.toMap())) }
                finally { historyChanged(false) }
        }
        return trash.list()
    }

    private fun handleTrashEntry(request: ApiRoutes.Request, body: JsonElement?): JsonElement {
        val rootId = request.segments[request.segments.size - 2]
        val action = request.segments.last()
        val restore = action == "restore"
        val deletedAt = if (restore) null else requireNotNull(body.asObjectOrNull().long("deletedAt")) { "Missing recycle bin entry time" }
        return try { Json.toElement(trash.remove(rootId, restore, deletedAt)) } finally { historyChanged(false) }
    }

    /** Reads one session, scoped to [directory]. `null` when it cannot be read. */
    private fun fetchSession(sessionId: String, directory: String?, isCancelled: () -> Boolean): JsonElement? = runCatching {
        backend.request(
            "GET",
            "/session/${encode(sessionId)}",
            options = RequestOptions(directory = directory, isCancelled = isCancelled),
        ).data
    }.getOrElse { failure ->
        if (WorkspaceDirectoryErrors.isMissing(failure.message)) throw IllegalStateException(WorkspaceDirectoryErrors.message(directory ?: backend.workspaceDirectory().orEmpty()), failure)
        null
    }

    private fun encode(value: String): String =
        java.net.URLEncoder.encode(value, Charsets.UTF_8).replace("+", "%20")

    companion object {
        private fun sessionSelections(backend: Backend, store: VarroStore): SessionSelections {
            fun request(method: String, path: String, body: JsonElement?, directory: String?) =
                backend.request(method, path, body, RequestOptions(directory = directory)).data
            return SessionSelections(store, rules = SessionRules({ backend.apiVersion }, request = ::request), request = ::request)
        }

        internal fun skipNativeRecovery(method: String, path: String, recovery: Boolean, apiVersion: Int): Boolean =
            recovery && apiVersion == 2 && method == "POST" &&
                Regex("^/session/[^/]+/(?:prompt_async|message|command)$").matches(path.substringBefore('?'))

        private val REJECTED = Regex("^(400|401|403|404|405|413|415|422|429) ")
        internal fun isRejected(failure: Exception) = REJECTED.containsMatchIn(failure.message.orEmpty())

        /** OpenCode refused the prompt, or no connection was made to send it. Any other failure is uncertain. */
        internal fun startedNoTurn(failure: Exception) = isRejected(failure) ||
            generateSequence<Throwable>(failure) { it.cause }.take(10).any { it is java.net.ConnectException }
        private val PROMPT_ACTIONS = setOf("prompt_async", "message", "command")
        private const val MAX_PREPARING_PROMPTS = 1_000

        /** Server-wide sessions per scoped catalog page. */
        private const val SCOPED_CATALOG_PAGE = 1_000
        /** Canonical reads one pending snapshot may spend locating candidate sessions. */
        private const val MAX_PROMPT_SESSION_READS = 128
        /** Pages one scoped catalog load reads at most before reporting itself incomplete. */
        private const val SCOPED_CATALOG_PAGES = 20

        /** Titles OpenCode leaves as placeholders. */
    }
}
