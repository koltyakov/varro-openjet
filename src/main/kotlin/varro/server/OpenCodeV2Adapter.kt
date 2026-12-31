package varro.server

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import varro.protocol.*
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap

/** Semantic v1-to-v2 adaptation, shared by the webview and host helper sessions. */
internal class OpenCodeV2Adapter(
    private val wire: (String, String, JsonElement?, RequestOptions) -> OpenCodeResponse,
    private val annotations: OpenCodeV2SessionState = OpenCodeV2SessionState(),
    classifyBackgroundProcess: BackgroundClassifier? = null,
    /** Publishes a session's status, reading `/session/status` unless a status is given. */
    private val backgroundChanged: ((String, String?, JsonObject?) -> Unit)? = null,
    private val sampleTree: ((Long) -> List<ProcessSample>?)? = null,
    /** Runs status refreshes that events request off the event-stream thread. */
    private val runAsync: (Runnable) -> Unit = { backgroundRefreshes.execute(it) },
    waitForStop: (Long) -> Unit = Thread::sleep,
    private val delayGuard: (Long, Runnable) -> Unit = { delay, task ->
        java.util.concurrent.CompletableFuture.delayedExecutor(delay, java.util.concurrent.TimeUnit.MILLISECONDS, backgroundRefreshes)
            .execute(task)
    },
    private val clock: () -> Long = System::currentTimeMillis,
    /** Waits between two reads of the configured rules. */
    private val pause: (Long) -> Unit = Thread::sleep,
) {
    /** In-flight stale-wait refreshes per session; their own publication reports the result. */
    private val verifyingWaits = ConcurrentHashMap<String, Int>()
    private val permissions = ConcurrentHashMap<String, String>()
    private val forms = ConcurrentHashMap<String, JsonObject>()
    private val formResponses = ConcurrentHashMap.newKeySet<String>()
    private val childTasks = OpenCodeV2ChildTasks()
    private val stepFiles = OpenCodeV2StepFiles()
    private val runningToolTitles = java.util.concurrent.ConcurrentHashMap<String, String>()
    private val contexts = ConcurrentHashMap<String, JsonObject>()
    private val inputTypes = ConcurrentHashMap<String, String>()
    private val failures = ConcurrentHashMap<String, JsonObject>()
    private val parents = ConcurrentHashMap<String, String>()
    private val submissions = Array(64) { Any() }
    private fun submissionLock(id: String) = submissions[(id.hashCode() and Int.MAX_VALUE) % submissions.size]
    private val admissions = PromptAdmissions()
    private val deliveries = ConcurrentHashMap<String, java.util.concurrent.CompletableFuture<JsonElement?>>()
    private data class OAuthAttempt(val integration: String, val id: String, val provider: String, val directory: String?, val paste: Boolean,
        val staleCredentialID: String? = null)
    private val oauth = ConcurrentHashMap<String, OAuthAttempt>()
    private val backgroundWork = OpenCodeV2BackgroundWork(clock)
    private val backgroundJobs = OpenCodeV2BackgroundJobs(waitForStop)
    private class StopGuard(val startedAt: Long) {
        @Volatile var until = Long.MAX_VALUE
        val interrupts = java.util.concurrent.atomic.AtomicInteger()
        /** A request in progress that ends this Stop if it succeeds. */
        @Volatile var continuing: java.util.concurrent.CompletableFuture<Unit>? = null
    }
    private val stopGuards = ConcurrentHashMap<String, StopGuard>()
    @Volatile var isStopped: (String) -> Boolean = { true }
    private var backgroundGeneration = 0L
    private val backgroundServices = OpenCodeV2BackgroundServices(annotations, backgroundWork, classifyBackgroundProcess,
        backgroundChanged?.let { publish -> { id: String, directory: String? -> publish(id, directory, null) } },
        if (sampleTree == null) null else ::probeProcess)

    private fun probeProcess(shell: JsonObject, directory: String?, previous: JsonObject?, cancelled: () -> Boolean): BackgroundProbe {
        val tree = shell.long("pid")?.let { sampleTree?.invoke(it) }?.takeIf { it.isNotEmpty() } ?: return BackgroundProbe(null)
        val options = RequestOptions(directory = directory, isCancelled = cancelled, maxResponseBytes = 64 * 1024, timeoutMs = 2000)
        val endpoint = "/api/shell/${encode(requireNotNull(shell.str("id")))}/output"
        fun read(cursor: Long, limit: Int): JsonObject? {
            val output = request("GET", "$endpoint?cursor=$cursor&limit=$limit", null, options).data.asObjectOrNull().obj("data")
            val size = output.num("size") ?: return null
            val end = output.num("cursor") ?: return null
            return output?.takeIf { size in 0.0..9_007_199_254_740_991.0 && size % 1 == 0.0 &&
                end in 0.0..size && end % 1 == 0.0 && it.bool("truncated") != null && it.str("output") != null }
        }
        val size = read(0, 1).long("size") ?: return BackgroundProbe(null)
        val tail = read(maxOf(0, size - 4096), 4096) ?: return BackgroundProbe(null)
        return BackgroundProbe.compare(tree, tail.long("size")!!, tail.str("output")!!.takeLast(4096), previous, System.currentTimeMillis())
    }
    @Volatile private var apiCapabilities: OpenCodeApiCapabilities? = null
    @Volatile private var nativeModelExclusions = false
    @Volatile private var nativeChatCatalog = false
    @Volatile private var steeringResumeKeepsQueue = false
    private val cyberModel = Regex("^gpt-\\d+(?:\\.\\d+)?-cyber(?:-|$)")

    fun setServerVersion(version: String?) {
        backgroundJobs.setServerVersion(version)
        val release = version?.let { Regex("\\d+\\.\\d+\\.\\d+(?:-[0-9A-Za-z.-]+)?").find(it)?.value }
        val comparison = release?.let { OpenCodeCli.compareVersions(it, "2.1.2") }
        nativeModelExclusions = comparison != null && (comparison > 0 || (comparison == 0 && '-' !in release))
        val catalogComparison = release?.let { OpenCodeCli.compareVersions(it, "2.2.0") }
        nativeChatCatalog = catalogComparison != null && (catalogComparison > 0 || (catalogComparison == 0 && '-' !in release))
        steeringResumeKeepsQueue = release?.let { OpenCodeCli.compareVersions(it, "2.6.5") < 0 } == true
    }

    fun reset() {
        stopGuards.clear()
        stepFiles.reset()
        runningToolTitles.clear()
        synchronized(backgroundWork) { backgroundGeneration++; backgroundJobs.reset(); backgroundWork.reset() }
        nativeChatCatalog = false; nativeModelExclusions = false; steeringResumeKeepsQueue = false; apiCapabilities = null; childTasks.reset(); backgroundServices.reset(); permissions.clear(); forms.clear(); contexts.clear(); inputTypes.clear(); failures.clear(); parents.clear(); oauth.clear()
    }

    fun events(event: JsonObject): List<JsonObject> {
        val type = event.str("type").orEmpty()
        if (type == "server.connected") { apiCapabilities = null; backgroundJobs.reconnect() }
        val data = event.obj("data") ?: return emptyList()
        childTasks.observe(type, data)
        observeToolTitle(type, data)
        val stepPart = stepFiles.observe(type, data, event.long("created"))
        if (type in setOf("shell.exited", "shell.deleted")) data.str("id")?.let(backgroundServices::forget)
        val eventDirectory = event.obj("location").str("directory")
        backgroundWork.observe(type, data, eventDirectory)
        val sessionID = data.str("sessionID")
        if (sessionID != null) guardStop(type, sessionID, data, event.long("created"))
        sessionID?.let(backgroundWork::takeVerification)?.let { verifyBackgroundWait(sessionID, it.directory ?: eventDirectory) }
        val context = sessionID?.let { id -> contexts.compute(id) { _, old -> (old?.deepCopy() ?: Json.obj()).apply {
            (event.obj("location") ?: data.obj("location")).str("directory")?.let { addProperty("directory", it) }
            if (type == "session.agent.selected") add("agent", data.get("agent"))
            if (type == "session.model.selected" && OpenCodeV2Projection.modelRef(data.obj("model")) != null) add("model", data.get("model"))
            if (type == "session.inbox.enqueued") data.str("inboxID")?.let {
                val item = data.obj("item")
                inputTypes[it] = if (item.str("type") == "synthetic" && OpenCodeV2Projection.goalKickoff(item.obj("payload")))
                    "user" else item.str("type").orEmpty()
            }
            if (type == "session.inbox.delivered") data.str("inboxID")?.let {
                deliveries["$id:$it"]?.complete(null)
                if (inputTypes.remove(it) == "user") { addProperty("parentID", it); addProperty("hasAssistant", false) }
            }
            if (type == "session.step.started") addProperty("hasAssistant", true)
            if (type.startsWith("session.execution.")) {
                remove("executionEndedAt")
                if (type == "session.execution.succeeded") event.long("created")?.let { addProperty("executionEndedAt", it) }
            }
            if (type == "session.execution.failed") event.str("id")?.let { failures[it.replaceFirst("evt_", "msg_")] = deepCopy().apply { add("error", data.get("error")) } }
        } } } ?: Json.obj()
        if (type == "permission.asked" && sessionID != null) data.str("id")?.let { permissions[it] = sessionID }
        if (type == "permission.replied") data.str("requestID")?.let(permissions::remove)
        if (type == "form.created") data.obj("form")?.takeIf { it.str("sessionID") != "global" }?.let { form -> form.str("id")?.let { forms[it] = form } }
        if (type in setOf("form.replied", "form.cancelled")) data.str("id")?.let(forms::remove)
        for (map in listOf(contexts, failures)) while (map.size > 4096) map.keys.firstOrNull()?.let(map::remove)
        while (inputTypes.size > 4096) inputTypes.keys.firstOrNull()?.let(inputTypes::remove)
        val projected = OpenCodeV2Events.project(event, context.deepCopy().apply {
            addProperty("backgroundPending", sessionID?.let(backgroundWork::isWaiting) == true)
            add("backgroundStartedAt", Json.toElement(sessionID?.let(backgroundWork::startedAt)))
            val work = sessionID?.let(backgroundWork::describe)
            add("backgroundCommand", Json.toElement(work?.command))
            work?.kind?.let { addProperty("backgroundKind", it) }
            work?.childSessionID?.let { addProperty("backgroundSessionID", it) }
            addProperty("backgroundServices", sessionID?.let(backgroundWork::serviceCount) ?: 0)
            sessionID?.let(backgroundServices::stuckReason)?.let { addProperty("backgroundStuck", it) }
        })
        if (stepPart == null || projected.isEmpty()) return projected
        return listOf(Json.obj("id" to "${event.str("id")}:step-files", "type" to "message.part.updated",
            "workspaceDirectory" to projected.first().get("workspaceDirectory"),
            "properties" to Json.obj("part" to stepPart, "timestamp" to event.get("created")))) + projected
    }

    private fun observeToolTitle(type: String, data: JsonObject) {
        val key = listOf("sessionID", "assistantMessageID", "id").map { data.str(it) ?: return }.joinToString(":")
        if (type == "session.tool.progress") OpenCodeV2Projection.toolTitle(data.get("metadata"))?.let { runningToolTitles[key] = it }
        if (type in setOf("session.tool.success", "session.tool.failed", "session.tool.called")) runningToolTitles.remove(key)
        while (runningToolTitles.size > 4096) runningToolTitles.keys.firstOrNull()?.let(runningToolTitles::remove)
    }

    /** Saved messages omit tool progress, so a refresh would otherwise drop a running tool's title. */
    private fun addRunningToolTitles(message: JsonObject) {
        if (runningToolTitles.isEmpty()) return
        message.arr("parts").orEmpty().forEach { entry ->
            val part = entry.asObjectOrNull()
            val state = part.obj("state")?.takeIf { part.str("type") == "tool" && it.str("status") == "running" } ?: return@forEach
            runningToolTitles["${part.str("sessionID")}:${part.str("messageID")}:${part.str("callID")}"]?.let { state.addProperty("title", it) }
        }
    }

    /** Server time the session's latest turn succeeded, until another one starts. */
    fun executionEndedAt(sessionID: String): Long? = contexts[sessionID].long("executionEndedAt")

    fun backgroundServiceCount(sessionID: String) = backgroundWork.serviceCount(sessionID)

    fun request(method: String, path: String, body: JsonElement?, options: RequestOptions): OpenCodeResponse {
        options.checkCancelled()
        val route = path.substringBefore('?')
        val query = path.substringAfter('?', "").split('&').filter { it.isNotEmpty() }.associate {
            decode(it.substringBefore('=')) to decode(it.substringAfter('=', ""))
        }
        // V2 instruction discovery expects the filesystem's uppercase Windows drive letter.
        val directory = (query["directory"] ?: options.directory)?.replace(Regex("^[a-z]:[\\\\/]")) { it.value.uppercase() }
        val input = body.asObjectOrNull() ?: Json.obj()
        fun scoped(target: String) = target + if (directory == null) "" else "${if ('?' in target) '&' else '?'}location%5Bdirectory%5D=${encode(directory)}"
        fun raw(verb: String, target: String, payload: JsonElement? = null): JsonElement? {
            options.checkCancelled()
            // Setup, history and /wait must never run the final prompt admission check.
            return wire(verb, target, payload, options.copy(unscoped = true, captureNextCursor = false, beforePrompt = null)).data
        }
        fun data(verb: String, target: String, payload: JsonElement? = null): JsonElement {
            val result = raw(verb, target, payload).asObjectOrNull()
            return result?.get("data") ?: error("Invalid OpenCode v2 response for ${target.substringBefore('?')}")
        }
        fun configEntries(target: String): List<JsonElement> = raw("GET", target).let { it.asArrayOrNull() ?: it.asObjectOrNull().arr("data") }
            ?.toList() ?: error("Invalid OpenCode v2 configuration response")
        /** Auto rules would lift configured denials, so the denials have to follow them. */
        fun sessionRules(permission: JsonElement?, location: String? = directory): List<varro.host.NativePermissionRule> {
            val rules = AutoPermissionRules.native(permission)
            if (AutoPermissionRules.findAuto(rules) < 0) return rules
            val search = location?.let { "?location%5Bdirectory%5D=${encode(it)}" }.orEmpty()
            val deadline = clock() + CONFIGURED_RULES_WAIT_MS
            try {
                while (true) {
                    // Before the agents: a plugin list that is complete now covers the agents read after it.
                    val plugins = objects(data("GET", "/api/plugin$search"))
                    val config = configEntries("/api/config$search")
                    val agents = AutoPermissionRules.agents(objects(data("GET", "/api/agent$search")))
                    if (AutoPermissionRules.hasConfigured(agents, plugins, config))
                        return AutoPermissionRules.add(rules, AutoPermissionRules.carried(agents))
                    check(clock() < deadline) { "OpenCode did not add the configured rules to its agents in time" }
                    pause(CONFIGURED_RULES_RETRY_MS)
                }
            } catch (stopped: InterruptedException) { throw stopped }
            catch (failure: Exception) {
                options.checkCancelled()
                throw IllegalStateException("Could not read the deny rules in your OpenCode config, so Auto approve was not applied. Try again.", failure)
            }
        }
        fun result(value: Any?) = OpenCodeResponse(Json.toElement(value))
        if (method == "GET" && route == "/openapi.json") return result(raw("GET", "/openapi.json"))
        if (route.startsWith("/api/")) return result(raw(method, scoped(path), body))
        when (route) {
            "/global/health" -> return result(Json.obj("healthy" to true, "version" to raw("GET", "/api/info").asObjectOrNull().str("version")))
            "/global/dispose" -> { raw("POST", "/api/location/reload", Json.obj()); return result(true) }
            "/instance/dispose" -> { raw("DELETE", scoped("/api/debug/location")); return result(true) }
            "/config", "/global/config" -> {
                require(method == "GET") { "OpenCode v2 configuration updates must target a configuration file" }
                val entries = configEntries(scoped("/api/config"))
                val config = Json.obj()
                entries.forEach { it.asObjectOrNull().obj("info")?.let { entry -> merge(config, entry) } }
                val agents = Json.obj()
                config.obj("agents")?.entrySet()?.forEach { (name, value) -> value.asObjectOrNull()?.let { agent -> agents.add(name, agent.deepCopy().apply {
                    addProperty("model", legacyModel(agent.get("model"))); add("prompt", agent.get("system"))
                    if (agent.hasNonNull("permissions")) add("permission", OpenCodeV2Projection.legacyRules(agent.get("permissions")))
                    else remove("permission")
                }) } }
                config.addProperty("model", legacyModel(config.get("model")))
                config.add("agent", agents); config.add("small_model", agents.obj("title")?.get("model"))
                config.add("provider", config.get("providers")); config.add("command", config.get("commands"))
                config.add("permission", OpenCodeV2Projection.legacyRules(config.get("permissions")))
                config.obj("compaction")?.let { it.add("reserved", it.get("buffer")) }
                return result(config)
            }
            "/agent" -> {
                var native = objects(data("GET", scoped("/api/agent")))
                for (read in 1 until EMPTY_AGENT_CATALOG_READS) {
                    if (native.isNotEmpty()) break
                    Thread.sleep(EMPTY_AGENT_CATALOG_RETRY_MS)
                    native = objects(data("GET", scoped("/api/agent")))
                }
                val agents = native.map(OpenCodeV2Projection::agent).toMutableList()
                val config = request("GET", "/config", null, options).data.asObjectOrNull()
                config.obj("agent")?.entrySet()?.forEach { (name, value) -> value.asObjectOrNull()?.let { agent ->
                    val existing = agents.firstOrNull { it.str("name") == name }
                    val resolvedModel = existing?.get("model")
                    agents.remove(existing)
                    if (agent.bool("disabled") != true) agents.add((existing ?: Json.obj("mode" to "primary", "hidden" to false)).apply {
                        agent.entrySet().forEach { add(it.key, it.value) }; addProperty("name", name)
                        val model = OpenCodeV2Projection.modelRef(agent.get("model"))
                        if (model != null) add("model", model.apply { add("modelID", get("id")) })
                        else if (resolvedModel != null) add("model", resolvedModel)
                        else remove("model")
                    })
                } }
                return result(agents)
            }
            "/provider", "/config/providers" -> return result(providers(route, directory, options))
            "/provider/auth" -> {
                val integrations = objects(data("GET", scoped("/api/integration")))
                val providers = objects(data("GET", scoped("/api/provider")))
                val methods = Json.obj()
                integrations.forEach { methods.add(it.str("id"), authMethods(it)) }
                providers.forEach { provider -> methods.add(provider.str("id"), authMethods(integrations.firstOrNull {
                    it.str("id") == (provider.str("integrationID") ?: provider.str("id")) })) }
                return result(methods)
            }
            "/model/default" -> {
                val config = request("GET", "/config", null, options).data.asObjectOrNull()
                val model = OpenCodeV2Projection.modelRef(config?.get("model")) ?: data("GET", scoped("/api/model/default")).asObjectOrNull()
                return result(model?.let { Json.obj("providerID" to it.get("providerID"), "modelID" to it.get("id"), "variant" to it.get("variant")) })
            }
            "/session/status" -> {
                val (version, generation) = synchronized(backgroundWork) { backgroundWork.snapshotVersion() to backgroundGeneration }
                val active = data("GET", "/api/session/active").asObjectOrNull() ?: error("Invalid OpenCode v2 active sessions")
                val shells = objects(data("GET", scoped("/api/shell")))
                val jobs = backgroundJobs.read({ data("GET", it) }, directory)
                val nativeShells = jobs?.values.orEmpty().flatten().filter { it.str("kind") == "shell" }
                val choices = (shells.mapNotNull { it.obj("metadata").str("sessionID") } + nativeShells.mapNotNull { it.str("sessionID") })
                    .distinct().associateWith(backgroundServices::read)
                val persistentIDs = mutableSetOf<String>()
                val serviceIDs = mutableSetOf<String>()
                for (job in nativeShells) {
                    val id = job.str("shellID")!!
                    if (job.bool("persistent") == true) persistentIDs.add(id)
                    if (choices[job.str("sessionID")].isShellService(id, id in persistentIDs)) serviceIDs.add(id)
                }
                for (shell in shells) {
                    val id = shell.str("id") ?: continue
                    val metadata = shell.obj("metadata")
                    if (metadata.bool("persistent") == true) persistentIDs.add(id)
                    if (choices[metadata.str("sessionID")].isShellService(id, id in persistentIDs)) serviceIDs.add(id)
                }
                val (previouslyWaiting, waiting) = synchronized(backgroundWork) {
                    options.checkCancelled()
                    check(generation == backgroundGeneration) { "OpenCode background status was reset" }
                    backgroundWork.waitingIDs() to backgroundWork.reconcile(shells, active.keySet(), directory, version, serviceIDs, jobs)
                }
                // No server event announces that a wait ended, so publish it to views other than this caller.
                for (id in previouslyWaiting) {
                    if (id in waiting || active.has(id) || verifyingWaits.containsKey(id)) continue
                    notifyBackgroundChange(id, directory, Json.obj("type" to "idle").apply {
                        val count = backgroundWork.serviceCount(id)
                        if (count > 0) addProperty("backgroundServices", count)
                    })
                }
                shells.forEach { shell ->
                    val saved = choices[shell.obj("metadata").str("sessionID")] ?: return@forEach
                    backgroundServices.review(shell, directory, saved, shell.str("id") in persistentIDs)
                }
                fun status(id: String, type: String) = Json.obj("type" to type).apply {
                    val count = backgroundWork.serviceCount(id)
                    if (count > 0) addProperty("backgroundServices", count)
                }
                return result(Json.obj().apply {
                active.entrySet().forEach { (id, status) ->
                    require(status.asObjectOrNull().str("type") == "running") { "Invalid OpenCode v2 active status" }
                    add(id, status(id, "busy"))
                }
                waiting.forEach { id -> add(id, status(id, "busy").apply {
                     addProperty("background", true)
                    backgroundServices.stuckReason(id)?.let { addProperty("backgroundStuck", it) }
                    backgroundWork.startedAt(id)?.let { addProperty("backgroundStartedAt", it) }
                    val work = backgroundWork.describe(id)
                    work.command?.let { addProperty("backgroundCommand", it) }
                    work.kind?.let { addProperty("backgroundKind", it) }
                    work.childSessionID?.let { addProperty("backgroundSessionID", it) }
                }) }
                backgroundWork.serviceSessionIDs().filter { it !in active.keySet() && it !in waiting }.forEach {
                    add(it, status(it, "idle"))
                }
                })
            }
            "/session", "/experimental/session" -> if (method == "GET") {
                val params = query.filterKeys { it in setOf("limit", "search", "parentID", "cursor", "order") }.toMutableMap()
                // Legacy archived=true means *include* archived rows, unlike the native filter.
                if (query["archivedOnly"] == "true" && capabilities(options).sessionArchiving) params["archived"] = "true"
                val project = options.sessionProjectID ?: if (query["scope"] == "project" && directory != null)
                    raw("GET", scoped("/api/location")).asObjectOrNull().obj("project").text("id") else null
                if (project != null) params["project"] = project
                else if (route == "/session" && directory != null) params["directory"] = directory
                if (query["roots"] == "true") params["parentID"] = "null"
                val response = raw("GET", withQuery("/api/session", params)).asObjectOrNull() ?: error("Invalid OpenCode v2 session list")
                val rows = response.arr("data") ?: error("Invalid OpenCode v2 session list")
                val filter = options.sessionDirectoryFilter
                val inventory = options.sessionDirectoriesOnly
                // A short native page can still have a cursor. A full page filtered to zero must advance.
                val end = (inventory || filter != null) && rows.size() < (params["limit"]?.toIntOrNull() ?: 0)
                val next = if (options.captureNextCursor && !end) response.obj("cursor").str("next") else null
                val items = rows.mapNotNull { row ->
                    options.checkCancelled()
                    val value = row.asObjectOrNull() ?: error("Invalid OpenCode v2 session")
                    val folder = value.obj("location").text("directory")
                    when {
                        inventory -> Json.obj("id" to value.get("id"), "directory" to folder, "projectID" to value.get("projectID"),
                            "parentID" to value.get("parentID"), "metadata" to value.get("metadata"))
                        filter != null && (folder == null || !filter(folder, value.text("projectID"))) -> null
                        else -> session(value, options)
                    }
                }
                return OpenCodeResponse(Json.array(items), next)
            } else if (method == "POST") {
                val payload = Json.obj("title" to input.get("title"), "id" to input.get("id"), "metadata" to input.get("metadata"),
                    "model" to OpenCodeV2Projection.modelRef(input.get("model")), "agent" to input.get("agent"),
                    "location" to directory?.let { Json.obj("directory" to it) })
                if (input.hasNonNull("permission")) payload.add("permissions", AutoPermissionRules.toJson(sessionRules(input.get("permission"))))
                val created = data("POST", "/api/session", payload).asJsonObject
                input.str("parentID")?.let { annotations.update(created.str("id")!!, Json.obj("parentID" to it), checkCancelled = options::checkCancelled) }
                return result(session(created, options))
            }
            "/permission" -> {
                val pending = objects(data("GET", scoped("/api/permission/request")))
                pending.forEach { permissions[it.str("id")!!] = it.str("sessionID")!! }
                return result(pending.map(OpenCodeV2Projection::permission))
            }
            "/question" -> {
                // MCP forms belong to a location, not a session. Leave them for a location-aware client.
                val pending = objects(data("GET", scoped("/api/form"))).filter { it.str("sessionID") != "global" }
                pending.forEach { forms[it.str("id")!!] = it }
                return result(pending.map(OpenCodeV2Projection::form))
            }
            "/command" -> {
                // Only the native registry knows command precedence and delegation mode.
                val commands = objects(data("GET", scoped("/api/command"))).map {
                    Json.obj("name" to it.get("name"), "description" to it.str("description").orEmpty(),
                        "source" to "command", "template" to "", "hints" to JsonArray())
                }
                val skills = objects(data("GET", scoped("/api/skill"))).filter { skill -> commands.none { it.str("name") == skill.str("id") } }.map {
                    Json.obj("name" to it.get("id"), "description" to it.str("description").orEmpty(),
                        "source" to "skill", "template" to it.get("content"), "hints" to JsonArray())
                }
                return result(commands + skills)
            }
            "/experimental/worktree" -> if (method == "GET") {
                val projectID = query["projectID"]?.takeIf { it.isNotBlank() } ?: error("Worktree inventory requires a project ID")
                return result(raw("GET", "/api/worktree?projectID=${encode(projectID)}"))
            } else if (method == "DELETE") {
                // Never force: OpenCode then refuses to remove a worktree with uncommitted changes.
                val projectID = query["projectID"]?.takeIf { it.isNotBlank() } ?: error("Worktree removal requires a project ID")
                val target = input.str("directory") ?: error("Worktree removal requires a directory")
                raw("DELETE", "/api/worktree", Json.obj("projectID" to projectID, "directory" to target, "force" to false))
                return result(true)
            }
            "/experimental/worktree/refresh" -> if (method == "POST") {
                val projectID = query["projectID"]?.takeIf { it.isNotBlank() } ?: error("Worktree refresh requires a project ID")
                raw("POST", "/api/worktree/refresh", Json.obj("projectID" to projectID))
                return result(true)
            }
            "/project" -> if (method == "GET") return result(raw("GET", "/api/project"))
            "/skill", "/vcs", "/vcs/status" -> return result(data("GET", scoped("/api$route")))
            "/project/current", "/path" -> {
                val location = raw("GET", scoped("/api/location")).asObjectOrNull() ?: error("Invalid OpenCode location")
                val project = location.obj("project") ?: Json.obj()
                return result(if (route == "/project/current") project.deepCopy().apply { add("worktree", get("directory")) }
                    else Json.obj("directory" to location.get("directory"), "worktree" to project.get("directory"), "config" to "", "state" to ""))
            }
            "/mcp" -> return result(Json.obj().apply { objects(data("GET", scoped("/api/mcp"))).forEach { add(it.str("name"), it.get("status")) } })
            "/lsp", "/experimental/workspace/status" -> return result(JsonArray())
        }
        Regex("^/(permission|question)/([^/]+)/(reply|reject)$").matchEntire(route)?.let { match ->
            val id = decode(match.groupValues[2])
            if (match.groupValues[1] == "permission") {
                if (!permissions.containsKey(id)) request("GET", "/permission", null, options)
                val owner = permissions[id] ?: error("OpenCode permission request is no longer pending")
                raw("POST", "/api/session/${encode(owner)}/permission/${encode(id)}/reply", Json.obj("decision" to input.get("reply")).apply {
                    permissionReplyMessage(input.str("reply"), input.get("message"))?.let { addProperty("message", it) }
                })
                permissions.remove(id)
            } else {
                if (!forms.containsKey(id)) request("GET", "/question", null, options)
                val form = forms[id] ?: error("OpenCode question is no longer pending")
                val target = "/api/session/${encode(form.str("sessionID")!!)}/form/${encode(id)}"
                check(formResponses.add(id)) { "A response to this native form is already in progress" }
                try {
                    if (match.groupValues[3] == "reject") raw("DELETE", target)
                    else raw("POST", "$target/reply", Json.obj("answer" to OpenCodeV2Forms.answer(input, form)))
                    forms.remove(id, form)
                } finally {
                    formResponses.remove(id)
                }
            }
            return result(true)
        }
        Regex("^/session/([^/]+)(?:/(.*))?$").matchEntire(route)?.let { match ->
            val id = decode(match.groupValues[1]); val endpoint = "/api/session/${encode(id)}"; val action = match.groupValues[2]
            if (action == "followup-usage" && method == "GET") {
                require(body == null) { "Follow-up usage does not accept a body" }
                val usage = OpenCodeV2FollowupUsage.read(
                    readInbox = { data("GET", "$endpoint/inbox").asArrayOrNull() ?: error("Invalid OpenCode v2 session inbox") },
                    readPage = { cursor -> raw("GET", if (cursor == null) "$endpoint/message?limit=200&order=desc"
                        else "$endpoint/message?limit=200&cursor=${encode(cursor)}").asObjectOrNull() ?: error("Invalid OpenCode v2 message page") },
                    maxBytes = options.maxResponseBytes,
                )
                options.checkCancelled()
                return result(usage)
            }
            if (method == "GET" && action in setOf("context-usage", "context-raw")) {
                val target = "/api/experimental/session/${encode(id)}/context"
                return result(data("GET", if (action == "context-usage") "$target/usage?topItems=8&includeText=false"
                    else "$target/raw?includePrompt=${query["includePrompt"] == "true"}"))
            }
            if (action == "goal" && method == "GET") {
                val response = raw("POST", scoped("/api/rpc/opencode.goal/get"), Json.obj("input" to Json.obj("sessionID" to id))).asObjectOrNull()
                options.checkCancelled()
                if (response?.get("output")?.isJsonNull == true) return result(null)
                return result(SessionGoal.parse(response?.get("output")) ?: error("Invalid OpenCode goal response"))
            }
            if ((action == "child-task-controls" && method == "GET") ||
                (action in setOf("interrupt-child", "background-parent") && method == "POST")) {
                require(body == null) { "Child task controls do not accept a body" }
                return result(childTasks.request(id, action, directory, options, ::raw))
            }
            if (method == "POST" && action == "side-question") {
                val prompt = OpenCodeV2SideQuestions.prompt(input)
                val canonical = data("GET", endpoint).asObjectOrNull()
                val sessionDirectory = canonical.obj("location").str("directory")
                check(canonical.str("id") == id && sessionDirectory != null &&
                    (directory == null || WorkspacePaths.isSame(sessionDirectory, directory))) {
                    "Conversation location changed. Reopen it before asking a side question."
                }
                val traced = varro.host.PromptTrace(::request).prompt("side-question", prompt, options.copy(directory = directory), id)
                val generated = data("POST", "$endpoint/generate", Json.obj("prompt" to traced))
                options.checkCancelled()
                return result(OpenCodeV2SideQuestions.answer(generated))
            }
            if (method == "GET" && action == "side-threads")
                return result(if (capabilities(options).sideThreads) data("GET", "/api/experimental/session/${encode(id)}/side") else JsonArray())
            if (method == "GET" && action == "background-process") {
                val choices = backgroundServices.read(id)
                return result(objects(data("GET", scoped("/api/shell"))).filter { it.obj("metadata").str("sessionID") == id }.map { shell ->
                    Json.obj().apply {
                        for (key in listOf("id", "status", "cwd", "pid", "exit", "signal", "time")) if (shell.hasNonNull(key)) add(key, shell.get(key))
                        addProperty("command", shell.str("command")?.take(16 * 1024).orEmpty())
                        shell.obj("metadata").str("callID")?.let { addProperty("callID", it) }
                        if (choices.isShellService(shell.str("id").orEmpty(), shell.obj("metadata").bool("persistent") == true))
                            addProperty("service", true)
                        else if (shell.str("status") == "running")
                            choices.obj("stuck:${shell.str("id")}").text("reason")?.let { addProperty("stuck", it) }
                    }
                })
            }
            Regex("^background-process/([^/]+)(/output)?$").matchEntire(action)?.let { process ->
                val shellID = decode(process.groupValues[1])
                val output = process.groupValues[2].isNotEmpty()
                require((output && method == "GET") || (!output && method in setOf("PATCH", "DELETE"))) { "Unsupported background process operation" }
                val service = if (method == "PATCH") input.bool("service") ?: error("Background process service must be a boolean") else false
                val cursor = query["cursor"]
                require(cursor == null || (Regex("[0-9]+").matches(cursor) && cursor.toLongOrNull()?.let { it <= 9_007_199_254_740_991L } == true)) { "Invalid background output cursor" }
                val target = "/api/shell/${encode(shellID)}"
                val shell = data("GET", scoped(target)).asObjectOrNull() ?: error("Invalid background process")
                check(shell.str("id") == shellID && shell.obj("metadata").str("sessionID") == id) { "404 Background process not found" }
                if (method == "DELETE") {
                    // Deleting a shell while its native job is running reports a failure to the agent.
                    if (!backgroundJobs.cancelShellJob(id, shellID, { data("GET", it) }, { raw("POST", it, Json.obj()) }))
                        raw("DELETE", scoped(target))
                    backgroundServices.forget(shellID)
                    backgroundWork.observe("shell.deleted", Json.obj("id" to shellID), directory)
                    notifyBackgroundChange(id, directory)
                    return result(true)
                }
                if (method == "PATCH") {
                    check(shell.str("status") == "running") { "Background process is no longer running" }
                    backgroundServices.setService(shell, id, directory, service, options::checkCancelled)
                    notifyBackgroundChange(id, directory)
                    return result(true)
                }
                fun outputAt(offset: String, limit: Int) = data("GET", scoped("$target/output?cursor=$offset&limit=$limit")).asObjectOrNull()
                    ?: error("Invalid background process output")
                val first = outputAt(cursor ?: "0", if (cursor == null) 1 else 64 * 1024)
                if (cursor != null) return result(first)
                val size = first.num("size")?.takeIf { it.isFinite() && it >= 0 && it <= 9_007_199_254_740_991.0 && it % 1 == 0.0 }?.toLong()
                    ?: error("Invalid background process output size")
                val start = maxOf(0L, size - 64 * 1024)
                return result(outputAt(start.toString(), 64 * 1024).apply { addProperty("truncated", start > 0 || bool("truncated") == true) })
            }
            if (action.isEmpty()) when (method) {
                "GET" -> return result(session(data("GET", endpoint).asJsonObject, options))
                "DELETE" -> { raw("DELETE", endpoint); annotations.remove(id); return result(true) }
                "PATCH" -> {
                    val time = input.obj("time")
                    val changesArchive = time?.has("archived") == true
                    require(!changesArchive || !time.hasNonNull("archived") ||
                        time.num("archived")?.isFinite() == true) { "Invalid session archive timestamp" }
                    val nativeArchive = changesArchive && capabilities(options).sessionArchiving
                    var permissions = if (input.has("permission")) AutoPermissionRules.native(input.get("permission")) else null
                    if (permissions != null && AutoPermissionRules.findAuto(permissions) >= 0) {
                        val stored = data("GET", endpoint).asJsonObject
                        permissions = sessionRules(input.get("permission"), stored.obj("location").str("directory"))
                            // Every send refreshes these rules. Most of the time nothing changed.
                            .takeUnless { AutoPermissionRules.isStored(it, stored.arr("permissions")) }
                    }
                    if (input.has("title") || permissions != null || nativeArchive) raw("PATCH", endpoint, Json.obj().apply {
                        if (input.has("title")) add("title", input.get("title"))
                        permissions?.let { add("permissions", AutoPermissionRules.toJson(it)) }
                        if (nativeArchive) addProperty("archived", time.hasNonNull("archived"))
                    })
                    val patch = Json.obj()
                    if (input.has("metadata")) patch.add("metadata", input.get("metadata"))
                    time?.deepCopy()?.let {
                        if (nativeArchive) it.remove("archived")
                        if (it.size() > 0) patch.add("time", it)
                    }
                    if (patch.size() > 0) annotations.update(id, patch, checkCancelled = options::checkCancelled)
                    return result(session(data("GET", endpoint).asJsonObject, options))
                }
            }
            if (method == "POST" && action in setOf("summarize", "unrevert")) stopGuards.remove(id)
            when (action) {
                "children" -> {
                    val children = JsonArray()
                    val limit = if (options.captureNextCursor) query["limit"]?.toIntOrNull()?.coerceIn(1, 1000) ?: 1000 else 1000
                    val list = "/api/session?parentID=${encode(id)}&limit=$limit"
                    val seen = mutableSetOf<String>()
                    var cursor: String? = query["cursor"].takeIf { options.captureNextCursor }
                    do {
                        val page = raw("GET", list + (cursor?.let { "&cursor=${encode(it)}" } ?: "")).asObjectOrNull()
                        val records = objects(page?.get("data"))
                        check(children.size() + records.size <= 10_000) { "Session tree is too large" }
                        records.forEach { children.add(session(it, options)) }
                        cursor = page.obj("cursor").str("next")?.takeIf { records.isNotEmpty() && (!options.captureNextCursor || records.size >= limit) }
                        if (options.captureNextCursor) return OpenCodeResponse(children, cursor)
                        check(cursor == null || records.isNotEmpty() && seen.add(cursor)) { "Invalid child session cursor" }
                    } while (cursor != null)
                    return result(children)
                }
                "message" -> if (method == "GET") return messages(id, directory, query, options)
                "abort" -> {
                    val hold = input.bool("hold") == true
                    return admissions.reserveStop(id, options.isCancelled).run(options::checkCancelled, whole = hold) {
                        if (hold || backgroundWork.isWaiting(id)) {
                            val guard = StopGuard(clock())
                            stopGuards.entries.removeIf { it.value.until < guard.startedAt }
                            stopGuards[id] = guard
                            // The Stop may not have reached the shared file, so only its removal means something.
                            val shared = isStopped(id)
                            try {
                                backgroundJobs.stopSession(id, backgroundWork, backgroundServices::read,
                                    { data("GET", it) }, { raw("POST", it, Json.obj()) },
                                    { raw("DELETE", scoped("/api/shell/${encode(it)}")) },
                                    continued = {
                                        guard.continuing?.join()
                                        if (shared && !isStopped(id)) stopGuards.remove(id, guard)
                                        stopGuards[id] !== guard
                                    })
                            } finally { guard.until = clock() + 30_000 }
                        } else raw("POST", "$endpoint/interrupt?resume=false", Json.obj())
                        result(true)
                    }
                }
                "summarize" -> { raw("POST", "$endpoint/compact", Json.obj()); return result(true) }
                "resume-steering" -> if (method == "POST") {
                    val inbox = data("GET", "$endpoint/inbox").asArrayOrNull() ?: error("Invalid OpenCode v2 session inbox")
                    val pending = inbox.firstOrNull { it.asObjectOrNull().str("type") == "user" && it.asObjectOrNull().str("delivery") == "steer" }
                        .asObjectOrNull() ?: return result(false)
                    check(pending.text("id") != null) { "Invalid OpenCode v2 steering message id" }
                    // Since 2.6.5, interrupt?resume=true also runs queued prompts after steering.
                    // Only resume a mixed inbox on servers known to keep those prompts parked.
                    check(steeringResumeKeepsQueue || inbox.none {
                        it.asObjectOrNull().str("type") == "user" && it.asObjectOrNull().str("delivery") == "queue"
                    }) {
                        "Cannot resume steering separately while OpenCode has queued prompts. Review and clear the queue in OpenCode, then retry."
                    }
                    continueWith(id) { raw("POST", "$endpoint/interrupt?resume=true", Json.obj()) }
                    return result(true)
                }
                "fork" -> return result(session(data("POST", "$endpoint/fork", Json.obj("before" to input.get("messageID"))).asJsonObject, options))
                "revert" -> { raw("POST", "$endpoint/revert/stage", Json.obj("messageID" to input.get("messageID"), "files" to true)); return result(session(data("GET", endpoint).asJsonObject, options)) }
                "unrevert" -> return synchronized(submissionLock(id)) {
                    val inbox = data("GET", "$endpoint/inbox").asArrayOrNull() ?: error("Invalid OpenCode v2 session inbox")
                    val notice = inbox.singleOrNull().asObjectOrNull()
                    if (notice?.str("type") == "synthetic" && notice.str("id") == "msg_fork_notice_$id") {
                        // Clearing a revert wakes V2. Keep a lone parked fork notice out of that wake,
                        // then restore it even if the originating view has closed.
                        val payload = notice.obj("payload")?.deepCopy() ?: error("Invalid OpenCode fork notice")
                        require(payload.str("text") != null) { "Invalid OpenCode fork notice" }
                        payload.add("id", notice.get("id"))
                        if (notice.has("delivery")) payload.add("delivery", notice.get("delivery"))
                        payload.addProperty("resume", false)
                        options.checkCancelled()
                        val redo = options.copy(unscoped = true, captureNextCursor = false, isCancelled = { false }, deadlineNanos = null)
                        wire("DELETE", "$endpoint/inbox/${encode(notice.str("id")!!)}", null, redo)
                        try {
                            wire("DELETE", "$endpoint/revert", null, redo)
                            wire("POST", "/api/experimental/session/${encode(id)}/wait", Json.obj(), redo)
                        } finally {
                            wire("POST", "$endpoint/synthetic", payload, redo)
                        }
                    } else raw("DELETE", "$endpoint/revert")
                    result(session(data("GET", endpoint).asJsonObject, options))
                }
                "revert-commit" -> { raw("POST", "$endpoint/revert/commit", Json.obj()); return result(session(data("GET", endpoint).asJsonObject, options)) }
                "diff" -> {
                    // V2 anchors a turn diff on one of its user messages, while callers usually
                    // name the assistant reply. Only an unspecified message means the newest turn.
                    val messageID = query["messageID"]
                    var from = messageID
                    if (messageID != null) {
                        val messages = objects(data("GET", "$endpoint/message?limit=$DIFF_ANCHOR_SCAN_LIMIT&order=desc"))
                        val index = messages.indexOfFirst { it.str("id") == messageID }
                        // An older message outside the scanned page is passed through unchanged.
                        if (index >= 0) {
                            // A reply whose opening prompt is outside the page has no diff we can name.
                            from = messages.drop(index).firstOrNull { it.str("type") == "user" }?.str("id") ?: return result(JsonArray())
                        }
                    }
                    return result(data("GET", endpoint + "/diff" + (from?.let { "?from=${encode(it)}" } ?: "")))
                }
                "todo" -> {
                    objects(data("GET", "$endpoint/message?limit=100&order=desc")).forEach { message ->
                        if (message.str("type") == "assistant") message.arr("content").orEmpty().reversed().forEach { content ->
                            val tool = content.asObjectOrNull()
                            if (tool.str("type") == "tool" && tool.str("name") == "todowrite" && tool.obj("state").str("status") != "streaming")
                                tool.obj("state").obj("input").arr("todos")?.let { return result(it) }
                        }
                    }
                    return result(JsonArray())
                }
            }
            if (action.startsWith("message/")) {
                if (method == "GET") {
                    val message = data("GET", "$endpoint/$action").asJsonObject
                    val projected = OpenCodeV2Projection.message(message, id, directory.orEmpty(), parents[message.str("id")].orEmpty(), contexts[id] ?: Json.obj())
                    addRunningToolTitles(projected)
                    if (OpenCodeV2StepFiles.eligible(message)) {
                        val placement = stepFiles.message(message.str("id")) ?: stepFiles.session(id) ?: try {
                            SessionPlacement.parse(data("GET", endpoint).asObjectOrNull())
                        } catch (failure: Exception) { options.checkCancelled(); null }
                        stepFiles.add(projected, message, id, placement)
                    }
                    return result(projected)
                }
                if (method == "DELETE") {
                    val messageID = decode(action.removePrefix("message/"))
                    val last = objects(data("GET", "$endpoint/message?limit=20&order=desc")).firstOrNull(OpenCodeV2Projection::transcript)
                    require(last.str("id") == messageID) { "OpenCode v2 can only delete messages from the end of the transcript" }
                    raw("POST", "$endpoint/revert/stage", Json.obj("messageID" to messageID, "files" to false)); raw("POST", "$endpoint/revert/commit", Json.obj())
                    return result(true)
                }
            }
            if (action in setOf("prompt_async", "prompt", "message", "command") && method == "POST") {
                // Captured before waiting for this session's earlier submission.
                val started = admissions.capture()
                fun admit(post: () -> JsonElement?): JsonElement? {
                    val native = {
                        admissions.admit(id, started, options::checkCancelled) {
                            continueWith(id) { untilDelivered(id, input.str("messageID"), post) }
                        }
                    }
                    return if (options.admitPrompt == null) native() else options.admitPrompt.invoke(native) as JsonElement?
                }
                return synchronized(submissionLock(id)) {
                    val model = OpenCodeV2Projection.modelRef(input.get("model"))?.apply { if (input.has("variant")) add("variant", input.get("variant")) }
                    val parts = input.arr("parts").orEmpty().mapNotNull { it.asObjectOrNull() }
                    if (NativePdfInput.validate(parts, action, input)) {
                        val selected = model ?: data("GET", endpoint).asObjectOrNull().obj("model")
                        val catalog = try { objects(data("GET", scoped("/api/model"))) }
                        catch (failure: Exception) {
                            options.checkCancelled()
                            throw IllegalStateException("Cannot verify PDF input support from the backend model catalog. No PDF was submitted. Refresh the catalog or choose another model.", failure)
                        }
                        val resolved = if (selected == null) data("GET", scoped("/api/model/default")).asObjectOrNull()
                            else catalog.firstOrNull { it.str("providerID") == selected.str("providerID") && it.str("id") == selected.str("id") }
                        NativePdfInput.requireSupported(resolved)
                    }
                    val text = parts.filter { it.str("type") == "text" }.joinToString("\n") { it.str("text").orEmpty() }
                    if (action == "message" && (input.hasNonNull("system") || input.hasNonNull("format"))) {
                        if (model != null) raw("POST", "$endpoint/model", Json.obj("model" to model))
                        val prompt = listOfNotNull(input.str("system"), text, input.obj("format")?.takeIf { it.str("type") == "json_schema" }?.let { "Return only JSON matching this schema:\n${it.get("schema")}" }).filter { it.isNotBlank() }.joinToString("\n\n")
                        val generated = data("POST", "$endpoint/generate", Json.obj("prompt" to prompt)).asObjectOrNull()
                        return@synchronized result(Json.obj("info" to Json.obj("id" to "msg_${java.util.UUID.randomUUID().toString().replace("-", "")}", "sessionID" to id, "role" to "assistant"),
                            "parts" to listOf(Json.obj("type" to "text", "text" to generated.str("text").orEmpty()))))
                    }
                    input.str("agent")?.let { raw("POST", "$endpoint/agent", Json.obj("agent" to it)) }
                    if (model != null) raw("POST", "$endpoint/model", Json.obj("model" to model))
                    if (data("GET", endpoint).asObjectOrNull().hasNonNull("revert")) raw("POST", "$endpoint/revert/commit", Json.obj())
                    input.str("system")?.let { raw("PUT", "/api/experimental/session/${encode(id)}/instructions/entries/varro.system", Json.obj("value" to it)) }
                    val textAttachments = if (action == "command") emptyMap() else parts.mapIndexedNotNull { index, part ->
                        val name = part.str("filename")
                        if (part.str("type") != "file" || part.str("mime") != "text/plain" || name == null || !PromptTextAttachments.isName(name)) null
                        else part.str("url")?.let(varro.host.TextAttachments::decode)?.let { index to PromptTextAttachments.Attachment(name, it) }
                    }.toMap()
                    val payload = Json.obj("id" to input.get("messageID"), "text" to if (action == "command") input.str("arguments") ?: text
                        else PromptTextAttachments.append(text, textAttachments.values.toList()),
                        "files" to parts.filterIndexed { index, part -> part.str("type") == "file" && index !in textAttachments }.map { Json.obj("uri" to it.get("url"), "name" to it.get("filename")) },
                        "agents" to parts.filter { it.str("type") == "agent" }.map { Json.obj("name" to it.get("name")) },
                        "delivery" to if (input.str("delivery") == "queue") "queue" else "steer")
                    val metadata = Json.obj()
                    input.str("delivery")?.takeIf { it == "steer" || it == "queue" }?.let { metadata.addProperty("varroDelivery", it) }
                    varro.protocol.Followups.title(input.str("followupTitle"))?.let { metadata.addProperty("varroFollowupTitle", it) }
                    if (metadata.size() > 0) payload.add("metadata", metadata)
                    if (input.bool("noReply") == true) payload.addProperty("resume", false)
                    if (action == "command") payload.add("name", input.get("command"))
                    val target = "$endpoint/${if (action == "command") "command" else "prompt"}"
                    val admitted = admit {
                        options.checkCancelled()
                        wire("POST", target, payload, options.copy(unscoped = true, captureNextCursor = false)).data
                    }
                    if (action in setOf("prompt_async", "command") || input.bool("noReply") == true) return@synchronized result(admitted)
                    raw("POST", "/api/experimental/session/${encode(id)}/wait", Json.obj())
                    val message = objects(data("GET", "$endpoint/message?limit=50&order=desc")).firstOrNull { it.str("type") == "assistant" } ?: error("OpenCode finished without an assistant message")
                    result(OpenCodeV2Projection.message(message, id, directory.orEmpty()))
                }
            }
        }
        Regex("^/mcp/([^/]+)/(connect|disconnect)$").matchEntire(route)?.let {
            raw("POST", scoped("/api/experimental/mcp/${it.groupValues[1]}/${it.groupValues[2]}"), Json.obj()); return result(true)
        }
        Regex("^/(?:auth|provider)/([^/]+)(?:/oauth/(authorize|callback))?$").matchEntire(route)?.let {
            return result(authenticate(decode(it.groupValues[1]), it.groupValues[2], method, input, directory, options))
        }
        Regex("^/mcp/([^/]+)/auth(?:/(authenticate|callback))?$").matchEntire(route)?.let { match ->
            val name = decode(match.groupValues[1]); val action = match.groupValues[2]
            val integration = objects(data("GET", scoped("/api/mcp"))).firstOrNull { it.str("name") == name }.str("integrationID")
                ?: error("This MCP server does not expose an OpenCode authentication integration")
            val key = "mcp:$name"
            if (method == "DELETE") { authenticate(key, "", method, input, directory, options, integration); return result(Json.obj("success" to true)) }
            if (action == "callback") { authenticate(key, "callback", "POST", input, directory, options, integration); return result(request("GET", "/mcp", null, options).data.asObjectOrNull()?.get(name)) }
            val authorization = authenticate(key, "authorize", "POST", input, directory, options, integration).asJsonObject
            if (action != "authenticate") return result(Json.obj("authorizationUrl" to authorization.get("url"), "oauthState" to authorization.get("attemptID")).apply {
                if (authorization.bool("paste") == true) addProperty("paste", true)
            })
            com.intellij.ide.BrowserUtil.browse(authorization.str("url") ?: error("Missing MCP authentication URL"))
            authenticate(key, "callback", "POST", Json.obj("attemptID" to authorization.get("attemptID")), directory, options, integration)
            return result(true)
        }
        error("OpenCode v2 does not support this Varro operation: $method $route")
    }

    /** The guard waits for [send], and stays if it fails. A Stop meanwhile has a guard of its own. */
    private fun <T> continueWith(id: String, send: () -> T): T {
        val guard = stopGuards[id] ?: return send()
        val continuing = java.util.concurrent.CompletableFuture<Unit>()
        guard.continuing = continuing
        try { return send().also { stopGuards.remove(id, guard) } } finally { continuing.complete(Unit) }
    }

    /** Late results can wake the agent after the interrupt was acknowledged. Never block SSE,
     * and discard a queued interrupt if new input or a transport reset overtook it. */
    private fun guardStop(type: String, id: String, data: JsonObject, created: Long?) {
        val guard = stopGuards[id] ?: return
        if (clock() > guard.until) { stopGuards.remove(id, guard); return }
        if (created != null && created < guard.startedAt) return
        if (type == "session.inbox.enqueued") {
            if (varro.host.OpenCodeId.isAutomatic(data.str("inboxID"))) return
            val item = data.obj("item")
            if (item.str("type") != "synthetic" || item.obj("payload").obj("metadata").str("source") == "goal")
                stopGuards.remove(id, guard)
        } else if (type == "session.execution.started" && guard.interrupts.getAndIncrement() < 5) {
            fun interrupt() {
                if (stopGuards[id] !== guard || clock() > guard.until) return
                // Reading the shared file can itself be overtaken by new input.
                if (!isStopped(id) || stopGuards[id] !== guard || clock() > guard.until) return
                runCatching {
                    wire("POST", "/api/session/${encode(id)}/interrupt?resume=false", Json.obj(),
                        RequestOptions(unscoped = true, isCancelled = { stopGuards[id] !== guard }))
                }.onFailure { com.intellij.openapi.diagnostic.logger<OpenCodeV2Adapter>().warn("Could not stop a resumed chat", it) }
            }
            // Waiting must not occupy a refresh thread.
            val task = Runnable { guard.continuing?.thenRun(::interrupt) ?: interrupt() }
            runCatching { delayGuard(300, task) }.onFailure {
                com.intellij.openapi.diagnostic.logger<OpenCodeV2Adapter>().warn("Could not schedule a chat interrupt", it)
            }
        }
    }

    /**
     * Delivery proves the runner consumed this exact prompt, even if the admission response
     * stalls. A generic busy event cannot do that.
     */
    private fun untilDelivered(id: String, messageID: String?, post: () -> JsonElement?): JsonElement? {
        if (messageID == null) return post()
        val key = "$id:$messageID"
        val settled = java.util.concurrent.CompletableFuture<JsonElement?>()
        deliveries[key] = settled
        try {
            admissionPosts.execute {
                try { settled.complete(post()) } catch (failure: Throwable) { settled.completeExceptionally(failure) }
            }
            return try { settled.get() }
            catch (failure: java.util.concurrent.ExecutionException) { throw failure.cause ?: failure }
        } finally { deliveries.remove(key, settled) }
    }

    @Synchronized private fun capabilities(options: RequestOptions): OpenCodeApiCapabilities {
        apiCapabilities?.let { return it }
        val spec = try { wire("GET", "/openapi.json", null, options.copy(unscoped = true, captureNextCursor = false)).data }
        catch (failure: Exception) {
            if (!failure.message.orEmpty().startsWith("404 ")) throw failure
            return OpenCodeApiCapabilities.read(null).also { apiCapabilities = it }
        }
        require(spec.asObjectOrNull().obj("paths") != null) { "Invalid OpenCode API capability response" }
        return OpenCodeApiCapabilities.read(spec).also { apiCapabilities = it }
    }

    private fun session(value: JsonObject, options: RequestOptions): JsonObject {
        value.text("id")?.let { id -> SessionPlacement.parse(value)?.let { stepFiles.remember(id, it) } }
        val result = OpenCodeV2Projection.session(value.arr("permissions")
            ?.let { rules -> value.deepCopy().apply { add("permissions", AutoPermissionRules.remove(rules)) } } ?: value)
        val state = annotations.read(value.str("id") ?: error("Invalid OpenCode session"))
        val time = (result.obj("time") ?: Json.obj()).deepCopy()
        state.obj("time")?.entrySet()?.forEach { time.add(it.key, it.value) }
        if (state.obj("time")?.has("archived") == true && capabilities(options).sessionArchiving) {
            time.remove("archived")
            value.obj("time")?.get("archived")?.let { time.add("archived", it) }
        }
        state.entrySet().forEach { result.add(it.key, it.value) }
        value.str("parentID")?.let { result.addProperty("parentID", it) }
        result.add("time", time)
        // Transcript restoration reads this separately. Session catalogs must stay bounded.
        result.remove("generationTiming")
        return result
    }

    private fun notifyBackgroundChange(id: String, directory: String?, status: JsonObject? = null) {
        // The process mutation succeeded even if its status refresh fails.
        runCatching { backgroundChanged?.invoke(id, directory, status) }.onFailure {
            com.intellij.openapi.diagnostic.logger<OpenCodeV2Adapter>().warn("Could not publish background process status", it)
        }
    }

    /** Re-reads a wait that relied on a job snapshot older than the turn that just ended. */
    private fun verifyBackgroundWait(sessionID: String, directory: String?) {
        verifyingWaits.merge(sessionID, 1, Int::plus)
        val finish = { verifyingWaits.computeIfPresent(sessionID) { _, count -> (count - 1).takeIf { it > 0 } }; Unit }
        val refresh = Runnable {
            try {
                // The published refresh carries this session's result, so the transition notice skips it.
                val publish = backgroundChanged
                if (publish != null) publish(sessionID, directory, null)
                else request("GET", "/session/status", null, RequestOptions(directory = directory))
            } catch (failure: Exception) {
                com.intellij.openapi.diagnostic.logger<OpenCodeV2Adapter>().warn("Could not verify background work after the turn ended", failure)
            } finally { finish() }
        }
        try { runAsync(refresh) } catch (failure: Exception) {
            finish()
            com.intellij.openapi.diagnostic.logger<OpenCodeV2Adapter>().warn("Could not verify background work after the turn ended", failure)
        }
    }

    private fun messages(id: String, directory: String?, query: Map<String, String>, options: RequestOptions): OpenCodeResponse {
        var bytes = 0L
        var received = 0L
        val maxBytes = options.maxProjectedHistoryBytes ?: options.maxResponseBytes
        fun raw(path: String): JsonElement? {
            // Dropped attachments are absent from the pages, so their size is only known on the wire.
            val limits = if (options.maxProjectedHistoryBytes == null) options
                else options.copy(maxResponseBytes = options.maxResponseBytes - received,
                    onResponseBytes = { received += it; options.onResponseBytes?.invoke(it) })
            val response = wire("GET", path, null, limits.copy(unscoped = true, captureNextCursor = false)).data
            bytes += response.toString().toByteArray(Charsets.UTF_8).size
            if (bytes > maxBytes) throw OpenCodeResponseTooLargeException(maxBytes)
            return response
        }
        val endpoint = "/api/session/${encode(id)}"
        var cursor = query["before"]
        val limit = query["limit"]?.toIntOrNull() ?: Int.MAX_VALUE
        require(limit > 0) { "Invalid message page limit" }
        val inbox = if (cursor != null) emptyList() else objects(raw("$endpoint/inbox").asObjectOrNull()?.get("data"))
        val records = mutableListOf<JsonObject>()
        val seen = mutableSetOf<String>()
        var count = 0
        do {
            val page = raw(withQuery("$endpoint/message", mapOf("limit" to minOf(200, limit - count).toString()) +
                if (cursor == null) mapOf("order" to "desc") else mapOf("cursor" to cursor))).asObjectOrNull() ?: error("Invalid message page")
            val entries = objects(page.get("data")); records.addAll(entries); count += entries.count(OpenCodeV2Projection::transcript)
            cursor = page.obj("cursor").str("next")
            require(cursor == null || seen.add(cursor)) { "OpenCode repeated a message pagination cursor" }
        } while (cursor != null && count < limit)
        val ordered = records.asReversed()
        val firstAssistant = ordered.indexOfFirst { it.str("type") in setOf("assistant", "skill", "shell") || (it.str("type") == "idle" && it.str("outcome") in setOf("failed", "interrupted")) }
        val firstUser = ordered.indexOfFirst(OpenCodeV2Projection::userPrompt)
        var parent = ordered.getOrNull(firstAssistant)?.str("id")?.let { parents[it] }.orEmpty()
        var assistantFailed = false
        if (parent.isEmpty() && firstAssistant >= 0 && (firstUser < 0 || firstAssistant < firstUser)) {
            var contextCursor = cursor
            val contextSeen = mutableSetOf<String>()
            while (contextCursor != null) {
                require(contextSeen.add(contextCursor)) { "OpenCode repeated a context pagination cursor" }
                val page = raw("$endpoint/message?limit=200&cursor=${encode(contextCursor)}").asObjectOrNull() ?: error("Invalid context page")
                val entries = objects(page.get("data"))
                val preceding = entries.takeWhile { !OpenCodeV2Projection.userPrompt(it) }
                assistantFailed = assistantFailed || preceding.any(::hasVisibleAssistantFailure)
                val user = entries.firstOrNull(OpenCodeV2Projection::userPrompt)
                if (user != null) { parent = user.str("id").orEmpty(); break }
                if (entries.isEmpty()) break
                contextCursor = page.obj("cursor").str("next")
            }
        }
        val context = contexts[id]?.deepCopy() ?: Json.obj()
        val needsStepFiles = records.any(OpenCodeV2StepFiles::eligible)
        val knownPlacement = if (needsStepFiles) stepFiles.session(id) else null
        var latest = knownPlacement ?: directory?.let { SessionPlacement(it, null, null) }
        var source: SessionPlacement? = null
        fun beforeMove(owner: String, message: JsonObject): SessionPlacement? {
            val at = message.obj("time").long("created") ?: return null
            val page = raw("/api/session/${encode(owner)}/message?type=location-switched&limit=100&order=desc")
            return SessionPlacement.beforeMove(objects(page.asObjectOrNull()?.get("data")), at)
        }
        try {
            val copied = records.firstOrNull { it.str("type") == "assistant" && SessionPlacement.copied.matches(it.str("id").orEmpty()) }
            if (copied != null || needsStepFiles && knownPlacement == null) {
                val info = raw(endpoint).asObjectOrNull().obj("data")
                latest = SessionPlacement.parse(info)?.also { stepFiles.remember(id, it) } ?: latest
                if (copied != null) source = info.obj("fork").text("sessionID")?.let { beforeMove(it, copied) }
            }
            if (query.containsKey("before")) records.firstOrNull { it.str("type") == "assistant" }?.let {
                latest = beforeMove(id, it) ?: latest
            }
        } catch (failure: Exception) {
            options.checkCancelled()
            if (failure is OpenCodeResponseTooLargeException) throw failure
            // Older servers and deleted fork sources can lack move history.
        }
        val placements = SessionPlacement.locate(records, latest, source)
        val messages = mutableListOf<JsonObject>()
        ordered.forEach { message ->
            if (message.str("type") == "agent-switched") context.add("agent", message.get("agent"))
            // Earlier versions could save a blank model when retrying.
            if (message.str("type") == "model-switched" && OpenCodeV2Projection.modelRef(message.get("model")) != null)
                context.add("model", message.get("model"))
            if (!OpenCodeV2Projection.transcript(message) || (message.str("type") == "idle" && message.str("outcome") == "failed" && assistantFailed)) return@forEach
            val details = context.deepCopy().apply { failures[message.str("id")]?.entrySet()?.forEach { add(it.key, it.value) } }
            val projected = OpenCodeV2Projection.message(message, id, placements[message.str("id")]?.directory.orEmpty(), parent, details)
            addRunningToolTitles(projected)
            if (needsStepFiles && stepFiles.session(id) != null) stepFiles.add(projected, message, id, placements[message.str("id")])
            if (OpenCodeV2Projection.userPrompt(message)) { parent = message.str("id").orEmpty(); assistantFailed = false }
            if (hasVisibleAssistantFailure(message)) assistantFailed = true
            if (projected.obj("info").str("role") == "assistant" && parent.isNotEmpty()) parents[message.str("id")!!] = parent
            // The projected message carries the conversation's model, which can differ from the one that summarized it.
            if (options.keepCompactionUsage && message.str("type") == "compaction" && message.str("status") == "completed")
                projected.obj("info")!!.add("compactionUsage", Json.obj("model" to message.get("model"), "tokens" to message.get("tokens")))
            messages.add(projected)
        }
        while (parents.size > 4096) parents.keys.firstOrNull()?.let(parents::remove)
        // The page held only the idle record of a failure that the preceding assistant message shows.
        if (messages.isEmpty() && cursor != null) return messages(id, directory, query + ("before" to cursor), options)
        val ids = messages.map { it.obj("info").str("id") }.toMutableSet()
        inbox.sortedBy { it.obj("time").long("created") ?: 0 }.forEach { item ->
            if (item.str("type") == "synthetic" &&
                (item.obj("payload").obj("metadata").str("source") == "shell" && item.obj("payload").obj("metadata").str("state") == "cancelled" ||
                    OpenCodeV2Projection.goalKickoff(item.obj("payload"))) && ids.add(item.str("id"))) {
                messages.add(OpenCodeV2Projection.message(item.obj("payload")!!.deepCopy().apply {
                    add("id", item.get("id")); addProperty("type", "synthetic"); add("time", item.get("time"))
                }, id, directory.orEmpty(), context = context))
            }
            if (item.str("type") == "user" && ids.add(item.str("id"))) messages.add(OpenCodeV2Projection.message(
                (item.obj("payload") ?: Json.obj()).deepCopy().apply { add("id", item.get("id")); addProperty("type", "user"); add("time", item.get("time")) }, id, directory.orEmpty(), context = context).apply {
                    obj("info")!!.add("pendingDelivery", item.get("delivery"))
                })
        }
        return OpenCodeResponse(Json.array(messages), if (options.captureNextCursor) cursor else null)
    }

    private fun hasVisibleAssistantFailure(message: JsonObject): Boolean {
        if (message.str("type") != "assistant" || !message.hasNonNull("error")) return false
        val error = message.obj("error")
        return error.str("type")?.trim()?.lowercase() !in setOf("aborted", "aborterror", "messageabortederror") &&
            !error.str("message")?.trim().equals("aborted", true)
    }

    // Projection fills missing prices with zero. Only native prices prove a model is free.
    private fun freeChatModel(model: JsonObject): Boolean {
        if (model.str("providerID") != "opencode" || model.bool("enabled") != true ||
            (model.str("type") ?: "chat") != "chat" || model.str("status") == "deprecated") return false
        for (direction in listOf("input", "output")) {
            val types = model.obj("capabilities").arr(direction) ?: return false
            if (!types.isEmpty && types.strings().none { it.startsWith("text") }) return false
        }
        val costs = model.arr("cost") ?: return false
        return !costs.isEmpty && costs.all {
            val cost = it.asObjectOrNull()
            val cache = cost.obj("cache")
            cost.num("input") == 0.0 && cost.num("output") == 0.0 &&
                listOf("read", "write").all { key -> cache?.hasNonNull(key) != true || cache.num(key) == 0.0 }
        }
    }

    private fun providers(route: String, directory: String?, options: RequestOptions): JsonObject {
        val suffix = directory?.let { "?location%5Bdirectory%5D=${encode(it)}" }.orEmpty()
        fun catalog(path: String) = objects(wire("GET", path + suffix, null, options.copy(unscoped = true)).data.asObjectOrNull()?.get("data"))
        val models = catalog("/api/model")
        val integrations = catalog("/api/integration")
        fun connectionInfo(target: JsonObject, integration: JsonObject?) {
            val connections = objects(integration?.get("connections") ?: JsonArray())
            target.add("env", Json.array(connections.filter { it.str("type") == "env" }.mapNotNull { it.str("name") }))
            target.addProperty("source", when {
                connections.any { it.str("type") == "credential" } -> "api"
                connections.any { it.str("type") == "env" } -> "env"
                else -> "custom"
            })
        }
        val all = catalog("/api/provider").map { provider -> provider.deepCopy().apply {
            if (provider.str("integrationID").isNullOrEmpty() && provider.str("id") in setOf("ollama", "lmstudio", "vllm")) addProperty("disconnectMode", "disable")
            connectionInfo(this, integrations.firstOrNull { it.str("id") == (provider.str("integrationID") ?: provider.str("id")) })
            add("options", provider.obj("settings") ?: Json.obj())
            add("models", Json.obj().apply { models.filter { it.str("providerID") == provider.str("id") }.forEach { add(it.str("id"), OpenCodeV2Projection.model(it)) } })
        } }.toMutableList()
        integrations.forEach { integration ->
            if (all.none { it.str("id") == integration.str("id") || it.str("integrationID") == integration.str("id") }) all.add(Json.obj(
                "id" to integration.get("id"), "integrationID" to integration.get("id"), "name" to integration.get("name"), "options" to Json.obj(), "models" to Json.obj()).apply { connectionInfo(this, integration) })
        }
        val config = request("GET", "/config", null, options.copy(directory = directory)).data.asObjectOrNull()
        val policies = config.obj("experimental").arr("policies").orEmpty() + config.arr("policies").orEmpty()
        config.obj("providers")?.entrySet()?.forEach { (id, entry) -> entry.asObjectOrNull()?.let { provider ->
            val policy = policies.lastOrNull {
                it.asObjectOrNull().str("action") == "provider.use" && it.asObjectOrNull().str("resource") == id
            }
            if (policy.asObjectOrNull().str("effect") == "deny") {
                all.removeAll { it.str("id") == id }
                return@forEach
            }
            var target = all.firstOrNull { it.str("id") == id }
            if (target.str("source") == "custom") target!!.addProperty("source", "config")
            // Modern catalogs own model types, provider availability and model limits.
            if (nativeChatCatalog) return@forEach
            if (target == null) target = Json.obj("id" to id, "name" to (provider.str("name") ?: id), "env" to JsonArray(),
                "source" to "config", "options" to Json.obj(), "models" to Json.obj()).also {
                    if (id in setOf("ollama", "lmstudio", "vllm")) it.addProperty("disconnectMode", "disable")
                    all.add(it)
                }
            provider.obj("models")?.entrySet()?.forEach models@ { (modelID, definition) -> definition.asObjectOrNull()?.let { model ->
                if (model.has("type") && model.str("type") != "chat") return@models
                val existing = target.obj("models").obj(modelID)
                // Newer native OpenCode catalogs own free-model and other exclusions.
                if (existing == null && id in setOf("opencode", "opencode-go") && nativeModelExclusions) return@models
                val normalized = Json.obj("id" to modelID, "providerID" to id, "name" to (model.str("name") ?: modelID),
                    "api" to Json.obj("id" to (model.str("modelID") ?: modelID), "npm" to provider.str("package").orEmpty(), "url" to ""),
                    "cost" to Json.obj("input" to 0, "output" to 0, "cache_read" to 0, "cache_write" to 0),
                    "capabilities" to Json.obj("tools" to true, "input" to listOf("text"), "output" to listOf("text")), "limit" to Json.obj("context" to 0, "output" to 0))
                existing?.entrySet()?.forEach { normalized.add(it.key, it.value) }
                model.entrySet().forEach { normalized.add(it.key, it.value) }
                normalized.add("cost", if (model.hasNonNull("cost")) OpenCodeV2Projection.modelCost(model.get("cost"))
                    else existing?.get("cost") ?: OpenCodeV2Projection.modelCost(null))
                normalized.add("limit", Json.obj("context" to 0, "output" to 0).apply {
                    existing.obj("limit")?.entrySet()?.forEach { add(it.key, it.value) }
                    model.obj("limit")?.entrySet()?.forEach { add(it.key, it.value) }
                })
                normalized.addProperty("enabled", model.bool("disabled") != true)
                if (model.arr("variants") != null) normalized.add("variants", Json.obj().apply { model.arr("variants")!!.forEach { add(it.asObjectOrNull().str("id"), it) } })
                if (!normalized.has("variants")) normalized.add("variants", Json.obj())
                target.obj("models")!!.add(modelID, normalized)
            } }
        } }
        // Filter native and restored legacy entries before choosing defaults.
        all.forEach { provider ->
            val models = provider.obj("models") ?: return@forEach
            models.entrySet().removeIf { isUnsupportedSubscriptionModel(provider, it.value.asJsonObject) }
        }
        val connected = all.filter { provider ->
            integrations.any { it.str("id") == (provider.str("integrationID") ?: provider.str("id")) &&
                it.arr("connections")?.isEmpty == false }
        }.mapNotNull { it.str("id") }
        if (route == "/config/providers") {
            val configured = config.obj("providers")
            all.removeIf { provider ->
                provider.str("id") !in connected && configured?.has(provider.str("id")) != true &&
                    provider.str("activation") != "enabled" &&
                    provider.obj("models")?.entrySet()?.none { it.value.asObjectOrNull().bool("enabled") != false } == true
            }
            val public = all.firstOrNull { it.str("id") == "opencode" }
            if (public != null && public.str("activation") == "enabled" &&
                "opencode" !in connected && configured?.has("opencode") != true) {
                val free = models.filter(::freeChatModel).mapNotNull { it.text("id") }
                    .filter { public.obj("models").obj(it).bool("enabled") == true }
                if (free.isNotEmpty()) public.add("freeModelIDs", Json.array(free))
            }
        }
        val defaults = Json.obj().apply { all.forEach { provider -> addProperty(provider.str("id"), provider.obj("models")?.entrySet()?.firstOrNull { it.value.asObjectOrNull().bool("enabled") != false }?.key.orEmpty()) } }
        return if (route == "/config/providers") Json.obj("providers" to all, "default" to defaults)
        else Json.obj("all" to all, "default" to defaults, "connected" to connected)
    }

    private fun isUnsupportedSubscriptionModel(provider: JsonObject, model: JsonObject): Boolean {
        fun first(vararg values: JsonElement?) = values.firstOrNull { it != null && !it.isJsonNull }
        fun string(value: JsonElement?) = value?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString
        fun url(value: String?) = value?.let { runCatching { URI(it) }.getOrNull() }
        val providerSettings = provider.obj("options")
        val modelSettings = model.obj("settings") ?: model.obj("options")
        val tier = first(model.obj("body")?.get("service_tier"), provider.obj("body")?.get("service_tier"),
            modelSettings?.get("serviceTier"), providerSettings?.get("serviceTier"))
        // Cyber requires separate Daybreak API access, not a Codex-plan login.
        val id = string(first(model.get("modelID"), model.obj("api")?.get("id"), model.get("id")))
        if (string(tier) != "flex" && (id == null || !cyberModel.containsMatchIn(id))) return false
        var endpoint = url(string(first(modelSettings?.get("baseURL"), providerSettings?.get("baseURL")))) ?: return false
        // OpenAI's subscription hook also redirects API-origin model overrides.
        if (provider.str("id") == "openai" && endpoint.scheme.equals("https", ignoreCase = true) &&
            endpoint.host.equals("api.openai.com", ignoreCase = true) && endpoint.port in setOf(-1, 443)) {
            url(providerSettings.str("baseURL"))?.let { endpoint = it }
        }
        val subscription = endpoint.host.equals("chatgpt.com", ignoreCase = true) ||
            endpoint.host.equals("chat.openai.com", ignoreCase = true)
        val path = endpoint.rawPath.orEmpty()
        return subscription && (path == "/backend-api/codex" || path.startsWith("/backend-api/codex/"))
    }

    private fun authenticate(provider: String, action: String, method: String, input: JsonObject, directory: String?, options: RequestOptions, override: String? = null): JsonElement {
        fun raw(verb: String, path: String, body: JsonElement? = null): JsonElement? {
            options.checkCancelled()
            return wire(verb, path + directory?.let { "?location%5Bdirectory%5D=${encode(it)}" }.orEmpty(), body, options.copy(unscoped = true)).data
        }
        fun data(verb: String, path: String, body: JsonElement? = null) = raw(verb, path, body).asObjectOrNull()?.get("data") ?: error("Invalid OpenCode authentication response")
        var integration = override ?: provider
        if (override == null) try { data("GET", "/api/provider/${encode(provider)}").asObjectOrNull().str("integrationID")?.let { integration = it } }
        catch (failure: Exception) { if (failure.message?.startsWith("404 ") != true) throw failure }
        val base = "/api/integration/${encode(integration)}"
        fun staleCredential(info: JsonObject?) = if (input.bool("reauthenticate") == true) activeCredentialID(info) else null
        // OpenCode adds each sign-in beside the earlier ones. Drop the one a re-authentication replaced,
        // but only once another is active. The new sign-in is already saved, so neither a closed dialog
        // nor a failed removal may undo its success.
        fun removeStaleCredential(credentialID: String?) {
            if (credentialID == null) return
            val settled = options.copy(unscoped = true, isCancelled = { false }, deadlineNanos = null, timeoutMs = 5_000)
            val suffix = directory?.let { "?location%5Bdirectory%5D=${encode(it)}" }.orEmpty()
            try {
                val activeID = activeCredentialID(wire("GET", base + suffix, null, settled).data.asObjectOrNull().obj("data"))
                if (activeID == null || activeID == credentialID) return
                wire("DELETE", "/api/credential/${encode(credentialID)}$suffix", null, settled)
            } catch (failure: Exception) {
                com.intellij.openapi.diagnostic.logger<OpenCodeV2Adapter>().warn("Could not remove the replaced $integration sign-in", failure)
            }
        }
        if (method == "PUT" && input.str("type") == "api") {
            val info = data("GET", base).asObjectOrNull()
            val staleCredentialID = staleCredential(info)
            val form = info.arr("methods").orEmpty().mapNotNull { it.asObjectOrNull() }.firstOrNull { it.str("type") == "key" }.arr("form")
            raw("POST", "$base/connect/key", Json.obj("key" to input.get("key"), "answer" to authAnswers(form, input.get("metadata"))))
            removeStaleCredential(staleCredentialID)
            return Json.toElement(true)
        }
        if (method == "DELETE") {
            val connections = data("GET", base).asObjectOrNull().arr("connections").orEmpty().mapNotNull { it.asObjectOrNull() }
            val credentials = connections.filter { it.str("type") == "credential" }
            require(credentials.isNotEmpty() || connections.isEmpty()) { "Remove the provider environment variable to disconnect this OpenCode integration" }
            credentials.forEach { raw("DELETE", "/api/credential/${encode(it.str("id")!!)}") }
            return Json.toElement(true)
        }
        if (action == "authorize") {
            val info = data("GET", base).asObjectOrNull()
            val staleCredentialID = staleCredential(info)
            val methods = info.arr("methods").orEmpty().mapNotNull { it.asObjectOrNull() }.filter { it.str("type") in setOf("key", "oauth", "external") }
            val selected = methods.getOrNull(input.int("method") ?: 0)
            if (selected.str("type") == "external") {
                raw("POST", "$base/connect/external", Json.obj("methodID" to selected?.get("id"), "answer" to authAnswers(selected.arr("form"), input.get("inputs"))))
                removeStaleCredential(staleCredentialID)
                return Json.obj("url" to "", "method" to "complete", "instructions" to "")
            }
            require(selected.str("type") == "oauth") { "Unsupported OpenCode authentication method" }
            val attempt = data("POST", "$base/connect/oauth", Json.obj("methodID" to selected?.get("id"), "answer" to authAnswers(selected.arr("form"), input.get("inputs")))).asObjectOrNull()
            val id = attempt.str("attemptID") ?: error("Invalid OpenCode OAuth attempt")
            oauth[id] = OAuthAttempt(integration, id, provider, directory, attempt.str("mode") == "auto" && attempt.bool("paste") == true,
                staleCredentialID)
            return Json.obj("attemptID" to id, "url" to attempt?.get("url"), "method" to if (attempt.str("mode") == "code") "code" else "auto", "instructions" to attempt.str("instructions").orEmpty()).apply {
                if (attempt.bool("paste") == true) addProperty("paste", true)
            }
        }
        if (action == "callback") {
            val candidates = oauth.values.filter { it.provider == provider && it.directory == directory }
            val attempt = (input.str("attemptID")?.let { id -> candidates.firstOrNull { it.id == id } }
                ?: if (!input.hasNonNull("attemptID")) candidates.singleOrNull() else null) ?: error("OpenCode OAuth attempt was not started")
            val endpoint = "/api/integration/${encode(attempt.integration)}/connect/oauth/${encode(attempt.id)}"
            if (input.bool("submitOnly") == true) {
                require(attempt.paste && !input.str("code").isNullOrBlank()) { "This OAuth attempt does not accept a pasted redirect URL" }
                // The original callback owns polling and cleanup, even if this submission fails.
                raw("POST", "$endpoint/complete", Json.obj("code" to input.get("code")))
                return Json.toElement(true)
            }
            var completed = false
            try {
                if (input.hasNonNull("code")) raw("POST", "$endpoint/complete", Json.obj("code" to input.get("code")))
                val deadline = System.currentTimeMillis() + 300_000
                while (true) {
                    val status = data("GET", endpoint).asObjectOrNull()
                    options.checkCancelled()
                    if (status.str("status") == "complete") break
                    require(status.str("status") == "pending" && System.currentTimeMillis() < deadline) { status.str("message") ?: "OpenCode authentication did not complete" }
                    Thread.sleep(500)
                }
                completed = true
                removeStaleCredential(attempt.staleCredentialID)
                return Json.toElement(true)
            } finally {
                oauth.remove(attempt.id, attempt)
                if (!completed) runCatching {
                    wire("DELETE", endpoint + directory?.let { "?location%5Bdirectory%5D=${encode(it)}" }.orEmpty(), null,
                        options.copy(unscoped = true, isCancelled = { false }, timeoutMs = 5_000))
                }
            }
        }
        error("This credential operation requires OpenCode v2 credential management")
    }

    /** The saved sign-in in use. OpenCode lists it first and replaces shared identity sign-ins itself. */
    private fun activeCredentialID(integration: JsonObject?): String? = integration.arr("connections")?.getOrNull(0).asObjectOrNull()
        ?.takeIf { it.str("type") == "credential" && it.obj("experimental").text("identity") == null }?.text("id")

    private fun authMethods(integration: JsonObject?) = Json.array(integration.arr("methods").orEmpty().mapNotNull { it.asObjectOrNull() }
        .filter { it.str("type") in setOf("oauth", "key", "external") }.map { method -> Json.obj("type" to if (method.str("type") == "key") "api" else method.str("type"), "label" to (method.str("label") ?: "API key"),
            "prompts" to method.arr("form").orEmpty().mapNotNull { it.asObjectOrNull() }.filter { it.str("type") != "external" }.map { field ->
                Json.obj("key" to field.get("key"), "message" to (field.str("title") ?: field.str("description") ?: field.str("key")),
                    "required" to (field.bool("required") == true), "hidden" to field.get("hidden"),
                    "default" to field.get("default")?.takeIf { it.isJsonPrimitive }?.asString,
                    "placeholder" to field.get("placeholder"), "when" to field.arr("when")?.map { condition -> condition.asJsonObject.deepCopy().apply { addProperty("value", get("value").asString) } },
                    "type" to if (field.str("type") == "boolean" || (field.str("type") == "string" && field.has("options") && field.bool("custom") != true)) "select" else "text",
                    "options" to if (field.str("type") == "boolean") listOf(Json.obj("value" to "true", "label" to "Yes"), Json.obj("value" to "false", "label" to "No"))
                    else field.arr("options")?.takeIf { field.bool("custom") != true }?.map { option ->
                        Json.obj("label" to option.asObjectOrNull().str("label"), "value" to option.asObjectOrNull()?.get("value")?.asString, "hint" to option.asObjectOrNull().str("description")) })
            }).apply { if (method.str("type") != "key") method.text("id")?.let { addProperty("id", it) } } })

    private fun authAnswers(form: JsonArray?, value: JsonElement?): JsonElement? {
        val answer = value.asObjectOrNull()?.deepCopy() ?: Json.obj()
        val fields = form.orEmpty().mapNotNull { it.asObjectOrNull() }
        fields.forEach { field ->
            val key = field.str("key") ?: return@forEach
            val input = answer.get(key)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString ?: return@forEach
            when (field.str("type")) {
                "boolean" -> {
                    require(input in setOf("true", "false")) { "Invalid boolean answer for ${field.str("title") ?: key}" }
                    answer.addProperty(key, input == "true")
                }
                "number", "integer" -> {
                    val number = input.toDoubleOrNull()
                    require(number != null && number.isFinite() && (field.str("type") != "integer" || number % 1.0 == 0.0)) { "Invalid ${field.str("type")} answer for ${field.str("title") ?: key}" }
                    answer.addProperty(key, number)
                }
            }
        }
        fields.forEach { field ->
            val key = field.str("key") ?: return@forEach
            if (field.str("type") == "external" || field.bool("hidden") != true || answer.has(key)) return@forEach
            val excluded = field.arr("when").orEmpty().any { entry ->
                val condition = entry.asObjectOrNull()
                val equal = answer.get(condition.str("key")) == condition?.get("value")
                if (condition.str("op") == "eq") !equal else equal
            }
            if (!excluded && field.has("default")) answer.add(key, field.get("default"))
        }
        return if (answer.size() > 0) answer else value
    }

    companion object {
        private val backgroundRefreshes: java.util.concurrent.ExecutorService = java.util.concurrent.Executors.newCachedThreadPool { runnable ->
            Thread(runnable, "varro-background-wait-refresh").apply { isDaemon = true }
        }

        /** A stalled admission response keeps its thread until the transport times out. */
        private val admissionPosts: java.util.concurrent.ExecutorService = java.util.concurrent.Executors.newCachedThreadPool { runnable ->
            Thread(runnable, "varro-prompt-admission").apply { isDaemon = true }
        }

        /**
         * A folder OpenCode has not loaded yet lists no agents until its built-in ones register. The
         * total wait stays below the two-second budget of the Ask-agent check, which reads this catalog.
         */
        private const val EMPTY_AGENT_CATALOG_READS = 5
        private const val EMPTY_AGENT_CATALOG_RETRY_MS = 200L

        /** How long saving Auto rules waits for the configured rules. Stays below the request timeout. */
        private const val CONFIGURED_RULES_WAIT_MS = 20_000L
        private const val CONFIGURED_RULES_RETRY_MS = 200L

        /** Recent messages scanned for the user prompt that opens a requested reply's turn. */
        private const val DIFF_ANCHOR_SCAN_LIMIT = 200

        /**
         * V2 passes rejection feedback to the model verbatim as the tool error. Use V1's wording so
         * the model reads it as a rejection with instructions, and Varro still labels the tool as
         * rejected after reloads. Other replies never carry a message.
         */
        internal fun permissionReplyMessage(reply: String?, message: JsonElement?): String? {
            val text = message?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString?.trim()
            if (reply != "reject" || text.isNullOrEmpty()) return null
            return "The user rejected permission to use this specific tool call with the following feedback: $text"
        }

        internal fun objects(value: JsonElement?): List<JsonObject> = value.asArrayOrNull()?.map { it.asObjectOrNull() ?: error("Invalid OpenCode v2 record") } ?: error("Invalid OpenCode v2 list")
        internal fun encode(value: String) = URLEncoder.encode(value, Charsets.UTF_8).replace("+", "%20")
        private fun decode(value: String) = URLDecoder.decode(value, Charsets.UTF_8)
        private fun withQuery(path: String, query: Map<String, String>) = path + if (query.isEmpty()) "" else query.entries.joinToString("&", "?") { "${encode(it.key)}=${encode(it.value)}" }
        private fun legacyModel(value: JsonElement?): String? {
            if (value?.isJsonPrimitive == true && value.asJsonPrimitive.isString) return value.asString
            val model = value.asObjectOrNull() ?: return null
            return "${model.str("providerID") ?: return null}/${model.str("model") ?: model.str("id") ?: return null}${model.str("variant")?.let { "#$it" }.orEmpty()}"
        }
        private fun merge(target: JsonObject, patch: JsonObject) {
            patch.entrySet().forEach { (key, value) ->
                if (key in setOf("__proto__", "constructor", "prototype")) return@forEach
                if (value.isJsonObject) { val nested = target.obj(key) ?: Json.obj(); merge(nested, value.asJsonObject); target.add(key, nested) }
                else if (key == "permissions" && value.isJsonArray) target.add(key, Json.array(target.arr(key).orEmpty().toList() + value.asJsonArray.toList()))
                else target.add(key, value)
            }
        }
    }
}
