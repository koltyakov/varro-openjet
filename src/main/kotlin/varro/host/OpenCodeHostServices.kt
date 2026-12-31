package varro.host

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.guessProjectDir
import com.intellij.openapi.ui.Messages
import com.intellij.util.EnvironmentUtil
import varro.protocol.Json
import varro.protocol.Followups
import varro.protocol.asObjectOrNull
import varro.protocol.bool
import varro.protocol.obj
import varro.protocol.str
import varro.protocol.text
import varro.host.quota.ClaudeQuotaCoordinator
import varro.host.quota.QuotaCredentials
import varro.server.OpenCodeServer
import varro.server.RequestOptions
import varro.settings.VarroSettings
import java.nio.file.Path
import java.nio.file.Paths

/**
 * The host-side half of the `/varro` API namespace.
 *
 * Port of the local endpoints in `rest-proxy.ts` that reach into the IDE, the
 * filesystem, or OpenCode configuration rather than the OpenCode API.
 */
class OpenCodeHostServices(
    private val project: Project,
    private val server: OpenCodeServer,
    private val editor: EditorIntegration,
    private val settings: VarroSettings,
    sessionRules: SessionRules,
    private val workspaceRoots: () -> List<String> = { listOfNotNull(project.basePath) },
    private val authorizeSessionDirectory: (String, String) -> Boolean = { _, _ -> false },
    onProviderLimitUpdate: (JsonObject) -> Unit = {},
) : RestProxy.HostServices {

    private val providerQuotas = ProviderQuotaBackend(
        credentials = QuotaCredentials(Path.of(System.getProperty("user.home")), EnvironmentUtil.getEnvironmentMap()),
        request = { method, path, body, directory ->
            server.transport.request(method, path, body, RequestOptions(directory = directory)).data
        },
        onUpdate = onProviderLimitUpdate,
        apiVersion = { server.transport.apiVersion },
        attachOnly = server::isAttachOnly,
        requestUsageLimits = { directory -> server.transport.request("GET", "/api/experimental/usage/limits", options =
            RequestOptions(directory = directory, maxResponseBytes = 1024 * 1024)).data },
        claudeQuotas = ClaudeQuotaCoordinator.shared,
    )

    fun clearProviderQuotaCache() {
        providerQuotas.clearCache()
        promptCompletion.invalidate()
        invalidateFollowups()
    }

    override fun openReferencedSession(session: JsonObject, reveal: Boolean) {
        val id = requireNotNull(session.str("id"))
        if (reveal && session.bool("external") != true) {
            VarroProjectService.getInstance(project).openSession(id, session.str("directory")).get(30, java.util.concurrent.TimeUnit.SECONDS)
            return
        }
        check(!server.isAttachOnly()) { "Opening a conversation's folder is unavailable in attach-only mode." }
        val path = Path.of(requireNotNull(session.str("directory")))
        check(java.nio.file.Files.isDirectory(path)) { "The conversation's folder is not available on this computer." }
        ApplicationManager.getApplication().invokeLater {
            if (project.isDisposed) return@invokeLater
            val opened = ProjectWindows.open(path)
            // A new project registers its tool windows after its frame opens; this waits for them.
            // The opened project checks the conversation's current folder again before showing it.
            if (reveal && opened != null) com.intellij.openapi.wm.ToolWindowManager.getInstance(opened).invokeLater {
                if (!opened.isDisposed) VarroProjectService.getInstance(opened).revealReferencedSession(id, path.toString())
            }
        }
    }

    fun dispose() {
        server.transport.backgroundJudgeModel = { model, _ -> model }
        promptCompletion.invalidate()
        followups.close()
        providerQuotas.close()
    }

    override fun openPlanDocument(content: String, title: String?): String? =
        editor.openPlanDocument(content, title)

    override fun pickWorkspaceFile(): JsonObject? = editor.pickFile()

    override fun readWorkspaceFile(path: String): JsonObject? = editor.readWorkspaceFile(path)

    override fun resolveWorkspacePath(path: String): JsonObject? = editor.resolveWorkspacePath(path)

    // --- OpenCode configuration -----------------------------------------------

    private val followups = FollowupService({ server.transport.apiVersion }, server.transport::request,
        baseDirectory = { globalConfigDirectory().toString() }, serverIdentity = { server.requestGeneration() to server.url() })
    private fun followupConfiguration() = Triple(settings.chatFollowupsEnabled, settings.chatFollowupModel.trim(),
        server.requestGeneration() to server.url())
    private var followupPreferences = followupConfiguration()

    @Synchronized fun invalidateFollowups() {
        val preferences = followupConfiguration()
        if (preferences != followupPreferences) {
            followupPreferences = preferences
            followups.invalidate()
        }
    }

    override fun followups(sessionId: String, body: JsonElement?, directory: String?, dismiss: Boolean, isCancelled: () -> Boolean): JsonElement {
        require(directory == null || varro.server.WorkspacePaths.isSame(directory, server.workspaceDirectory()) ||
            workspaceRoots().any { varro.server.WorkspacePaths.isSame(directory, it) } ||
            authorizeSessionDirectory(sessionId, directory)) { "Workspace directory is not an open project folder" }
        val source = Followups.source(body)
        val scope = directory ?: server.workspaceDirectory()
        if (dismiss) { followups.dismiss(sessionId, source, scope); return com.google.gson.JsonPrimitive(true) }
        val modelRef = settings.chatFollowupModel.trim()
        val serverIdentity = server.requestGeneration() to server.url()
        val selected = if (modelRef.isEmpty()) body.asObjectOrNull()?.get("model").asObjectOrNull() else {
            val provider = modelRef.substringBefore('/', "")
            val id = modelRef.substringAfter('/', "")
            if (provider.isEmpty() || id.isEmpty() || modelRef.any(Char::isWhitespace)) null
            else Json.obj("providerID" to provider, "modelID" to id)
        }
        val model = Followups.model(selected)
        if (!settings.chatFollowupsEnabled || model == null) return Followups.empty()
        return followups.suggest(sessionId, source, model, scope, body.asObjectOrNull().bool("allowGenerate") == true,
            isCancelled, { settings.chatFollowupsEnabled && settings.chatFollowupModel.trim() == modelRef &&
            (server.requestGeneration() to server.url()) == serverIdentity }, cacheOnly = body.asObjectOrNull().bool("cacheOnly") == true)
    }

    override fun clearFollowups(sessionId: String, directory: String?, messageId: String?) =
        followups.clearPreviousTurn(sessionId, directory ?: server.workspaceDirectory(), messageId)

    override fun linkFollowupSession(sessionId: String, body: JsonElement?, directory: String?, isCancelled: () -> Boolean): JsonElement {
        val scope = directory ?: server.workspaceDirectory()
        require(workspaceRoots().any { varro.server.WorkspacePaths.isSame(scope, it) } ||
            varro.server.WorkspacePaths.isSame(scope, server.workspaceDirectory()) ||
            scope != null && authorizeSessionDirectory(sessionId, scope)) { "Workspace directory is not an open project folder" }
        val action = body.asObjectOrNull().obj("action") ?: error("Invalid follow-up action")
        val linked = action.str("sessionId") ?: error("Invalid follow-up session")
        require(linked != sessionId && Regex("[A-Za-z0-9_-]{1,200}").matches(linked) && action.str("title") != null && action.str("prompt") != null) { "Invalid follow-up session link" }
        val options = RequestOptions(directory = scope, maxResponseBytes = 64 * 1024,
            deadlineNanos = System.nanoTime() + 3_000_000_000L, isCancelled = isCancelled)
        for (id in listOf(sessionId, linked)) {
            val session = server.transport.request("GET", "/session/$id", options = options).data.asObjectOrNull()
            require(session.str("id") == id && varro.server.WorkspacePaths.isSame(session.str("directory"), scope)) { "Follow-up session is outside this workspace" }
        }
        return com.google.gson.JsonPrimitive(followups.linkSession(sessionId, Followups.source(body), scope, action, isCancelled))
    }

    private val promptCompletion = PromptCompletionService(
        apiVersion = { server.transport.apiVersion },
        serverUrl = server::url,
        request = { method, path, body, options -> server.transport.request(method, path, body, options).data },
    )

    override fun promptCompletionModels(isCancelled: () -> Boolean): JsonObject =
        promptCompletion.availability(server.workspaceDirectory(), isCancelled)

    override fun completePrompt(body: JsonElement?, directory: String?, isCancelled: () -> Boolean): JsonObject {
        require(directory == null || varro.server.WorkspacePaths.isSame(directory, server.workspaceDirectory()) ||
            workspaceRoots().any { varro.server.WorkspacePaths.isSame(directory, it) }) { "Workspace directory is not an open project folder" }
        return promptCompletion.complete(body, settings.chatPromptCompletionModel, directory ?: server.workspaceDirectory(), isCancelled)
    }

    override fun testPromptCompletion(body: JsonElement?, isCancelled: () -> Boolean): JsonObject {
        val model = PromptCompletionService.parseModel(body)
        val result = promptCompletion.test(body, server.workspaceDirectory(), isCancelled)
        if (!isCancelled()) {
            val label = "${model.providerID}/${model.modelID}"
            val duration = "%.2f s".format(java.util.Locale.ROOT, (result.get("elapsedMs").asLong / 1000.0))
            if (result.get("success").asBoolean) notify("Prompt completion test succeeded for $label in $duration.", NotificationType.INFORMATION)
            else notify("Prompt completion test failed for $label after $duration: ${result.str("error")}", NotificationType.ERROR)
        }
        return result
    }

    private val textModel = TextModelSelection(server.transport::request, ::isOpenAIPro)

    private val dictationPolish = DictationPolishService(
        request = server.transport::request,
        apiVersion = { server.transport.apiVersion },
        awaitServer = ::awaitServer,
        resolveModel = { chatModel, options -> textModel.resolve(chatModel, "low", options) },
        hide = { id -> varro.store.VarroStore.getInstance(project).hideSession(id) },
        cleanup = com.intellij.util.concurrency.AppExecutorUtil.getAppExecutorService(),
    )

    override fun polishDictation(body: JsonElement?, directory: String?, isCancelled: () -> Boolean): JsonObject =
        dictationPolish.polish(body, directory ?: server.workspaceDirectory(), isCancelled)

    private val shellTitles = ShellTitleService(
        request = server.transport::request,
        apiVersion = { server.transport.apiVersion },
        isEnabled = { settings.chatShellTitlesEnabled },
        resolveModel = { chatModel, options -> textModel.resolve(chatModel, "none", options) },
        executor = com.intellij.util.concurrency.AppExecutorUtil.getAppExecutorService(),
        baseDirectory = { globalConfigDirectory().toString() },
    )

    override fun shellTitle(body: JsonElement?, directory: String?, isCancelled: () -> Boolean): JsonObject =
        shellTitles.generate(body, directory ?: server.workspaceDirectory(), isCancelled)

    private fun awaitServer(isCancelled: () -> Boolean) {
        val deadline = System.nanoTime() + 30_000_000_000L
        while (server.currentStatus() !is varro.server.ServerStatus.Running) {
            if (isCancelled()) throw java.util.concurrent.CancellationException("OpenCode request cancelled")
            check(System.nanoTime() - deadline < 0) { "OpenCode is not running." }
            server.ensureStarted()
            Thread.sleep(100)
        }
    }

    private val modelRouting = ModelRoutingService(
        settings = settings,
        readGlobalConfig = { requestGlobalConfig("GET") },
        patchGlobalConfig = { requestGlobalConfig("PATCH", it) },
        onChanged = {
            ApplicationManager.getApplication().messageBus.syncPublisher(VarroSettings.TOPIC).settingsChanged()
        },
        assertCompletionAvailable = { provider, model ->
            promptCompletion.assertAvailable(provider, model, server.workspaceDirectory())
        },
    )

    private fun requestGlobalConfig(method: String, body: JsonObject? = null): JsonObject {
        if (server.isAttachOnly()) {
            if (method != "GET") requireLocalConfig()
            return server.transport.request("GET", "/config").data.asObjectOrNull()
                ?: error("OpenCode returned an invalid server configuration")
        }
        if (method == "PATCH" && server.transport.apiVersion == 2) {
            OpenCodeGlobalConfig(globalConfigDirectory()).patch(body ?: error("Missing configuration patch"))
            server.transport.request("POST", "/global/dispose")
            return requestGlobalConfig("GET")
        }
        return server.transport.request(method, "/global/config", body, RequestOptions(unscoped = true))
            .data.asObjectOrNull() ?: error("OpenCode returned an invalid global configuration")
    }

    override fun readOpenCodeConfig(): JsonObject = modelRouting.read()

    override fun updateModelRouting(body: JsonElement?): JsonObject = modelRouting.update(body)

    override fun mcpDefaults(method: String, body: JsonElement?): JsonObject {
        val defaults = mcpDefaultsService()
        if (server.isAttachOnly()) {
            if (method != "GET") requireLocalConfig()
            return defaults.attached(server.transport.request("GET", "/config").data.asObjectOrNull()
                ?: error("OpenCode returned an invalid MCP configuration"))
        }
        return if (method == "GET") defaults.read() else defaults.update(body)
    }

    override fun mcpConfig(body: JsonElement?, open: Boolean): JsonElement {
        requireLocalConfig()
        val defaults = mcpDefaultsService()
        if (!open) return defaults.add(body)
        val request = body.asObjectOrNull()
        if (request?.has("name") == true) {
            val (file, locate) = defaults.locate(request.str("scope").orEmpty(),
                requireNotNull(request.str("name")) { "Invalid MCP server name." })
            require(editor.openConfiguration(file, locate)) { "Could not open the OpenCode configuration in the editor." }
            return Json.toElement(true)
        }
        val path = defaults.open(body.asObjectOrNull().str("scope").orEmpty()) { target ->
            var opened = false
            ApplicationManager.getApplication().invokeAndWait {
                val documents = com.intellij.openapi.fileEditor.FileDocumentManager.getInstance()
                opened = documents.unsavedDocuments.any { document -> documents.getFile(document)?.path?.let {
                    varro.server.WorkspacePaths.isSame(it, target.toString())
                } == true } || com.intellij.openapi.fileEditor.FileEditorManager.getInstance(project).openFiles.any {
                    varro.server.WorkspacePaths.isSame(it.path, target.toString())
                }
            }
            opened
        }
        require(editor.openConfiguration(path)) { "Could not open the OpenCode configuration in the editor." }
        return Json.toElement(true)
    }

    override fun deleteMcpConfig(body: JsonElement?): JsonObject? {
        requireLocalConfig()
        return mcpDefaultsService().delete(body) { deletion ->
            val detail = listOfNotNull(
                "Removes its configuration from:\n${deletion.targets.joinToString("\n")}",
                deletion.kept.takeIf { it.isNotEmpty() }?.let { kept ->
                    "${if (deletion.global) "This project keeps its own configuration in" else "The global configuration stays in"}:\n${kept.joinToString("\n")}"
                },
            ).joinToString("\n\n")
            confirm("Delete MCP Server", "Delete the MCP server \"${deletion.name}\" from " +
                "${if (deletion.global) "your global configuration" else "this project"}?\n\n$detail", "Delete")
        }
    }

    override fun deleteSkill(body: JsonElement?): Boolean {
        val id = requireNotNull(body.asObjectOrNull().str("id")?.takeIf(String::isNotEmpty)) { "Choose the skill to delete." }
        check(!server.isAttachOnly()) { "Delete the skill on the OpenCode server host. This connection is managed elsewhere." }
        val roots = listOfNotNull(project.basePath) + editor.workspaceRoots()
        val deleted = SkillDeletion(roots.map(Path::of), confirm = ::confirm)
            .delete(id, server.transport.request("GET", "/skill").data)
        // V2 watches skill folders; V1 keeps its list until the workspace reloads.
        if (deleted && server.transport.apiVersion == 1) server.refreshMcpConfiguration(false)
        return deleted
    }

    /** Embedded pages cannot show a native modal themselves. The default button cancels. */
    private fun confirm(title: String, message: String, action: String): Boolean {
        var confirmed = false
        ApplicationManager.getApplication().invokeAndWait {
            if (!project.isDisposed) confirmed = Messages.showDialog(project, com.intellij.openapi.util.text.StringUtil.escapeXmlEntities(message)
                .replace("\n", "<br>").let { "<html>$it</html>" }, title, arrayOf(action, Messages.getCancelButton()), 1, Messages.getWarningIcon()) == 0
        }
        return confirmed
    }

    /**
     * Port of `varro.chat.openOpenCodeConfig`: opens the highest-precedence global
     * config, creating a schema-only `opencode.json` when none exists. Returns
     * false for attach-only connections, whose configuration lives on the server host.
     */
    fun openGlobalConfig(): Boolean {
        if (server.isAttachOnly()) return false
        mcpConfig(Json.obj("scope" to "global"), open = true)
        return true
    }

    override fun globalConfigDirectory(): Path {
        val base = server.cli.serverEnvironment()["XDG_CONFIG_HOME"]?.trim()?.takeIf { it.isNotEmpty() }?.let(Path::of)
            ?: Path.of(System.getProperty("user.home"), ".config")
        return base.resolve("opencode")
    }

    private fun mcpDefaultsService(): McpDefaults {
        return McpDefaults(Path.of(server.workspaceDirectory() ?: project.basePath ?: error("Project has no workspace directory")),
            globalConfigDirectory(), server.transport.apiVersion == 2, beforeWrite = { path ->
                val documents = com.intellij.openapi.fileEditor.FileDocumentManager.getInstance()
                require(documents.unsavedDocuments.none { document -> documents.getFile(document)?.path?.let {
                    varro.server.WorkspacePaths.isSame(it, path.toString()) || runCatching { Path.of(it).toRealPath() == path }.getOrDefault(false)
                } == true }) { "$path has unsaved changes; save before changing MCP defaults" }
            }, refresh = server::refreshMcpConfiguration)
    }

    private val projectProviderConfig by lazy { ProjectProviderConfig(
        Path.of(project.guessProjectDir()?.path ?: project.basePath ?: error("Project has no workspace directory")),
    ) }

    @Synchronized override fun disableProvider(body: JsonElement?): JsonElement {
        requireLocalConfig()
        require(server.transport.apiVersion == 2) { "Local provider policies require OpenCode V2" }
        val providerID = body.asObjectOrNull()?.get("providerID")
        require(providerID?.isJsonPrimitive == true && providerID.asJsonPrimitive.isString) { "Invalid local provider" }
        val file = projectProviderConfig.path()
        val documents = com.intellij.openapi.fileEditor.FileDocumentManager.getInstance()
        require(documents.unsavedDocuments.none { documents.getFile(it)?.path == file.toString() }) {
            "$file has unsaved changes; save or revert before disabling a provider"
        }
        projectProviderConfig.disable(providerID.asString)
        server.transport.request("POST", "/global/dispose", options = RequestOptions(directory = project.basePath))
        return com.google.gson.JsonPrimitive(true)
    }

    override fun readOpenCodePermissions(): JsonObject {
        requireLocalConfig()
        val effective = server.transport.request("GET", "/config", options = RequestOptions(directory = project.basePath)).data.asObjectOrNull()
        val inherited = requestGlobalConfig("GET")
        val local = projectPermissions()
        return Json.obj(
            "targetPath" to local.path().toString(),
            "projectRules" to local.read(),
            "inheritedSources" to Json.array(listOf(Json.obj("path" to "global/config",
                "rules" to PermissionService.fromConfig(inherited.get("permission"))))),
            "effectiveRules" to PermissionService.fromConfig(effective?.get("permission")),
            "supportsPatterns" to local.supportsPatterns(),
        )
    }

    @Synchronized override fun updateOpenCodePermissions(body: JsonElement?): JsonObject {
        val rules = PermissionService.validateRules(body.asObjectOrNull()?.get("rules"))
        projectPermissions().write(rules)
        if (server.transport.apiVersion != 2) server.transport.request("PATCH", "/config", JsonObject(), RequestOptions(directory = project.basePath))
        return readOpenCodePermissions()
    }

    private val permissions = PermissionService(sessionRules,
        apiVersion = { server.transport.apiVersion }, allowConfigPermission = { name, patterns, scope, directory ->
        // The browser replies once on V2 after saving. Never reload the pending request's instance.
        if (scope == "global") globalPermissionConfig().allow(name, patterns)
        else {
            val effective = server.transport.request("GET", "/config", options = RequestOptions(directory = directory)).data.asObjectOrNull()
                ?: error("Could not read effective OpenCode permissions")
            projectPermissions(directory).allow(name, patterns, effective.get("permission"))
        }
    }) { method, path, body, directory ->
        server.transport.request(method, path, body, RequestOptions(directory = directory)).data
    }

    @Synchronized override fun allowPermission(body: JsonObject, project: Boolean, directory: String?): JsonArray =
        try {
            permissions.allow(body, project, directory)
        } catch (failure: Exception) {
            notify("Could not save Always Allow: ${failure.message}", NotificationType.ERROR)
            throw failure
        }

    override fun globalPermissions(method: String, body: JsonElement?): JsonObject {
        val config = globalPermissionConfig()
        return if (method == "GET") config.read()
        else config.write(PermissionService.validateRules(body.asObjectOrNull()?.get("rules")))
    }

    override fun allowGlobalPermission(body: JsonObject, directory: String?): JsonArray {
        globalPermissionConfig() // Reject V1/attach-only connections before any permission lookup.
        return permissions.allowGlobal(body, directory)
    }

    private fun globalPermissionConfig(): GlobalPermissionConfig {
        requireLocalConfig()
        require(server.transport.apiVersion == 2) { "Global permission management requires OpenCode V2" }
        return GlobalPermissionConfig(globalConfigDirectory(), ::checkPermissionDocument)
    }

    private fun checkPermissionDocument(path: Path) {
        val documents = com.intellij.openapi.fileEditor.FileDocumentManager.getInstance()
        require(documents.unsavedDocuments.none { document -> documents.getFile(document)?.path?.let {
            runCatching { ProjectPermissionConfig.canonical(Path.of(it)) == path }.getOrDefault(false)
        } == true }) { "$path has unsaved changes; save or revert the document before updating permissions" }
    }

    private fun notify(message: String, type: NotificationType) {
        NotificationGroupManager.getInstance()
            .getNotificationGroup(VarroProjectService.NOTIFICATION_GROUP)
            .createNotification("Varro", message, type)
            .notify(project)
    }

    private val projectPermissionConfig by lazy { ProjectPermissionConfig(
        Path.of(project.guessProjectDir()?.path ?: project.basePath ?: error("Project has no workspace directory")),
        native = { server.transport.apiVersion == 2 },
        beforeSave = ::checkPermissionDocument,
    ) }
    private fun requireLocalConfig() {
        check(!server.isAttachOnly()) {
            "File-based OpenCode configuration is not supported in attach-only mode. Edit model, provider, and project permission settings on the server host or inside the container. Session permissions remain available through the API."
        }
    }

    private fun projectPermissions(directory: String? = null): ProjectPermissionConfig {
        requireLocalConfig()
        if (directory != null) return ProjectPermissionConfig(Path.of(directory), native = { server.transport.apiVersion == 2 }, beforeSave = ::checkPermissionDocument)
        return projectPermissionConfig
    }

    // --- Automatic permission approval ----------------------------------------

    private val nativeDecisions = NativeDecisions(
        apiVersion = { server.transport.apiVersion },
        configuredModel = settings::decisionModel,
        request = server.transport::request,
    )

    private val decisionProviders = DecisionProviders(
        settings = settings,
        ui = object : DecisionProviders.Ui {
            override fun promptApiKey(): String? {
                var value: String? = null
                ApplicationManager.getApplication().invokeAndWait({
                    value = Messages.showPasswordDialog(project,
                        "Paste a TypeSafe API key. Varro stores it in the IDE password safe.",
                        "Connect TypeSafe Jev", null)
                }, ModalityState.any())
                return value
            }

            override fun showError(message: String) = notify(message, NotificationType.ERROR)

            override fun showInfo(message: String) = notify(message, NotificationType.INFORMATION)
        },
        onChanged = {
            ApplicationManager.getApplication().messageBus.syncPublisher(VarroSettings.TOPIC).settingsChanged()
        },
        native = nativeDecisions,
    )

    override fun decisionProviders(method: String, body: JsonElement?): JsonObject =
        if (method == "GET") decisionProviders.status() else decisionProviders.handle(body)

    private val judge = PermissionJudge(
        configuredModel = { settings.chatAutoApproveModel },
        chatReviewer = { model -> chatReviewerModel(model, RequestOptions(timeoutMs = 3000)) },
        request = { method, path, body, timeout ->
            server.transport.request(method, path, body, RequestOptions(timeoutMs = timeout)).data
        },
        hide = { id ->
            varro.store.VarroStore.getInstance(project).hideSession(id)
        },
        jev = JevDecisions(JevClient(decisionProviders::apiKey), decisionProviders::directModel, decisionProviders::hasApiKey),
        native = nativeDecisions,
        apiVersion = { server.transport.apiVersion },
        permissionReader = { id ->
            val generation = server.requestGeneration() to server.url()
            val options = RequestOptions(timeoutMs = 2000, maxResponseBytes = 4 * 1024 * 1024,
                deadlineNanos = System.nanoTime() + 2_000_000_000L,
                isCancelled = { generation != (server.requestGeneration() to server.url()) })
            val session = server.transport.request("GET", "/session/${varro.server.OpenCodeV2Adapter.encode(id)}", options = options).data.asObjectOrNull()
            val directory = session.text("directory") ?: error("Cannot verify permission workspace")
            require(session.str("id") == id) { "Cannot verify permission session" }
            // Configuration depends on the path OpenCode stored, which can be another spelling. Each read has its own limit.
            fun read(path: String, limit: Int) = server.transport.request("GET", path,
                options = options.copy(directory = directory, maxResponseBytes = limit.toLong(), deadlineNanos = System.nanoTime() + 2_000_000_000L,
                    sessionLocation = id.takeIf { path == "/config" || path == "/api/agent" })).data
            ::read
        },
    )

    init {
        server.transport.backgroundJudgeModel = ::chatReviewerModel
    }

    private fun chatReviewerModel(owning: JsonObject?, options: RequestOptions): JsonObject? {
        ChatReviewerModel.route(settings.chatAutoApproveModel)?.let { return it }
        fun read(path: String) = runCatching {
            server.transport.request("GET", path, options = options).data.asObjectOrNull()
        }.getOrNull()
        ChatReviewerModel.route(read("/config").str("small_model"))?.let { return it }
        return ChatReviewerModel.fromCatalog(read("/config/providers"), owning) {
            options.checkCancelled()
            isOpenAIPro(options.directory)
        }
    }

    internal fun isOpenAIPro(directory: String?): Boolean {
        val status = providerQuotas.get("openai", null, directory)
        return status.str("status") == "available" && status.text("planName")?.trim()?.lowercase() in setOf("pro 5x", "pro 20x")
    }

    override fun judgePermission(body: JsonElement?): JsonObject = judge.judge(body)

    override fun judgeModel(providerId: String?, modelId: String?, variant: String?): JsonObject {
        return Json.obj("model" to judge.model(Json.obj("providerID" to providerId, "modelID" to modelId, "variant" to variant)))
    }

    // --- Provider quotas ------------------------------------------------------

    override fun providerLimit(providerId: String, modelId: String?): JsonObject =
        providerQuotas.get(providerId, modelId, project.guessProjectDir()?.path ?: project.basePath)

    internal fun pinnedProviderLimit(providerId: String, directory: String?): JsonObject = providerQuotas.get(providerId, null, directory)

    // --- Session diff summary -------------------------------------------------

    private val sessionSummaries = SessionSummaryService(
        apiVersion = { server.transport.apiVersion },
        readLocal = { id ->
            if (server.isAttachOnly()) null else LocalSessionSummary(LocalUsageDatabase.defaultPath(EnvironmentUtil.getEnvironmentMap()))
                .read(id, server.transport.apiVersion, server.version()?.let { varro.server.OpenCodeCli.compareVersions(it, "2.2.6") >= 0 } == true)
        },
        request = { path, options -> server.transport.request("GET", path, options = options).data },
    )

    override fun sessionDiffSummary(sessionId: String, directory: String?, revision: String?): JsonObject =
        sessionSummaries.read(sessionId, directory)

}
