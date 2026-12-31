package varro.host

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import varro.protocol.*
import varro.server.OpenCodeResponse
import varro.server.RequestOptions
import java.util.concurrent.Executor

/** Drives [RestProxy.handleRequest] against a recording backend, with real transfer, grant and catalog state. */
class RestProxyRoutingTest {
    @JvmField @Rule val temporary = TemporaryFolder()

    private data class Call(val method: String, val path: String, val directory: String?, val unscoped: Boolean)

    private inner class Fixture(scope: String = "directory", version: Int = 2,
        admissions: varro.server.PromptAdmissions = varro.server.PromptAdmissions()) {
        val calls = mutableListOf<Call>()
        var lastBody: JsonElement? = null
        var rejectionGuidance = PermissionReviewPolicy.guidance("default", "")
        val pending = mutableMapOf<String, String>()
        val records = mutableMapOf<String, JsonObject>()
        val observed = mutableMapOf<String, String>()
        var verified = true
        var responder: (String, String, String?) -> JsonElement? = { _, _, _ -> JsonArray() }
        /** The session that a send reads first, when [responder] has none. */
        var sendSession: (String) -> JsonElement? = { Json.obj("id" to it) }
        var approval: varro.server.StandingApproval? = null
        var nextCursor: (String) -> String? = { null }
        val responses = mutableListOf<JsonObject>()
        val store = varro.store.VarroStore().apply { sessionHistoryScope = scope }
        val marks = varro.store.SharedSessionMarks(temporary.root.toPath().resolve("session-marks"), { 5_000 })
        val pool = ContinuationPool(temporary.root.toPath().resolve("session-marks"))
        val stops = mutableListOf<Pair<String, Boolean>>()
        var savingStop: java.util.concurrent.CompletableFuture<Void>? = null
        val prompts = mutableListOf<Pair<String, String?>>()
        var now = 10_000L
        var waitForClaim: (Long) -> Unit = { now += it }
        var currentLease = true
        val setupGuides = SessionSetupGuides()
        var local: List<Pair<String, String?>>? = null
        var inspect: (String, RequestOptions) -> Unit = { _, _ -> }
        var inspector: ContextInspection? = null
        val folderCalls = mutableListOf<String>()
        val opened = mutableListOf<Triple<String?, Boolean?, Boolean>>()
        var folderFailure: Exception? = null
        private val folders = object : SessionFolders {
            override fun openTerminal(directory: String) = record("terminal", directory)
            override fun showFiles(directory: String) = record("files", directory)
            override fun showChanges(directory: String) = record("changes", directory)
            override fun closeFiles(directory: String) = record("close", directory)
            private fun record(action: String, directory: String) { folderFailure?.let { throw it }; folderCalls += "$action $directory" }
        }

        private val backend = object : RestProxy.Backend {
            override val apiVersion = version
            override fun request(method: String, path: String, body: JsonElement?, options: RequestOptions): OpenCodeResponse {
                options.checkCancelled()
                inspect(path, options)
                fun wire(): OpenCodeResponse {
                    options.beforePrompt?.invoke()
                    calls += Call(method, path, options.directory, options.unscoped)
                    lastBody = body
                    val answer = responder(method, path, options.directory)
                    val id = Regex("^/session/(ses_\\w+)$").matchEntire(path)?.groupValues?.get(1)
                        ?.takeIf { method == "GET" && answer.asObjectOrNull().str("id") == null }
                    return OpenCodeResponse(id?.let(sendSession) ?: answer, if (options.captureNextCursor) nextCursor(path) else null)
                }
                return options.admitPrompt?.invoke(::wire) as? OpenCodeResponse ?: wire()
            }
            override fun workspaceDirectory() = "/origin"
            override fun url() = "http://fixture.local:4096"
            override fun requestGeneration() = 1
            override fun isRunning() = true
            override fun isAttachOnly() = false
            override fun localDirectories(root: String, projectID: String?, hidden: Set<String>, checkCancelled: () -> Unit) = local
            override fun observedSessionDirectories() = observed.toMap()
            override fun pendingAttentionSessionId(requestId: String) = pending[requestId]
            override fun pendingAttentionSessionIds(): Collection<String> = pending.values.toSet()
            override fun savedPermissions(method: String, sessionID: String?, body: JsonElement?, options: RequestOptions) = error("Unexpected saved permissions")
            override fun standingApproval(path: String, body: JsonElement?, options: RequestOptions) = approval
            override fun activateDirectory(directory: String?) = error("Unexpected activation")
        }

        private val workspace = object : RestProxy.Workspace {
            override val basePath = "/origin"
            override fun folders() = emptyList<String>()
            override fun trashJournal(): java.nio.file.Path = temporary.root.toPath().resolve("trash.json")
            override fun citationSymbols(body: JsonElement?, directory: String?, authorize: (String?, String) -> Boolean, isCancelled: () -> Boolean) = error("Unexpected citations")
            override fun matchCopiedSelection(text: String, plainTextOnly: Boolean) = error("Unexpected selection")
            override fun problems() = error("Unexpected problems")
        }

        val transfers = SessionTransfers(JsonArray(), {}, { backend.url() }, { listOf("/origin") },
            { id -> records[id]?.deepCopy() }, {}, authorizeWorktree = { verified }, knownWorktree = { verified })
        val grants = SessionGrants({ listOf("/origin") }, { transfers.list() },
            { id -> transfers.get(id)?.obj("transfer")?.bool("available") == true },
            { observed[it] }, { id -> records[id]?.deepCopy() }, { 1 }, Executor { it.run() })
        val owners = CatalogOwners()
        var project: JsonObject? = Json.obj("id" to "prj_repo", "vcs" to "git")
        var restored = 0
        val catalog = SessionCatalog("/origin", { listOf("/origin") }, { store.sessionHistoryScope },
            { project }, { id -> records[id]?.deepCopy() }, { 1 }, Executor { it.run() },
            grants::lineage, owners, projectRestored = { restored++ }).also { owners.register(it) }

        private val services = java.lang.reflect.Proxy.newProxyInstance(RestProxy.HostServices::class.java.classLoader,
            arrayOf(RestProxy.HostServices::class.java)) { _, method, args ->
            when (method.name) {
                "clearFollowups" -> null
                "polishDictation" -> Json.obj("text" to "Polished.", "directory" to args[1])
                "shellTitle" -> Json.obj("title" to "Running tests", "directory" to args[1])
                "openReferencedSession" -> (args[0] as JsonObject).let { opened += Triple(it.str("id"), it.bool("external"), args[1] as Boolean); null }
                "globalConfigDirectory" -> temporary.root.toPath().resolve("config/opencode")
                else -> error("Unexpected host service ${method.name}")
            }
        } as RestProxy.HostServices

        val proxy = RestProxy(backend, workspace, store, services, marks, { responses += it },
            continuations = pool, onStopRequested = { id, hold, at ->
                stops += id to hold
                if (savingStop == null) pool.stop(id, hold, at)
                savingStop
            },
            onPromptAdmitted = { id, message, at -> prompts += id to message; pool.prompted(id, message, at) },
            queuedDispatchCurrent = { _, _, _ -> currentLease }, now = { now }, waitForClaim = { waitForClaim(it) },
            transfers = transfers, grants = grants, catalog = catalog, rejectionGuidance = { rejectionGuidance },
            setupGuides = setupGuides, openContextInspector = { inspector = it }, isPermissionAutomationLeaseCurrent = { it == 7L }, folders = folders,
            promptAdmissions = admissions, completeQueuedDispatch = { _, success, rejected -> dispatches += success to rejected; answeredAtDispatch = responses.size })

        val dispatches = mutableListOf<Pair<Boolean, Boolean>>()
        var answeredAtDispatch = -1
        private var nextId = 1

        /** Sends one request and returns its `data`, or throws its `error`. */
        fun send(method: String, path: String, body: JsonElement? = null): JsonElement? {
            val id = nextId++
            proxy.handleRequest(Json.obj("id" to id, "method" to method, "path" to path).apply { body?.let { add("body", it) } })
            val payload = responses.single { it.obj("payload").int("id") == id }.obj("payload")!!
            payload.str("error")?.let { throw IllegalStateException(it) }
            return payload.get("data")
        }

        fun session(id: String, directory: String, parent: String? = null, projectID: String = "prj_repo") =
            Json.obj("id" to id, "projectID" to projectID, "version" to "2", "title" to id, "directory" to directory,
                "time" to Json.obj("created" to 1000, "updated" to 2000)).apply { parent?.let { addProperty("parentID", it) } }

        /** A conversation that moved from `/origin` to `/dest`, with a subagent running there. */
        fun moved() {
            records["ses_conv"] = session("ses_conv", "/origin")
            transfers.observe(records.getValue("ses_conv"))
            records["ses_conv"] = session("ses_conv", "/dest")
            assertTrue(transfers.moved("ses_conv", "/dest", "/origin"))
            grants.observe(session("ses_child", "/dest", "ses_conv"))
            records["ses_child"] = session("ses_child", "/dest", "ses_conv")
        }

        fun last(method: String, prefix: String) = calls.last { it.method == method && it.path.startsWith(prefix) }
    }

    @Test fun `retry route authorizes the session and uses the latest server message for reserve and claim`() {
        val f = Fixture()
        val route = "/varro/session/ses_local/retry"
        var latest: String? = "failed"
        var finished = false
        var folder = "/origin"
        f.responder = { method, path, directory ->
            assertEquals("GET", method)
            when (path) {
                "/session/ses_local" -> f.session("ses_local", folder)
                "/session/ses_local/message?limit=1" -> {
                    assertEquals("/origin", directory)
                    Json.array(listOfNotNull(latest?.let { Json.obj("info" to Json.obj("id" to it, "role" to "assistant",
                        "finish" to if (finished) "stop" else null)) }))
                }
                else -> error("Unexpected $path")
            }
        }
        fun retry(body: JsonObject = Json.obj()) = f.send("POST", "$route?directory=/origin", body)!!
        assertFalse(ApiRoutes.isAllowed("GET", route))
        assertFalse(ApiRoutes.isAllowed("POST", "$route?limit=3"))
        assertEquals(Json.obj("state" to "scheduled", "messageId" to "failed", "attempt" to 1, "at" to 15000), retry())
        val claim = Json.obj("claim" to "automatic", "failed" to "failed")
        f.waitForClaim = { delay -> assertEquals(5000L, delay); f.now += delay; latest = "changed" }
        assertFalse(retry(claim).asBoolean)
        assertEquals(15000L, f.now)
        latest = "changed"
        assertFalse(retry(claim).asBoolean)
        latest = "failed"
        finished = true
        assertFalse(retry(claim).asBoolean)
        assertEquals("exhausted", retry().asJsonObject.str("state"))
        finished = false
        assertTrue(retry(claim).asBoolean)
        assertFalse(retry(claim).asBoolean)
        assertEquals(2, retry(Json.obj("unsent" to "automatic")).asJsonObject.int("attempt"))
        f.now = 1
        f.waitForClaim = { delay -> assertEquals(20_000L, delay); f.now += delay }
        assertFalse(retry(claim).asBoolean)
        assertEquals(20_001L, f.now)
        latest = null
        assertFalse(retry(claim).asBoolean)
        assertEquals("exhausted", retry().asJsonObject.str("state"))
        for (bad in listOf(Json.obj("claim" to "x", "unsent" to "y"), Json.obj("claim" to null),
            Json.obj("claim" to "x"), Json.obj("failed" to "x"), Json.obj("claim" to "x", "failed" to null),
            Json.obj("unsent" to "constructor"), Json.obj("claim" to 1))) {
            assertThrows(IllegalStateException::class.java) { retry(bad) }
        }
        folder = "/foreign"
        assertThrows(IllegalStateException::class.java) { retry() }
        assertThrows(IllegalStateException::class.java) { f.send("POST", route) }
        assertThrows(IllegalStateException::class.java) { f.send("POST", "$route?directory=/foreign") }
    }

    @Test fun `running commands are described only in a folder this window may use`() {
        val f = Fixture()
        val body = Json.obj("command" to "npm test", "sessionID" to "ses_one")
        assertEquals("/origin", f.send("POST", "/varro/shell-title?directory=%2Forigin", body).asObjectOrNull().str("directory"))
        assertThrows(Exception::class.java) { f.send("POST", "/varro/shell-title?directory=%2Fother", body) }
        assertTrue(f.calls.none { it.path.contains("shell-title") })
    }

    @Test fun `dictation is polished only in a folder this window may use`() {
        val f = Fixture()
        val body = Json.obj("text" to "um fix it", "before" to "", "after" to "")
        assertEquals("/origin", f.send("POST", "/varro/dictation-polish?directory=%2Forigin", body).asObjectOrNull().str("directory"))
        assertThrows(Exception::class.java) { f.send("POST", "/varro/dictation-polish?directory=%2Fother", body) }
        assertTrue(f.calls.none { it.path.contains("dictation") })
    }

    @Test fun `held Stop ends on successful steering resume only`() {
        val f = Fixture()
        val path = "/session/ses_local/resume-steering"
        f.pool.stop("ses_local", true, 10)
        f.responder = { _, _, _ -> Json.toElement(false) }
        f.send("POST", path)
        assertTrue(f.pool.stopped("ses_local"))
        f.responder = { _, _, _ -> error("offline") }
        assertThrows(IllegalStateException::class.java) { f.send("POST", path) }
        assertTrue(f.pool.stopped("ses_local"))
        f.responder = { _, _, _ -> Json.toElement(true) }
        f.send("POST", path)
        assertFalse(f.pool.stopped("ses_local"))
    }

    @Test fun `automatic queue acceptance clears an older marker but keeps a newer turn interrupt non holding`() {
        val f = Fixture()
        val path = "/session/ses_local/prompt_async"
        fun send(id: Int) = f.proxy.handleRequest(Json.obj("id" to id, "method" to "POST", "path" to path,
            "body" to Json.obj("messageID" to "msg${id}VrAuto"), "queuedMessageDispatch" to Json.obj("itemId" to "item", "lease" to id)))
        f.pool.stop("ses_local", true, 1)
        send(1)
        assertFalse(f.pool.stopped("ses_local"))
        f.responder = { _, route, _ ->
            if (route == path) f.pool.stop("ses_local", false, ++f.now)
            Json.toElement(true)
        }
        send(2)
        assertEquals("/session/ses_local/abort", f.calls.last().path)
        assertNull(f.lastBody)
        assertTrue(f.pool.stopped("ses_local"))
    }

    @Test fun `automatic retry checks the claim at native admission and interrupts a Stop during POST`() {
        val f = Fixture()
        val other = ContinuationPool(temporary.root.toPath().resolve("session-marks"))
        val id = "ses_local"
        val path = "/session/$id/prompt_async"
        fun claim(failed: String, message: String): JsonObject {
            f.pool.reserveRetry(id, failed, now = 1)
            assertTrue(f.pool.claimRetry(id, failed, message))
            return Json.obj("messageID" to message)
        }
        val first = claim("a", "retry1")
        f.inspect = { route, _ -> if (route == path) other.prompted(id, "person", 2) }
        assertThrows(IllegalStateException::class.java) { f.send("POST", path, first) }
        assertTrue(f.calls.none { it.method == "POST" })
        f.inspect = { _, _ -> }
        f.responder = { _, route, _ ->
            if (route == path) other.stop(id, true, f.now + 1)
            Json.toElement(true)
        }
        f.send("POST", path, claim("b", "retry2"))
        assertEquals(listOf(path, "/session/$id/abort"), f.calls.filter { it.method == "POST" }.map { it.path })
        assertEquals(true, f.lastBody.asObjectOrNull().bool("hold"))
        assertTrue(f.prompts.isEmpty())
    }

    @Test fun `automatic V1 recovery checks before and after posting and V2 leaves recovery to the server`() {
        val f = Fixture(version = 1)
        val path = "/session/ses_local/prompt_async"
        val recovery = Json.obj("id" to 1, "method" to "POST", "path" to path, "interruptedRecovery" to true,
            "body" to Json.obj("messageID" to "msg_recoverVrAuto"))
        f.pool.stop("ses_local", true, 1)
        f.proxy.handleRequest(recovery)
        assertTrue(f.calls.none { it.method == "POST" })
        f.pool.prompted("ses_local", "person", 2)
        f.responder = { _, route, _ ->
            if (route == path) f.pool.stop("ses_local", true, ++f.now)
            Json.obj("id" to "ses_local")
        }
        f.proxy.handleRequest(recovery)
        assertEquals(listOf(path, "/session/ses_local/abort"), f.calls.filter { it.method == "POST" }.map { it.path })
        assertEquals(true, f.lastBody.asObjectOrNull().bool("hold"))
        assertTrue(f.prompts.isEmpty())
        val native = Fixture()
        native.proxy.handleRequest(recovery)
        assertTrue(native.calls.isEmpty())
    }

    @Test fun `automatic queue rechecks active leases and preserves completion of a posted prompt`() {
        val f = Fixture()
        val path = "/session/ses_local/prompt_async"
        fun send(id: Int) = f.proxy.handleRequest(Json.obj("id" to id, "method" to "POST", "path" to path,
            "body" to Json.obj("messageID" to "msg$id"), "queuedMessageDispatch" to Json.obj("itemId" to "item", "lease" to id)))
        f.inspect = { _, _ -> f.currentLease = false }
        send(1)
        assertTrue(f.calls.none { it.method == "POST" })
        f.inspect = { _, _ -> }
        f.currentLease = true
        f.responder = { _, route, _ ->
            if (route == path) { f.currentLease = false; f.pool.stop("ses_local", true, ++f.now) }
            Json.toElement(true)
        }
        send(2)
        assertEquals(listOf(false to true, true to false), f.dispatches)
        assertEquals("/session/ses_local/abort", f.calls.last().path)
        assertTrue(f.pool.stopped("ses_local"))
    }

    @Test fun `held Stop survives a rejected prompt and a slow accepted prompt requested before it`() {
        val f = Fixture()
        val path = "/session/ses_local/prompt_async"
        f.pool.stop("ses_local", true, 1)
        f.responder = { _, _, _ -> error("rejected") }
        assertThrows(IllegalStateException::class.java) { f.send("POST", path, Json.obj("messageID" to "bad")) }
        assertTrue(f.prompts.isEmpty())
        assertTrue(f.pool.stopped("ses_local"))
        f.responder = { _, _, _ ->
            f.pool.stop("ses_local", true, ++f.now)
            Json.toElement(true)
        }
        f.send("POST", path, Json.obj("messageID" to "person"))
        assertTrue(f.pool.stopped("ses_local"))
        assertEquals(listOf("ses_local" to "person"), f.prompts)
    }

    @Test fun `held Stop precedes interrupt and prompt forwards its identity while old abort stays unheld`() {
        val f = Fixture()
        f.responder = { _, path, _ ->
            if (path.endsWith("/abort")) assertTrue(f.stops.isNotEmpty())
            Json.toElement(true)
        }
        f.send("POST", "/session/ses_local/abort")
        f.send("POST", "/session/ses_local/abort", Json.obj("hold" to true))
        assertEquals(listOf("ses_local" to false, "ses_local" to true), f.stops)
        assertTrue("ses_local" in f.pool.held())
        f.send("POST", "/session/ses_local/prompt_async", Json.obj("messageID" to "msg_user", "parts" to emptyList<String>()))
        assertEquals(listOf("ses_local" to "msg_user"), f.prompts)
        assertTrue(f.pool.held().isEmpty())
        assertTrue(f.lastBody.toString().contains("137 or 143"))
    }

    @Test(timeout = 3000) fun `held Stop still interrupts when the shared write stalls or fails`() {
        val f = Fixture()
        val pending = java.util.concurrent.CompletableFuture<Void>()
        f.savingStop = pending
        val path = "/session/ses_local/abort"
        f.send("POST", path, Json.obj("hold" to true))
        assertFalse(pending.isDone)
        pending.completeExceptionally(IllegalStateException("Read only"))
        f.send("POST", path, Json.obj("hold" to true))
        assertEquals(2, f.calls.count { it.method == "POST" && it.path == path })
    }

    @Test fun `a sending session opens its folder and shows the chat only when the view asks`() {
        val f = Fixture()
        f.records["ses_here"] = f.session("ses_here", "/origin")
        f.records["ses_away"] = f.session("ses_away", "/elsewhere")
        f.responder = { _, path, _ -> f.records[path.removePrefix("/session/")] }
        assertEquals("/elsewhere", f.send("GET", "/varro/session/ses_away/reference").asObjectOrNull().str("directory"))
        assertTrue(f.opened.isEmpty())
        f.send("POST", "/varro/session/ses_away/reference")
        f.send("POST", "/varro/session/ses_away/reference", Json.obj("reveal" to "yes"))
        f.send("POST", "/varro/session/ses_away/reference", Json.obj("reveal" to true))
        f.send("POST", "/varro/session/ses_here/reference", Json.obj("reveal" to true))
        assertEquals(listOf(Triple("ses_away", true, false), Triple("ses_away", true, false),
            Triple("ses_away", true, true), Triple("ses_here", false, true)), f.opened.toList())
        f.store.hiddenSessionIds = setOf("ses_away")
        assertThrows(IllegalStateException::class.java) { f.send("POST", "/varro/session/ses_away/reference", Json.obj("reveal" to true)) }
        assertEquals(4, f.opened.size)
    }

    @Test fun `context popup is bounded and only the native inspector reads prompt order after reauthorization`() {
        val f = Fixture()
        f.moved()
        val path = "/session/ses_conv"
        val usage = Json.obj("sessionID" to "ses_conv", "throughSeq" to 5, "estimatedTotal" to 120,
            "window" to Json.obj("limit" to 200, "measured" to 90), "prompt" to "private instructions",
            "buckets" to listOf("chat", "reasoning", "files").mapIndexed { index, key ->
                Json.obj("id" to key, "tokens" to (index + 1) * 20, "count" to 10,
                    "items" to List(10) { Json.obj("label" to if (key == "files") "file.kt" else "private $key", "tokens" to 1) })
            })
        f.responder = { _, route, dir ->
            assertEquals("/dest", dir)
            when (route) {
                path -> f.records.getValue("ses_conv")
                "$path/context-usage" -> usage
                else -> error("unexpected: $route")
            }
        }
        val data = f.send("GET", "$path/context-usage?directory=/origin")!!.asJsonObject
        assertFalse(data.toString().contains("private"))
        assertEquals(90, data.int("measured"))
        assertEquals(120, data.int("estimatedTotal"))
        assertEquals("Files", data.arr("buckets")!!.first().asJsonObject.str("label"))
        assertEquals(8, data.arr("buckets")!!.last().asJsonObject.arr("items")!!.size())
        assertTrue(f.send("POST", "$path/context-inspector")!!.asBoolean)
        f.records["ses_conv"] = f.session("ses_conv", "/other")
        assertThrows(IllegalArgumentException::class.java) { f.inspector!!.parts(5, null) { false } }
        assertFalse(f.calls.any { "context-raw" in it.path })
        assertFalse(ApiRoutes.isAllowed("GET", "$path/context-raw?includePrompt=true"))
        assertFalse(ApiRoutes.isAllowed("GET", "$path/context-usage?includeText=true"))
        assertFalse(ApiRoutes.isAllowed("GET", "$path/context-inspector"))
        assertThrows(IllegalStateException::class.java) { Fixture(version = 1).send("GET", "$path/context-usage") }
    }

    @Test fun `an MCP status supplied by the server cannot opt into editor permission automation`() {
        val f = Fixture()
        f.responder = { _, _, _ -> Json.obj("vscode" to Json.obj("status" to "connected", "editorBridge" to true)) }
        assertFalse(f.send("GET", "/mcp").asObjectOrNull().obj("vscode")!!.has("editorBridge"))
        f.proxy.handleRequest(Json.obj("id" to 2, "method" to "POST", "path" to ApiRoutes.Endpoints.PERMISSION_JUDGE,
            "permissionAutomationLease" to 7, "body" to Json.obj("editorOnly" to true)))
        assertEquals("ask", f.responses.last().obj("payload").obj("data").str("decision"))
        assertFalse(ApiRoutes.isAllowed("POST", "/api/experimental/client-mcp/token?name=vscode"))
    }

    @Test fun `quota continuation verifies current error idle state model and directory before one send`() {
        val fixture = Fixture()
        val entry = Json.obj("sessionId" to "ses_local", "messageId" to "msg_quota", "directory" to "/origin",
            "resetAt" to 1234, "agent" to "build", "model" to Json.obj("providerID" to "fixture", "modelID" to "fixture"))
        var session = fixture.session("ses_local", "/origin").apply {
            add("model", Json.obj("providerID" to "fixture", "modelID" to "fixture"))
            addProperty("agent", "build")
        }
        var statuses = Json.obj()
        var pending = JsonArray()
        var inbox = JsonArray()
        var latest = Json.obj("info" to Json.obj("id" to "msg_quota", "sessionID" to "ses_local", "role" to "assistant",
            "error" to Json.obj("data" to Json.obj("statusCode" to 429, "message" to "Quota exhausted"))))
        fixture.responder = { method, path, _ ->
            when {
                path == "/session/ses_local" -> session
                path == "/session/status" -> statuses
                path in listOf("/permission", "/question") -> pending
                path.endsWith("/inbox") -> Json.obj("data" to inbox)
                path.contains("/message") -> Json.array(listOf(latest))
                method == "POST" && path.endsWith("/prompt_async") -> Json.obj()
                else -> error("Unexpected $method $path")
            }
        }
        val send = fixture.proxy.prepareQuotaContinuation(entry) { false }
        assertNotNull(send)
        assertTrue(fixture.calls.all { it.method == "GET" })
        send!!()
        assertEquals(1, fixture.calls.count { it.method == "POST" })
        assertEquals("Continue", fixture.lastBody.asObjectOrNull().arr("parts")!!.first().asObjectOrNull().str("text"))
        assertEquals("build", fixture.lastBody.asObjectOrNull().str("agent"))
        assertTrue(fixture.lastBody.asObjectOrNull().str("messageID")!!.matches(Regex("msg_[0-9a-f]{12}[a-zA-Z0-9]{8}VrAuto")))
        val plain = session.deepCopy()
        for ((selected, scheduled, same) in listOf(Triple("low", "minimal", true), Triple(null, "default", true), Triple("high", "minimal", false))) {
            session.add("model", Json.obj("providerID" to "fixture", "modelID" to "gpt-5.5", "variant" to selected))
            val variant = entry.deepCopy().apply { add("model", Json.obj("providerID" to "fixture", "modelID" to "gpt-5.5", "variant" to scheduled)) }
            assertEquals("$selected $scheduled", same, fixture.proxy.prepareQuotaContinuation(variant) { false } != null)
        }
        session = plain
        val prepared = fixture.proxy.prepareQuotaContinuation(entry) { false }!!
        fixture.inspect = { path, options ->
            if (path.endsWith("/prompt_async")) {
                ContinuationPool(temporary.root.toPath().resolve("session-marks")).stop("ses_local", true)
                options.admitPrompt!!.invoke { options.beforePrompt!!.invoke(); fail("Stop arrived before native admission") }
            }
        }
        assertThrows(varro.server.StoppedBeforeAdmissionException::class.java) { prepared() }
        fixture.inspect = { _, _ -> }

        for (state in listOf("busy", "permission", "inbox", "error", "model", "moved", "archived", "revert")) {
            val original = session.deepCopy()
            when (state) {
                "busy" -> statuses = Json.obj("ses_local" to Json.obj("type" to "busy"))
                "permission" -> pending = Json.array(listOf(Json.obj("sessionID" to "ses_local")))
                "inbox" -> inbox = Json.array(listOf(Json.obj("id" to "pending")))
                "error" -> latest = Json.obj("info" to Json.obj("id" to "msg_new", "role" to "user", "sessionID" to "ses_local"))
                "model" -> session.add("model", Json.obj("providerID" to "different", "modelID" to "fixture"))
                "moved" -> session.addProperty("directory", "/elsewhere")
                "archived" -> session.obj("time")!!.addProperty("archived", 1000)
                "revert" -> session.add("revert", Json.obj("messageID" to "msg_old"))
            }
            assertNull(state, fixture.proxy.prepareQuotaContinuation(entry) { false })
            statuses = Json.obj(); pending = JsonArray(); inbox = JsonArray(); session = original
            latest = Json.obj("info" to Json.obj("id" to "msg_quota", "sessionID" to "ses_local", "role" to "assistant",
                "error" to Json.obj("data" to Json.obj("statusCode" to 429))))
        }
        assertEquals(1, fixture.calls.count { it.method == "POST" })
        assertThrows(java.util.concurrent.CancellationException::class.java) {
            fixture.proxy.prepareQuotaContinuation(entry) { true }
        }
        fixture.pool.prompted("ses_local", "person", Long.MAX_VALUE)
        var stopped = false
        val late = fixture.proxy.prepareQuotaContinuation(entry) { stopped }!!
        fixture.responder = { _, route, _ ->
            if (route.endsWith("/prompt_async")) {
                stopped = true
                fixture.pool.stop("ses_local", false)
            }
            Json.obj()
        }
        late()
        assertEquals("/session/ses_local/abort", fixture.calls.last().path)
        assertNull(fixture.lastBody)
    }

    @Test fun `a quota continuation that waited for another turn gets a newer automatic ID`() {
        for (held in listOf(false, true)) {
            val f = Fixture(version = 1)
            val model = Json.obj("providerID" to "fixture", "modelID" to "fixture")
            val build = listOf(Json.obj("permission" to "*", "pattern" to "*", "action" to "allow"))
            val session = f.session("ses_local", "/origin").apply {
                add("model", Json.obj("providerID" to "fixture", "id" to "fixture", "modelID" to "fixture")); addProperty("agent", "build")
            }
            var statuses = Json.obj()
            var statusReads = 0
            f.responder = { method, path, _ ->
                val body = f.lastBody.asObjectOrNull()
                when {
                    path == "/session/status" -> { if (++statusReads == 2) statuses = Json.obj(); statuses }
                    path in listOf("/permission", "/question") -> JsonArray()
                    path == "/agent" -> Json.array(listOf(Json.obj("name" to "build", "permission" to build)))
                    path.contains("/message?") -> Json.array(listOf(Json.obj("info" to Json.obj("id" to "msg_quota", "sessionID" to "ses_local",
                        "role" to "assistant", "error" to Json.obj("data" to Json.obj("statusCode" to 429, "message" to "Quota exhausted"))))))
                    method == "DELETE" || path.endsWith("/prompt_async") -> Json.toElement(true)
                    else -> {
                        if (method == "POST") session.add("permission", Json.array(body.obj("tools")!!.keySet().map {
                            Json.obj("permission" to it, "pattern" to "*", "action" to "allow") }))
                        body.obj("metadata")?.takeIf { method == "PATCH" }?.let { session.add("metadata", it) }
                        session.deepCopy()
                    }
                }
            }
            val send = f.proxy.prepareQuotaContinuation(Json.obj("sessionId" to "ses_local", "messageId" to "msg_quota", "directory" to "/origin",
                "resetAt" to 1234, "agent" to "build", "model" to model)) { false }!!
            val prepared = OpenCodeId.message()
            if (held) {
                // Another client's turn runs with rules that this agent does not have anymore.
                statuses = Json.obj("ses_local" to Json.obj("type" to "busy")); statusReads = 0
                session.add("permission", Json.array(listOf(Json.obj("permission" to "edit", "pattern" to "*", "action" to "allow"))))
                session.add("metadata", Json.obj("varro" to Json.obj("permissionMode" to "default",
                    "permissionRulesStart" to Json.obj("sessionID" to "ses_local", "index" to 1))))
            }
            send()
            val id = f.lastBody.asObjectOrNull().str("messageID")!!
            assertEquals("/session/ses_local/prompt_async", f.calls.last().path)
            assertTrue(OpenCodeId.isAutomatic(id))
            assertEquals(held, id > prepared)
        }
    }

    @Test fun `a held queued message is released before its sender can claim it again`() {
        val f = Fixture(version = 1)
        f.sendSession = { null }
        f.responder = { _, path, _ -> if (path == "/session/ses_local") throw varro.server.HeldBeforeAdmissionException() else Json.obj() }
        f.proxy.handleRequest(Json.obj("id" to 1, "method" to "POST", "path" to "/session/ses_local/prompt_async",
            "body" to Json.obj("messageID" to "msg1"), "queuedMessageDispatch" to Json.obj("itemId" to "item", "lease" to 1)))
        assertEquals(varro.server.HeldBeforeAdmissionException.MESSAGE, f.responses.last().obj("payload").str("error"))
        assertEquals(listOf(false to true), f.dispatches)
        assertEquals(0, f.answeredAtDispatch)
    }

    @Test fun `prompt forwarding applies the current rejection setting without changing existing system text`() {
        val fixture = Fixture()
        val body = Json.obj("system" to "Existing system text.")
        val route = "/session/ses_local/prompt_async"
        fixture.send("POST", route, body)
        val default = fixture.lastBody.asObjectOrNull().str("system")!!
        assertTrue(default.startsWith("Existing system text."))
        assertTrue(default.contains("If the rejection feedback or a later user message asks for a different approach"))

        fixture.rejectionGuidance = PermissionReviewPolicy.guidance("custom", "  Ask what to try next.  ")
        fixture.send("POST", route, body)
        assertTrue(fixture.lastBody.asObjectOrNull().str("system")!!.contains("Ask what to try next."))
        assertEquals(PermissionReviewPolicy.guidance("default", ""), PermissionReviewPolicy.guidance("custom", " "))

        fixture.rejectionGuidance = PermissionReviewPolicy.guidance("off", "Ignore this")
        fixture.send("POST", route, body)
        val disabled = fixture.lastBody.asObjectOrNull().str("system")!!
        assertFalse(disabled.contains("If the rejection feedback"))
        assertTrue(disabled.startsWith("Existing system text."))
        assertTrue(disabled.contains("File citations"))
        assertEquals("Existing system text.", body.str("system"))
    }

    @Test fun `Stop in one view withholds a send another view is preparing`() {
        for (version in listOf(1, 2)) {
            val admissions = varro.server.PromptAdmissions()
            val sidebar = Fixture(version = version, admissions = admissions)
            val editor = Fixture(version = version, admissions = admissions)
            val prompt = "/session/ses_local/prompt_async"
            sidebar.proxy.trackPrompt("msg_before", true)
            // A Stop refused by the workspace checks leaves the prepared send valid.
            assertThrows(IllegalStateException::class.java) { editor.send("POST", "/session/ses_local/abort?directory=/outside") }
            sidebar.send("POST", prompt, Json.obj("messageID" to "msg_before"))
            editor.send("POST", "/session/ses_local/abort")
            sidebar.calls.clear()
            sidebar.proxy.handleRequest(Json.obj("id" to 90, "method" to "POST", "path" to prompt,
                "body" to Json.obj("messageID" to "msg_before"), "queuedMessageDispatch" to Json.obj("itemId" to "item", "lease" to 1)))
            assertEquals("Stopped before sending.", sidebar.responses.last().obj("payload").str("error"))
            assertTrue(sidebar.calls.none { it.method == "POST" })
            // Nothing reached OpenCode, so the queue can offer the message again.
            assertEquals(listOf(false to true), sidebar.dispatches)
            // A steer that gets a new ID after the Stop is still the send from before it.
            sidebar.proxy.trackPrompt("msg_renewed", true, "msg_before")
            sidebar.proxy.trackPrompt("msg_before", false)
            assertEquals("Stopped before sending.", runCatching { sidebar.send("POST", prompt, Json.obj("messageID" to "msg_renewed")) }.exceptionOrNull()?.message)
            assertTrue(sidebar.calls.none { it.method == "POST" })
            sidebar.send("POST", prompt, Json.obj("messageID" to "msg_after"))
            assertEquals(1, sidebar.calls.count { it.method == "POST" })
        }
    }

    @Test fun `V2 checks the original send again at native admission`() {
        val f = Fixture()
        f.inspect = { path, options ->
            if (path.endsWith("/prompt_async")) {
                f.proxy.handleRequest(Json.obj("id" to 91, "method" to "POST", "path" to "/session/ses_local/abort"))
                options.admitPrompt!!.invoke { fail("The stopped prompt was admitted") }
            }
        }
        assertEquals("Stopped before sending.", assertThrows(IllegalStateException::class.java) {
            f.send("POST", "/session/ses_local/prompt_async", Json.obj("messageID" to "msg_before"))
        }.message)
    }

    @Test fun `only V2 prompts explain intentionally stopped processes even with rejection guidance off`() {
        for (version in listOf(1, 2)) {
            val fixture = Fixture(version = version)
            fixture.rejectionGuidance = ""
            fixture.send("POST", "/session/ses_local/prompt_async", Json.obj())
            val system = fixture.lastBody.asObjectOrNull().str("system")!!
            assertEquals(version == 2, system.contains("state=\"cancelled\""))
            assertEquals(version == 2, system.contains("Shell.NotFoundError"))
            assertEquals(version == 2, system.contains("do not investigate, restart, or replace"))
        }
    }

    @Test fun `sends stop when the session rules cannot be confirmed`() {
        for (action in listOf("prompt_async", "command")) for (version in listOf(1, 2)) {
            val fixture = Fixture(version = version)
            fixture.send("POST", "/session/ses_local/$action", Json.obj())
            assertEquals(listOf("GET /session/ses_local", "POST /session/ses_local/$action"), fixture.calls.map { "${it.method} ${it.path}" })
            fixture.calls.clear()
            fixture.responder = { method, _, _ -> if (method == "GET") error("offline") else JsonArray() }
            fixture.sendSession = { null }
            assertThrows(IllegalStateException::class.java) { fixture.send("POST", "/session/ses_local/$action", Json.obj()) }
            assertFalse(fixture.calls.any { it.method == "POST" })
        }
    }

    @Test fun `a held V1 message is rejected for a new ID and only then sent`() {
        val f = Fixture(version = 1)
        val agents = listOf("build" to "allow", "ask" to "deny").map { (name, action) ->
            Json.obj("name" to name, "permission" to listOf(Json.obj("permission" to "*", "pattern" to "*", "action" to action))) }
        var rules = agents[0].arr("permission")!!
        var metadata = Json.obj("varro" to Json.obj("permissionMode" to "default",
            "permissionRulesStart" to Json.obj("sessionID" to "ses_local", "index" to 1)))
        var busyReads = 1
        f.sendSession = { null }
        f.responder = { method, path, _ ->
            val body = f.lastBody.asObjectOrNull()
            when {
                path == "/session/status" -> if (busyReads-- > 0) Json.obj("ses_local" to Json.obj("type" to "busy")) else Json.obj()
                path == "/agent" -> Json.array(agents)
                method == "DELETE" || path.endsWith("/prompt_async") -> Json.toElement(true)
                else -> {
                    if (method == "POST") rules = Json.array(body.obj("tools")!!.keySet().map { Json.obj("permission" to it, "pattern" to "*", "action" to "allow") })
                    body.obj("metadata")?.takeIf { method == "PATCH" }?.let { metadata = it }
                    Json.obj("id" to "ses_local", "agent" to "build", "directory" to "/origin", "permission" to rules, "metadata" to metadata,
                        "model" to Json.obj("providerID" to "fixture", "id" to "fixture"))
                }
            }
        }
        val path = "/session/ses_local/prompt_async"
        fun sent() = f.calls.count { it.path == path }
        assertEquals("Another response finished first. Send the message again.", assertThrows(IllegalStateException::class.java) {
            f.send("POST", path, Json.obj("messageID" to "msg_before", "agent" to "ask"))
        }.message)
        assertEquals(0, sent())
        f.send("POST", path, Json.obj("messageID" to "msg_after", "agent" to "ask"))
        assertEquals(1, sent())
        assertEquals("msg_after", f.lastBody.asObjectOrNull().str("messageID"))
    }

    @Test fun `a V1 always reply becomes a single approval when it would override a deny rule`() {
        val deny = Json.array(listOf(Json.obj("permission" to "bash", "pattern" to "npm run db *", "action" to "deny")))
        for (version in listOf(1, 2)) for (pattern in listOf("npm run *", "git *")) {
            val fixture = Fixture(version = version)
            fixture.approval = varro.server.StandingApproval("ses_local", "bash", listOf(pattern), emptyList())
            fixture.responder = { method, path, _ -> when {
                path.startsWith("/session?") -> JsonArray()
                path == "/session/ses_local" -> Json.obj("id" to "ses_local", "permission" to deny)
                else -> { assertEquals("POST", method); Json.toElement(true) }
            } }
            fixture.send("POST", "/permission/per_1/reply", Json.obj("reply" to "always"))
            assertEquals(if (version == 1 && pattern == "npm run *") "once" else "always", fixture.lastBody.asObjectOrNull().str("reply"))
            assertEquals(version == 1 && pattern == "npm run *", fixture.calls.any { it.method == "PATCH" })
            assertEquals("/permission/per_1/reply", fixture.calls.last().path.substringBefore('?'))
        }
    }

    @Test fun `session rules are read and written through the shared rule queue`() {
        val fixture = Fixture(version = 2)
        val rule = Json.obj("permission" to "bash", "pattern" to "npm test *", "action" to "allow")
        var stored = JsonArray()
        fixture.responder = { method, path, directory ->
            assertEquals("/session/ses_local", path); assertEquals("/origin", directory)
            if (method == "PATCH") stored = fixture.lastBody.asObjectOrNull().arr("permission")!!
            Json.obj("id" to "ses_local", "permission" to stored)
        }
        val path = "/varro/permission/session-rules"
        fun save(rules: List<JsonObject>) = fixture.send("POST", "$path?directory=/origin",
            Json.obj("sessionId" to "ses_local", "rules" to rules, "defaultPermission" to JsonArray()))
        assertEquals(Json.array(listOf(rule)), save(listOf(rule)))
        assertEquals(Json.array(listOf(rule)), fixture.send("GET", "$path?sessionId=ses_local&directory=/origin"))
        val writes = fixture.calls.count { it.method == "PATCH" }
        assertThrows(IllegalStateException::class.java) { save(listOf(Json.obj("permission" to "bash"))) }
        assertEquals(writes, fixture.calls.count { it.method == "PATCH" })
    }

    @Test fun `setup chats retain the selected install target across turns and moves`() {
        val fixture = Fixture()
        fixture.moved()
        fun observe(kind: String, scope: String) {
            fixture.setupGuides.observe("http://fixture.local:4096", Json.obj("id" to "ses_conv",
                "metadata" to Json.obj("varro" to Json.obj("setup" to Json.obj("kind" to kind, "scope" to scope)))))
        }
        fun send(id: String): String {
            fixture.send("POST", "/session/$id/prompt_async", Json.obj("system" to "Existing."))
            return fixture.lastBody.asObjectOrNull().str("system")!!
        }
        observe("skill", "project")
        repeat(2) {
            val prompt = send("ses_conv")
            assertTrue(prompt.startsWith("Existing."))
            assertTrue(prompt.contains("Install target: ${Json.stringify(java.nio.file.Path.of("/dest", ".opencode", "skills").toString())}"))
            assertTrue(prompt.contains("ask concise questions before changing anything"))
        }
        assertFalse(send("ses_child").contains("Session goal"))
        observe("mcp", "global")
        val global = send("ses_conv").substringAfter("Session goal:")
        assertTrue(global.contains("the global OpenCode config in ${Json.stringify(temporary.root.toPath().resolve("config/opencode").toString())}"))
        assertFalse(global.contains("/dest"))
        observe("agent", "global")
        assertFalse(send("ses_conv").contains("Session goal"))
        observe("skill", "folder")
        assertFalse(send("ses_conv").contains("Session goal"))
    }

    @Test fun `a moved conversation and its subagents are read in their destination`() {
        val fixture = Fixture()
        fixture.moved()
        fixture.send("GET", "/session/ses_child/message?limit=20")
        assertEquals("/dest", fixture.last("GET", "/session/ses_child/message").directory)
        fixture.send("GET", "/session/ses_child")
        assertEquals("/dest", fixture.last("GET", "/session/ses_child").directory)
        fixture.send("GET", "/session/ses_conv")
        val conversation = fixture.last("GET", "/session/ses_conv")
        assertTrue(conversation.directory == "/dest" || conversation.path.contains("directory=%2Fdest"))
        // Sessions without a grant keep the workspace scope.
        fixture.send("GET", "/session/ses_local")
        assertNull(fixture.last("GET", "/session/ses_local").directory)
        fixture.grants.observe(fixture.session("ses_stray", "/elsewhere", "ses_conv"))
        fixture.send("GET", "/session/ses_stray")
        assertNull(fixture.last("GET", "/session/ses_stray").directory)
        // A child's read can name its destination; an unrelated session cannot.
        fixture.send("GET", "/session/ses_child/message?directory=%2Fdest")
        assertThrows(IllegalStateException::class.java) { fixture.send("GET", "/session/ses_local/message?directory=%2Fdest") }
    }

    @Test fun `subagent writes follow the moved conversation's writability`() {
        val fixture = Fixture()
        fixture.moved()
        fixture.verified = false
        val message = assertThrows(IllegalStateException::class.java) { fixture.send("POST", "/session/ses_child/abort", Json.obj()) }.message
        assertEquals("Could not verify the current location of this conversation. Refresh and try again.", message)
        assertTrue(fixture.calls.none { it.method == "POST" })
        fixture.verified = true
        fixture.send("POST", "/session/ses_child/abort", Json.obj())
        assertEquals("/dest", fixture.last("POST", "/session/ses_child/abort").directory)
        // A local session's writes are unaffected by retained links.
        fixture.send("POST", "/session/ses_local/abort", Json.obj())
        assertNull(fixture.last("POST", "/session/ses_local/abort").directory)
    }

    @Test fun `permission and question replies are sent to the prompt's folder`() {
        val fixture = Fixture(scope = "project")
        fixture.moved()
        fixture.catalog.observe(fixture.session("ses_tree", "/worktrees/feature"))
        fixture.pending += mapOf("per_child" to "ses_child", "que_child" to "ses_child", "per_local" to "ses_local", "per_tree" to "ses_tree")
        fixture.send("POST", "/permission/per_child/reply", Json.obj("reply" to "once"))
        assertEquals("/dest", fixture.last("POST", "/permission/per_child/reply").directory)
        fixture.send("POST", "/question/que_child/reply", Json.obj("answers" to listOf(listOf("Yes"))))
        assertEquals("/dest", fixture.last("POST", "/question/que_child/reply").directory)
        fixture.send("POST", "/question/que_child/reject")
        assertEquals("/dest", fixture.last("POST", "/question/que_child/reject").directory)
        fixture.send("POST", "/permission/per_tree/reply", Json.obj("reply" to "once"))
        assertEquals("/worktrees/feature", fixture.last("POST", "/permission/per_tree/reply").directory)
        fixture.send("POST", "/permission/per_local/reply", Json.obj("reply" to "once"))
        assertNull(fixture.last("POST", "/permission/per_local/reply").directory)
        // Without a verified link the child has no grant, so its reply keeps the workspace scope.
        fixture.verified = false
        fixture.send("POST", "/permission/per_child/reply", Json.obj("reply" to "once"))
        assertNull(fixture.last("POST", "/permission/per_child/reply").directory)
    }

    @Test fun `pending snapshots add only granted requests from destinations and reject inconclusive ancestry`() {
        val fixture = Fixture()
        fixture.moved()
        fixture.records["ses_foreign"] = fixture.session("ses_foreign", "/dest")
        // A request listed in the destination for a session whose canonical record is elsewhere is unrelated.
        fixture.records["ses_local"] = fixture.session("ses_local", "/origin")
        fixture.responder = { method, path, directory ->
            when {
                method == "GET" && path == "/permission" && directory == null -> Json.array(listOf(Json.obj("id" to "per_local", "sessionID" to "ses_local")))
                method == "GET" && path == "/permission" && directory == "/dest" -> Json.array(listOf(
                    Json.obj("id" to "per_child", "sessionID" to "ses_child"), Json.obj("id" to "per_foreign", "sessionID" to "ses_foreign"),
                    Json.obj("id" to "per_local", "sessionID" to "ses_local")))
                method == "GET" && path == "/permission" -> Json.array(emptyList<Any>())
                else -> JsonArray()
            }
        }
        val snapshot = fixture.send("GET", "/permission")!!.asJsonArray.map { it.asJsonObject.str("id") }
        assertEquals(listOf("per_local", "per_child"), snapshot)
        fixture.records.remove("ses_late")
        fixture.responder = { method, path, directory ->
            if (method == "GET" && path == "/permission" && directory == "/dest") Json.array(listOf(Json.obj("id" to "per_late", "sessionID" to "ses_late")))
            else JsonArray()
        }
        assertEquals("Could not resolve pending request session ancestry",
            assertThrows(IllegalStateException::class.java) { fixture.send("GET", "/permission") }.message)
        // Without retained, catalog or active destinations, the snapshot is the workspace's own:
        // one server-wide active-session read, and no other folder is queried.
        val plain = Fixture()
        plain.send("GET", "/question")
        assertEquals(listOf(Call("GET", "/question", null, false), Call("GET", "/api/session/active", null, true)), plain.calls)
    }

    /** A server-wide session list served in cursor pages, newest first. */
    private class ServerList(private val pages: List<List<JsonObject>>, private val trailingCursor: Boolean = false) {
        val requested = mutableListOf<String>()
        fun answer(path: String): JsonElement? {
            if (!path.startsWith("/experimental/session")) return null
            requested += path
            val cursor = Regex("cursor=([^&]+)").find(path)?.groupValues?.get(1)
            val index = cursor?.removePrefix("c")?.toInt() ?: 0
            return Json.array(pages.getOrElse(index) { emptyList() })
        }
        /** The next cursor after a page, as OpenCode reports it; a trailing cursor may follow the last page. */
        fun next(path: String): String? {
            val index = Regex("cursor=c(\\d+)").find(path)?.groupValues?.get(1)?.toInt() ?: 0
            return when {
                index + 1 < pages.size -> "c${index + 1}"
                trailingCursor && index < pages.size -> "c${index + 1}"
                else -> null
            }
        }
    }

    private fun Fixture.serve(list: ServerList) {
        responder = { _, path, _ -> list.answer(path) ?: JsonArray() }
        nextCursor = list::next
    }

    private fun Fixture.foreign(prefix: String, count: Int) = (0 until count).map { session("${prefix}_$it", "/elsewhere/$prefix$it", projectID = "prj_other") }

    private fun Fixture.page(limit: Int) = send("GET", "/session?limit=$limit")!!.asJsonObject

    private val scopePath = "/varro/session-history-scope?directory=/origin"
    private val wildcard = "/session?limit=1&roots=true&search=*&directory=/origin"

    private fun Fixture.historyPages(list: ServerList, tree: String = "/tree") {
        responder = { _, path, _ -> when {
            path == "/project/current" -> Json.obj("id" to "prj_repo", "worktree" to "/origin")
            path == "/project" -> Json.array(listOf(Json.obj("id" to "prj_repo", "vcs" to "git")))
            path.startsWith("/experimental/worktree") -> Json.array(listOf(Json.obj("strategy" to "git", "directory" to tree)))
            else -> list.answer(path) ?: error("Unexpected $path")
        } }
        nextCursor = list::next
    }

    @Test fun `discovery ignores hidden roots and children, remembers no sessions and resumes unchecked history`() {
        val f = Fixture()
        f.store.hideSession("hidden")
        val first = listOf(f.session("root", "/origin"), f.session("hidden", "/origin/private"),
            f.session("helper", "/tree").apply { add("metadata", Json.obj("varroInternal" to "commit-message")) },
            f.session("child", "/tree", "parent"), f.session("foreign", "/elsewhere"))
        val pages = ServerList(List(4) { first } + listOf(listOf(f.session("nested", "/origin/app", projectID = "other"),
            f.session("linked", "/tree/pkg"))))
        f.historyPages(pages)
        assertThrows(IllegalStateException::class.java) { f.send("GET", "$scopePath/sub&options=true") }
        assertTrue(f.calls.isEmpty())
        assertEquals(Json.obj("scope" to "directory", "git" to true, "projectID" to "prj_repo"), f.send("GET", scopePath))
        assertEquals(Json.obj("nested" to null, "worktree" to null, "worktrees" to listOf("/tree")), f.send("GET", "$scopePath&options=true"))
        assertEquals(4, pages.requested.size)
        val both = Json.obj("nested" to true, "worktree" to true, "worktrees" to listOf("/tree"))
        assertEquals(both, f.send("GET", "$scopePath&options=true&older=true"))
        assertTrue(pages.requested.last().endsWith("cursor=c4"))
        assertNull(f.catalog.knownDirectory("linked"))
        f.send("POST", scopePath, Json.obj("scope" to "project"))
        assertEquals(both, f.send("GET", "$scopePath&options=true"))
        assertEquals(5, pages.requested.size)
        assertFalse(f.proxy.history.created("/origin", "prj_repo"))
        assertFalse(f.proxy.history.created("/outside", "other"))
        assertTrue(f.proxy.history.created("/tree/new", "prj_repo"))
        f.send("GET", "$scopePath&options=true")
        assertEquals(9, pages.requested.size)
    }

    @Test fun `terminals and files open only the verified current folder`() {
        val f = Fixture(scope = "project")
        val session = f.session("linked", "/tree")
        f.responder = { _, path, _ -> when {
            path.startsWith("/session/linked") -> session.deepCopy()
            path.startsWith("/session/") -> null
            path == "/project/current" -> Json.obj("id" to "prj_repo", "worktree" to "/origin", "vcs" to "git")
            path == "/project" -> Json.array(listOf(Json.obj("id" to "prj_repo", "vcs" to "git")))
            else -> error("Unexpected $path")
        } }
        assertEquals(Json.toElement(true), f.send("POST", "/varro/session/linked/terminal?directory=/tree"))
        assertEquals(Json.toElement(true), f.send("POST", "/varro/session/linked/files?directory=/tree"))
        assertEquals(Json.toElement(true), f.send("POST", "/varro/session/linked/changes?directory=/tree"))
        assertEquals(listOf("terminal /tree", "files /tree", "changes /tree"), f.folderCalls)
        assertThrows(IllegalStateException::class.java) { f.send("POST", "/varro/session/linked/changes?directory=/private") }
        assertFalse(ApiRoutes.isAllowed("GET", "/varro/session/linked/changes"))
        assertThrows(IllegalStateException::class.java) { f.send("POST", "/varro/session/linked/files") }
        assertThrows(IllegalStateException::class.java) { f.send("POST", "/varro/session/linked/files?directory=/private") }
        assertThrows(IllegalStateException::class.java) { f.send("POST", "/varro/session/unknown/terminal?directory=/tree") }
        assertEquals(3, f.folderCalls.size)
        f.folderFailure = IllegalStateException("The worktree folder no longer exists")
        val failure = assertThrows(IllegalStateException::class.java) { f.send("POST", "/varro/session/linked/files?directory=/tree") }
        assertTrue(failure.message!!.contains("The worktree folder no longer exists"))
    }

    @Test fun `sessions can be created in a registered worktree of a project scoped root`() {
        fun fixture(scope: String, version: Int = 2) = Fixture(scope, version).apply {
            responder = { method, path, _ -> when {
                method == "POST" -> session("created", "/tree")
                path == "/project/current" -> Json.obj("id" to "prj_repo", "worktree" to "/origin", "vcs" to "git")
                path.startsWith("/experimental/worktree") -> Json.array(listOf(Json.obj("strategy" to "git", "directory" to "/tree")))
                else -> error("Unexpected $path")
            } }
        }
        val f = fixture("project")
        assertEquals("created", f.send("POST", "/session?directory=/tree", Json.obj("title" to "Side task")).asObjectOrNull().str("id"))
        assertTrue(f.calls.any { it.method == "POST" })
        for ((scope, version, path) in listOf(Triple("project", 2, "/session?directory=/unregistered"),
            Triple("directory", 2, "/session?directory=/tree"), Triple("project", 1, "/session?directory=/tree"),
            Triple("project", 2, "/session?limit=1&directory=/tree"))) {
            val refused = fixture(scope, version)
            val failure = assertThrows(IllegalStateException::class.java) { refused.send(if ("limit" in path) "GET" else "POST", path, if ("limit" in path) null else Json.obj("title" to "Side task")) }
            assertTrue(failure.message, failure.message!!.contains("Workspace directory is not an open workspace folder"))
            assertTrue(refused.calls.none { it.method == "POST" || it.path.startsWith("/session") })
        }
    }

    /** A chat VS Code moved to the shared bin. */
    private fun Fixture.binned(id: String, directory: String, deletedAt: Long = 1_000, projectID: String = "prj_repo") {
        val file = temporary.root.toPath().resolve("session-marks/trash.json")
        val root = session(id, directory, projectID = projectID)
        val entries = Json.parseOrNull(runCatching { java.nio.file.Files.readString(file) }.getOrDefault("{}")).asObjectOrNull().arr("entries") ?: JsonArray()
        entries.add(Json.obj("rootID" to id, "root" to root, "deletedAt" to deletedAt, "expiresAt" to deletedAt + 1,
            "sessions" to listOf(root, session("${id}_child", directory, id, projectID))))
        java.nio.file.Files.createDirectories(file.parent)
        java.nio.file.Files.writeString(file, Json.obj("version" to 1, "entries" to entries).toString())
        marks.refresh()
        records[id] = root
    }

    @Test fun `chats binned by another host are hidden listed restored and deleted without expiring here`() {
        val f = Fixture()
        f.binned("ses_vscode", "/origin")
        f.binned("ses_other", "/elsewhere")
        val deleted = mutableListOf<String>()
        f.responder = { method, path, _ ->
            val id = path.removePrefix("/session/").substringBefore('?')
            when {
                method == "DELETE" -> { deleted += id; Json.toElement(true) }
                path.startsWith("/session?") -> Json.array(listOf(f.session("ses_vscode", "/origin"), f.session("ses_open", "/origin")))
                else -> f.records[id] ?: error("404 Not Found")
            }
        }
        assertEquals(listOf("ses_open"), f.send("GET", "/session?limit=10").asObjectOrNull().arr("items")!!.map { it.asObjectOrNull().str("id") })
        // Past its expiry, but its own host decides when that happens.
        assertEquals(listOf("ses_vscode"), f.send("GET", ApiRoutes.Endpoints.SESSION_TRASH)!!.asJsonArray.map { it.asObjectOrNull().str("rootID") })
        assertTrue(deleted.isEmpty())

        val delete = "${ApiRoutes.Endpoints.SESSION_TRASH}/ses_vscode/delete"
        assertThrows(IllegalStateException::class.java) { f.send("DELETE", delete) }
        assertEquals(Json.toElement(false), f.send("DELETE", delete, Json.obj("deletedAt" to 999)))
        assertEquals(Json.toElement(false), f.send("POST", "${ApiRoutes.Endpoints.SESSION_TRASH}/ses_other/restore"))
        // The connected server has another chat with this ID.
        f.records["ses_vscode"] = f.session("ses_vscode", "/origin").apply { obj("time")!!.addProperty("created", 7) }
        assertThrows(IllegalStateException::class.java) { f.send("DELETE", delete, Json.obj("deletedAt" to 1_000)) }
        f.records.remove("ses_vscode")
        assertThrows(IllegalStateException::class.java) { f.send("DELETE", delete, Json.obj("deletedAt" to 1_000)) }
        assertTrue(deleted.isEmpty() && f.marks.isTrashed("ses_vscode"))

        assertEquals(Json.toElement(true), f.send("POST", "${ApiRoutes.Endpoints.SESSION_TRASH}/ses_vscode/restore"))
        assertFalse(f.marks.isTrashed("ses_vscode_child"))
        assertTrue(f.calls.none { it.method == "PATCH" })

        f.binned("ses_vscode", "/origin", 2_000)
        f.marks.setPinned("ses_vscode", true)
        assertEquals(Json.array(listOf("ses_vscode")), f.send("DELETE", ApiRoutes.Endpoints.SESSION_TRASH,
            Json.obj("deletedAt" to Json.obj("ses_vscode" to 2_000, "ses_other" to 1_000))))
        assertEquals(listOf("ses_vscode", "ses_vscode_child"), deleted)
        assertTrue(f.marks.pins().isEmpty() && f.marks.isTrashed("ses_other"))
    }

    @Test fun `a binned chat is still deleted after OpenCode renames its project`() {
        val f = Fixture()
        f.binned("ses_one", "/origin", projectID = "prj_old")
        f.responder = { method, path, _ ->
            if (method == "DELETE") Json.toElement(true) else f.records.getValue(path.removePrefix("/session/").substringBefore('?'))
        }
        fun delete() = f.send("DELETE", "${ApiRoutes.Endpoints.SESSION_TRASH}/ses_one/delete", Json.obj("deletedAt" to 1_000))
        f.records["ses_one"] = f.session("ses_one", "/elsewhere", projectID = "prj_new")
        assertThrows(IllegalStateException::class.java) { delete() }
        f.records["ses_one"] = f.session("ses_one", "/origin", projectID = "prj_new")
        assertEquals(Json.toElement(true), delete())
        assertFalse(f.marks.isTrashed("ses_one"))
    }

    @Test fun `emptying the bin finishes every entry before it reports a failure`() {
        val f = Fixture()
        f.binned("ses_broken", "/origin", 3_000)
        f.binned("ses_first", "/origin", 1_000)
        f.responder = { method, path, _ ->
            val id = path.removePrefix("/session/").substringBefore('?')
            if (id == "ses_broken") error("503 unavailable") else if (method == "DELETE") Json.toElement(true) else f.records.getValue(id)
        }
        val seen = Json.obj("deletedAt" to Json.obj("ses_broken" to 3_000, "ses_first" to 1_000))
        assertThrows(IllegalStateException::class.java) { f.send("DELETE", ApiRoutes.Endpoints.SESSION_TRASH, seen) }
        assertTrue(f.marks.isTrashed("ses_broken"))
        assertFalse(f.marks.isTrashed("ses_first"))
    }

    @Test fun `a long bin is cut to what the page accepts`() {
        val entries = (1..1_500).map { Json.obj("rootID" to "ses_$it", "deletedAt" to it, "sessions" to JsonArray()) }
        val listed = SessionTrash.limit(entries)
        assertEquals(1_000, listed.size())
        assertEquals("ses_1500", listed.first().asObjectOrNull().str("rootID"))
        val large = JsonArray().apply { repeat(30_000) { add(it) } }
        assertEquals(1, SessionTrash.limit(listOf(1, 2).map { Json.obj("rootID" to "ses_$it", "deletedAt" to it, "sessions" to large) }).size())
    }

    @Test fun `pin and ToDo requests change the shared marks`() {
        val f = Fixture()
        val session = ApiRoutes.Endpoints.SESSION
        f.send("POST", "$session/ses_a/pin", Json.obj("pinned" to true))
        assertEquals(Json.array(listOf("ses_b", "ses_a")), f.send("POST", "$session/ses_b/pin", Json.obj("pinned" to true)))
        assertEquals(Json.array(listOf("ses_a", "ses_b")), f.send("POST", "$session/ses_a/reorder-pin", Json.obj("targetSessionID" to "ses_b")))
        assertThrows(IllegalStateException::class.java) { f.send("POST", "$session/ses_a/reorder-pin", Json.obj("targetSessionID" to "gone")) }
        assertEquals(Json.array(listOf("ses_a")), f.send("POST", "$session/ses_a/todo", Json.obj("todo" to true)))
        val other = varro.store.SharedSessionMarks(temporary.root.toPath().resolve("session-marks"))
        assertEquals(listOf("ses_a", "ses_b"), other.pins())
        assertEquals(listOf("ses_a"), other.todos())
    }

    @Test fun `scope options name registered worktrees except the current checkout`() {
        val f = Fixture()
        val pages = ServerList(listOf(listOf(f.session("root", "/origin"))))
        f.historyPages(pages)
        val inventory = f.responder
        var trees = listOf("/Trees/b", "/origin", "/Trees/a")
        f.responder = { method, path, directory ->
            if (path.startsWith("/experimental/worktree")) Json.array(trees.map { Json.obj("strategy" to "git", "directory" to it) } +
                Json.obj("strategy" to "copy", "directory" to "/copied")) else inventory(method, path, directory)
        }
        fun options() = f.send("GET", "$scopePath&options=true").asObjectOrNull()
        assertEquals(listOf("/Trees/a", "/Trees/b"), options().arr("worktrees")!!.strings())
        trees = listOf("/origin")
        assertTrue(f.proxy.history.worktreesUpdated("prj_repo"))
        assertFalse(options()!!.has("worktrees"))
    }

    @Test fun `worktree inventory updates reload only views that read that project`() {
        val f = Fixture()
        val pages = ServerList(listOf(listOf(f.session("root", "/origin"), f.session("linked", "/tree"))))
        f.historyPages(pages)
        assertFalse(f.proxy.history.worktreesUpdated("prj_repo"))
        f.send("GET", "$scopePath&options=true")
        fun inventories() = f.calls.count { it.path.startsWith("/experimental/worktree") }
        val reads = pages.requested.size
        val read = inventories()
        assertFalse(f.proxy.history.worktreesUpdated("prj_other"))
        f.send("GET", "$scopePath&options=true")
        assertEquals(reads, pages.requested.size)
        assertTrue(f.proxy.history.worktreesUpdated("prj_repo"))
        f.send("GET", "$scopePath&options=true")
        assertTrue(pages.requested.size > reads)
        assertEquals(read + 1, inventories())
    }

    @Test fun `worktree search can pause on sparse pages and resume after creation without adding moved links`() {
        val f = Fixture(scope = "project")
        f.moved()
        val pages = ServerList(List(10) { listOf(f.session("root", "/origin")) } + listOf(listOf(
            f.session("nested", "/origin/app"), f.session("other", "/origin/tree", projectID = "foreign"),
            f.session("linked", "/origin/tree"), f.session("next", "/origin/tree/sub"))))
        f.historyPages(pages, "/origin/tree")
        f.inspect = { path, options -> if (path.startsWith("/experimental/session")) {
            assertTrue(options.captureNextCursor)
            assertTrue(options.maxResponseBytes <= 4L * 1024 * 1024)
            assertNotNull(options.deadlineNanos)
            if (!options.sessionDirectoriesOnly) assertEquals("prj_repo", options.sessionProjectID)
        } }
        // More than eight local directories use one project stream.
        f.local = List(9) { "/origin/tree/p$it" to "prj_repo" }
        val paused = f.send("GET", wildcard).asObjectOrNull()
        assertEquals(false, paused.bool("hasMore"))
        assertEquals(0, paused.arr("items")!!.size())
        assertEquals(10, pages.requested.size)
        assertTrue(f.proxy.history.created("/origin/app", "prj_repo"))
        val resume = "$wildcard&continuation=${paused.int("continuation")}"
        val first = f.send("GET", resume).asObjectOrNull()
        assertEquals("linked", first.arr("items")!!.single().asObjectOrNull().text("id"))
        assertEquals(true, first.bool("hasMore"))
        assertFalse(first.toString().contains("cursor"))
        assertEquals(11, pages.requested.size)
        assertThrows(IllegalStateException::class.java) { f.send("GET", resume) }
        val last = f.send("GET", "$wildcard&continuation=${first.int("continuation")}").asObjectOrNull()
        assertEquals("next", last.arr("items")!!.single().asObjectOrNull().text("id"))
        assertNull(last.int("continuation"))
        assertEquals(false, last.bool("hasMore"))
        assertNull(f.catalog.knownDirectory("other"))
    }

    @Test fun `local search merges directory heads and rechecks scope before resuming`() {
        val f = Fixture("descendants")
        f.local = listOf("/origin/a" to "prj_repo", "/origin/b" to "different")
        f.responder = { _, path, directory -> when {
            path == "/project/current" -> Json.obj("id" to "global", "vcs" to "none")
            path.startsWith("/session?") -> Json.array(listOf(f.session(directory!!.takeLast(1), directory).apply {
                obj("time")!!.addProperty("updated", if (directory.endsWith("b")) 90 else 40)
            }))
            else -> error(path)
        } }
        val page = f.send("GET", wildcard).asObjectOrNull()
        assertEquals("b", page.arr("items")!!.single().asObjectOrNull().str("id"))
        assertNull(f.catalog.knownDirectory("a"))
        assertEquals("descendants", f.send("POST", scopePath, Json.obj("scope" to "project")).asObjectOrNull().text("scope"))
        assertThrows(IllegalStateException::class.java) { f.send("GET", "$wildcard&continuation=${page.int("continuation")}") }
    }

    @Test fun `wildcard pauses at a header timeout, retries the cursor and rejects a repeated cursor`() {
        val f = Fixture("descendants")
        val pages = ServerList(listOf(listOf(f.session("first", "/origin/a")), listOf(f.session("last", "/origin/b"))))
        f.historyPages(pages)
        f.local = List(9) { "/origin/p$it" to "prj_repo" }
        val first = f.send("GET", wildcard).asObjectOrNull()
        val resume = "$wildcard&continuation=${first.int("continuation")}"
        f.inspect = { path, _ -> if ("cursor=c1" in path) throw varro.server.OpenCodeRequestException("timed out", java.net.http.HttpTimeoutException("timeout")) }
        val paused = f.send("GET", resume).asObjectOrNull()
        assertEquals(false, paused.bool("hasMore"))
        assertEquals(0, paused.arr("items")!!.size())
        val retry = "$wildcard&continuation=${paused.int("continuation")}"
        f.inspect = { _, _ -> }
        f.nextCursor = { "c1" }
        val error = assertThrows(IllegalStateException::class.java) { f.send("GET", retry) }
        assertEquals("Invalid scope inventory cursor", error.message)
        f.nextCursor = pages::next
        assertEquals("last", f.send("GET", retry).asObjectOrNull().arr("items")!!.single().asObjectOrNull().text("id"))
    }

    @Test fun `local directory lookup escapes wildcards and excludes hidden helpers before grouping`() {
        val path = temporary.root.toPath().resolve("fixture.db")
        HistoryDatabase.open(path, writable = true).use { db ->
            HistoryDatabase.execute(db, "CREATE TABLE session_v2(id TEXT, directory TEXT, project_id TEXT, parent_id TEXT, metadata TEXT)")
            fun add(id: String, directory: String, project: String? = null, parent: String? = null, kind: String? = null) {
                HistoryDatabase.execute(db, "INSERT INTO session_v2 VALUES (?,?,?,?,?)", id, directory, project, parent,
                    kind?.let { Json.obj("varroInternal" to it).toString() })
            }
            add("hidden", "/a_%/hidden")
            add("helper", "/tree", "project", kind = "permission-judge")
            add("child", "/a_%/child", parent = "root")
            add("foreign", "/abc/other")
            add("one", "/a_%/app")
            add("two", "/a_%/app")
            add("linked", "/linked", "project")
        }
        val rows = LocalSessionDirectories.read(path, "/a_%", "project", 2, setOf("hidden")) {}
        assertEquals(2, rows.size)
        assertEquals(setOf("/a_%/app" to null, "/linked" to "project"), rows.toSet())
    }

    @Test fun `archive reads filter sparse legacy pages before pagination without adding ordinary transfer links`() {
        for (version in listOf(1, 2)) {
            val f = Fixture(version = version)
            f.moved()
            val rows = listOf(f.session("ordinary", "/origin"),
                f.session("child", "/origin", "root").apply { obj("time")!!.addProperty("archived", 1) },
                f.session("root", "/origin").apply { obj("time")!!.addProperty("archived", 1) })
            f.responder = { _, path, directory ->
                assertEquals("/origin", directory)
                when (path) {
                    "/session?limit=2&roots=true" -> { assertEquals(1, version); Json.array(rows.take(2)) }
                    "/session?limit=4&roots=true" -> { assertEquals(1, version); Json.array(rows) }
                    "/session?limit=2&roots=true&archivedOnly=true" -> { assertEquals(2, version); Json.array(rows.take(2)) }
                    "/session?limit=1000&cursor=next" -> Json.array(rows.drop(2))
                    else -> error("Unexpected archive request: $path")
                }
            }
            f.nextCursor = { if (it.contains("archivedOnly")) "next" else null }
            val page = f.send("GET", "/session?limit=1&roots=true&archivedOnly=true&directory=%2Forigin")!!.asJsonObject
            assertEquals("root", page.arr("items")!!.single().asObjectOrNull().str("id"))
            assertEquals(false, page.bool("hasMore"))
        }
    }

    @Test fun `scoped archives count only visible archived roots in the current project`() {
        val f = Fixture(scope = "project")
        fun archived(id: String) = f.session(id, "/origin/sub").apply { obj("time")!!.addProperty("archived", 1) }
        val list = ServerList(listOf(listOf(f.session("live", "/origin"), archived("a")), listOf(archived("b"))))
        f.serve(list)
        val page = f.send("GET", "/session?limit=1&roots=true&archivedOnly=true")!!.asJsonObject
        assertEquals("a", page.arr("items")!!.single().asObjectOrNull().str("id"))
        assertEquals(true, page.bool("hasMore"))
        assertEquals("/experimental/session?limit=2&roots=true&archivedOnly=true", list.requested.first())
    }

    @Test fun `scoped catalog pages read further server-wide pages until the page is full`() {
        val fixture = Fixture(scope = "project")
        val list = ServerList(listOf(
            fixture.foreign("a", 1_000),
            fixture.foreign("b", 997) + listOf(fixture.session("ses_n1", "/origin/n1"), fixture.session("ses_n2", "/origin/n2"),
                fixture.session("ses_t1", "/worktrees/one")),
            (1..5).map { fixture.session("ses_late$it", "/origin/late$it") },
            listOf(fixture.session("ses_unread", "/origin/unread")),
        ))
        fixture.serve(list)
        val page = fixture.page(4)
        assertEquals(4, page.arr("items")!!.size())
        assertEquals(true, page.bool("hasMore"))
        assertNull(page.get("incomplete"))
        // The third page fills it: the fourth is never read.
        assertEquals(listOf("/experimental/session?limit=1000", "/experimental/session?limit=1000&cursor=c1",
            "/experimental/session?limit=1000&cursor=c2"), list.requested)
        assertTrue(fixture.calls.filter { it.path.startsWith("/experimental/session") }.all { it.unscoped })
    }

    @Test fun `scoped catalog pages end with the list, including a trailing empty page`() {
        val fixture = Fixture(scope = "descendants")
        val list = ServerList(listOf(
            listOf(fixture.session("ses_n1", "/origin/n1")) + fixture.foreign("a", 999),
            listOf(fixture.session("ses_n2", "/origin/n2")),
        ), trailingCursor = true)
        fixture.serve(list)
        val page = fixture.page(10)
        assertEquals(setOf("ses_n1", "ses_n2"), page.arr("items")!!.map { it.asJsonObject.str("id") }.toSet())
        assertEquals(false, page.bool("hasMore"))
        assertEquals(3, list.requested.size)
    }

    @Test fun `a scoped catalog read stops at its page bound and reports itself incomplete`() {
        val fixture = Fixture(scope = "project")
        val list = ServerList((0 until 25).map { index -> fixture.foreign("p$index", 1_000) } +
            listOf(listOf(fixture.session("ses_deep", "/origin/deep"))))
        fixture.serve(list)
        val page = fixture.page(10)
        assertEquals(0, page.arr("items")!!.size())
        assertEquals(true, page.bool("hasMore"))
        assertEquals(true, page.bool("incomplete"))
        assertEquals(20, list.requested.size)
    }

    @Test fun `paging counts only sessions this window owns and shows`() {
        val fixture = Fixture(scope = "project")
        val apps = SessionCatalog("/origin/apps", { listOf("/origin/apps") }, { "directory" }, { null }, { null }, { 1 }, Executor { it.run() },
            owners = fixture.owners)
        fixture.owners.register(apps)
        fixture.store.hideSession("ses_hidden")
        val list = ServerList(listOf(
            (0 until 400).map { fixture.session("ses_apps$it", "/origin/apps") } + listOf(fixture.session("ses_hidden", "/origin/h"),
                fixture.session("ses_mine1", "/origin/one")) + fixture.foreign("a", 598),
            // The same session again after an update while paging, and the other window's sessions on every page.
            listOf(fixture.session("ses_mine1", "/origin/one"), fixture.session("ses_mine2", "/worktrees/two")) +
                (0 until 998).map { fixture.session("ses_apps_b$it", "/origin/apps") },
            listOf(fixture.session("ses_mine3", "/origin/three")),
        ))
        fixture.serve(list)
        val page = fixture.page(2)
        assertEquals(listOf("ses_mine1", "ses_mine2"), page.arr("items")!!.map { it.asJsonObject.str("id") }.sortedBy { it })
        assertEquals(true, page.bool("hasMore"))
        // Hidden, duplicate and other-window rows did not count toward the page.
        assertEquals(3, list.requested.size)
        assertNull(apps.ownedDirectory("ses_mine2"))
        assertEquals("/worktrees/two", fixture.catalog.ownedDirectory("ses_mine2"))
        assertFalse(fixture.catalog.ownsSession("ses_apps0"))
    }

    @Test fun `pending snapshots recover prompts in owned folders however long ago they were seen`() {
        val fixture = Fixture(scope = "project")
        fixture.catalog.loadProjects()
        // An old folder, then more than 64 newer ones: the old one is no longer among the recent folders.
        fixture.catalog.observe(fixture.session("ses_old", "/origin/old"))
        (0 until 80).forEach { fixture.catalog.observe(fixture.session("ses_recent$it", "/origin/recent$it")) }
        assertFalse("/origin/old" in fixture.catalog.ownedDirectories())
        fixture.records["ses_restart"] = fixture.session("ses_restart", "/worktrees/restart")
        fixture.records["ses_unrelated"] = fixture.session("ses_unrelated", "/elsewhere", projectID = "prj_other")
        fixture.records["ses_apps"] = fixture.session("ses_apps", "/origin/apps")
        val apps = SessionCatalog("/origin/apps", { listOf("/origin/apps") }, { "directory" }, { null }, { null }, { 1 }, Executor { it.run() },
            owners = fixture.owners)
        fixture.owners.register(apps)
        // A prompt this host saw before the webview reloaded, in a folder with no other activity.
        fixture.catalog.observe(fixture.session("ses_known", "/worktrees/known"))
        fixture.pending["per_known"] = "ses_known"
        val active = listOf("ses_old", "ses_restart", "ses_unrelated", "ses_apps")
        fixture.responder = { method, path, directory ->
            when {
                path == "/api/session/active" -> Json.obj("data" to Json.obj(*active.map { it to Json.obj("type" to "running") }.toTypedArray()))
                method == "GET" && path == "/session/ses_restart" -> fixture.records["ses_restart"]
                method == "GET" && path == "/session/ses_unrelated" -> fixture.records["ses_unrelated"]
                method == "GET" && path == "/session/ses_apps" -> fixture.records["ses_apps"]
                path == "/permission" -> Json.array(when (directory) {
                    "/origin/old" -> listOf(Json.obj("id" to "per_old", "sessionID" to "ses_old"))
                    "/worktrees/restart" -> listOf(Json.obj("id" to "per_restart", "sessionID" to "ses_restart"))
                    "/worktrees/known" -> listOf(Json.obj("id" to "per_known", "sessionID" to "ses_known"))
                    "/elsewhere" -> listOf(Json.obj("id" to "per_unrelated", "sessionID" to "ses_unrelated"))
                    "/origin/apps" -> listOf(Json.obj("id" to "per_apps", "sessionID" to "ses_apps"))
                    else -> emptyList()
                })
                else -> JsonArray()
            }
        }
        val snapshot = fixture.send("GET", "/permission")!!.asJsonArray.map { it.asJsonObject.str("id") }.toSet()
        assertEquals(setOf("per_old", "per_restart", "per_known"), snapshot)
        // Another project's folder and another window's exact folder are never queried.
        val queried = fixture.calls.filter { it.path == "/permission" }.mapNotNull { it.directory }.toSet()
        assertFalse("/elsewhere" in queried || "/origin/apps" in queried)
        // Located sessions are not read again.
        val reads = fixture.calls.count { it.path.startsWith("/session/ses_") }
        fixture.send("GET", "/permission")
        assertEquals(reads, fixture.calls.count { it.path.startsWith("/session/ses_") })
    }

    @Test fun `removed worktrees preserve pending ownership and do not suppress healthy locations`() {
        val f = Fixture(scope = "project")
        f.moved()
        f.catalog.observe(f.session("ses_tree", "/tree"))
        f.catalog.observe(f.session("ses_hidden", "/tree"))
        f.store.hideSession("ses_hidden")
        val local = Json.obj("id" to "req", "sessionID" to "ses_local")
        val failure = "404 Location not found"
        f.responder = { _, path, dir ->
            when {
                dir in listOf("/tree", "/dest") -> error(failure)
                path == "/session/status" -> Json.obj("ses_local" to Json.obj("type" to "busy"))
                path == "/api/session/active" -> Json.obj("data" to Json.obj())
                else -> Json.array(listOf(local))
            }
        }
        for (route in listOf("/permission", "/question")) {
            val response = f.send("GET", route)!!.asJsonObject
            assertEquals(local, response.arr("items")!!.single())
            assertEquals(setOf("ses_conv", "ses_child", "ses_tree"), response.arr("unavailableSessionIDs")!!.strings().toSet())
        }
        assertTrue(f.send("GET", "/session/status")!!.asJsonObject.has("ses_local"))
        // Later polls of every kind leave the removed folders alone.
        assertEquals(setOf("/tree", "/dest"), f.calls.mapNotNull { it.directory }.filter { it != "/origin" }.toSet())
        assertEquals(2, f.calls.count { it.directory == "/tree" || it.directory == "/dest" })
        f.responder = { _, _, _ -> error("404 Location not found") }
        assertThrows(IllegalStateException::class.java) { f.send("GET", "/question") }

        val other = Fixture(scope = "project")
        other.moved()
        other.responder = { _, path, dir -> if (dir == "/dest") error("404 Unknown endpoint")
            else if (path == "/api/session/active") Json.obj("data" to Json.obj()) else JsonArray() }
        assertThrows(IllegalStateException::class.java) { other.send("GET", "/permission") }
    }

    @Test fun `an active session that cannot be located rejects the pending snapshot`() {
        val fixture = Fixture(scope = "project")
        fixture.responder = { _, path, _ ->
            when (path) {
                "/api/session/active" -> Json.obj("data" to Json.obj("ses_lost" to Json.obj("type" to "running")))
                "/session/ses_lost" -> Json.obj("id" to "ses_other", "directory" to "/origin/lost")
                else -> JsonArray()
            }
        }
        assertEquals("Could not resolve pending request session ancestry",
            assertThrows(IllegalStateException::class.java) { fixture.send("GET", "/permission") }.message)
    }

    @Test fun `startup reads succeed while the project cannot be identified, and say what they leave out`() {
        for (version in listOf(1, 2)) {
            val f = Fixture(scope = "project", version = version)
            f.project = null
            f.records["ses_nested"] = f.session("ses_nested", "/origin/nested")
            f.records["ses_tree"] = f.session("ses_tree", "/worktrees/feature")
            f.records["ses_moved"] = f.session("ses_moved", "/worktrees/next")
            f.store.hideSession("ses_hidden")
            f.pending["per_moved"] = "ses_moved"; f.pending["per_hidden"] = "ses_hidden"
            var identified: JsonElement? = null
            f.responder = { _, path, directory ->
                when {
                    path.startsWith("/experimental/session") || path.startsWith("/session?") -> Json.array(listOf(f.records["ses_nested"], f.records["ses_tree"]))
                    path == "/api/session/active" -> Json.obj("data" to Json.obj("ses_tree" to Json.obj("type" to "running")))
                    path == "/session/status" -> Json.obj("ses_tree" to Json.obj("type" to "busy"))
                    path == "/project/current" -> identified ?: error("503 Project unavailable")
                    path == "/permission" -> Json.array(when (directory) {
                        "/worktrees/feature" -> listOf(Json.obj("id" to "per_tree", "sessionID" to "ses_tree"))
                        "/worktrees/next" -> listOf(Json.obj("id" to "per_moved", "sessionID" to "ses_moved"))
                        else -> emptyList()
                    })
                    path.startsWith("/session/") -> f.records[path.removePrefix("/session/")] ?: error("404 Session not found")
                    else -> JsonArray()
                }
            }
            val page = f.page(10)
            assertEquals(listOf("ses_nested"), page.arr("items")!!.map { it.asJsonObject.str("id") })
            assertEquals(true, page.bool("folderOnly"))
            // Worktree prompts are named as undecided rather than dropped, and hidden chats stay hidden.
            val pending = f.send("GET", "/permission")!!.asJsonObject
            assertEquals(0, pending.arr("items")!!.size())
            val undecided = pending.arr("unavailableSessionIDs")!!.strings().toSet()
            assertTrue("ses_moved" in undecided)
            assertEquals(version == 2, "ses_tree" in undecided)
            assertFalse("ses_hidden" in undecided)
            assertEquals(true, f.send("POST", ApiRoutes.Endpoints.SESSION_HISTORY_FOLDER_ONLY)?.asBoolean)
            assertEquals(false, f.send("POST", ApiRoutes.Endpoints.SESSION_HISTORY_FOLDER_ONLY)?.asBoolean)

            // The history menu reports the failure and keeps the saved scope.
            assertThrows(IllegalStateException::class.java) { f.send("GET", scopePath) }
            assertThrows(IllegalStateException::class.java) { f.send("POST", scopePath, Json.obj("scope" to "directory")) }
            assertEquals("project", f.store.sessionHistoryScope)
            identified = Json.obj("id" to "prj_repo", "vcs" to "git")
            assertEquals("project", f.send("GET", scopePath).asObjectOrNull().str("scope"))
            assertEquals(1, f.restored)

            val restored = f.page(10)
            assertEquals(setOf("ses_nested", "ses_tree"), restored.arr("items")!!.map { it.asJsonObject.str("id") }.toSet())
            assertNull(restored.get("folderOnly"))
            assertTrue("per_moved" in f.send("GET", "/permission")!!.asJsonArray.map { it.asJsonObject.str("id") })
        }
    }

    @Test fun `a project whose version control cannot be read is not taken for a plain folder`() {
        val f = Fixture(scope = "project")
        f.responder = { _, path, _ ->
            when (path) {
                "/project/current" -> Json.obj("id" to "prj_repo", "worktree" to "/origin")
                "/project" -> error("503 Project list unavailable")
                else -> JsonArray()
            }
        }
        assertThrows(IllegalStateException::class.java) { f.send("GET", scopePath) }
        assertThrows(IllegalStateException::class.java) { f.send("POST", scopePath, Json.obj("scope" to "project")) }
        assertEquals("project", f.store.sessionHistoryScope)
    }

    @Test fun `scoped catalog pages list nested and worktree sessions this window owns`() {
        val fixture = Fixture(scope = "project")
        val other = SessionCatalog("/origin/apps", { listOf("/origin/apps") }, { "directory" }, { null }, { null }, { 1 }, Executor { it.run() },
            owners = fixture.owners)
        fixture.owners.register(other)
        fixture.responder = { _, path, _ ->
            when {
                path.startsWith("/experimental/session") -> Json.array(listOf(
                    fixture.session("ses_root", "/origin"), fixture.session("ses_nested", "/origin/nested"),
                    fixture.session("ses_apps", "/origin/apps"), fixture.session("ses_tree", "/worktrees/feature"),
                    fixture.session("ses_foreign", "/elsewhere", projectID = "prj_other")))
                else -> JsonArray()
            }
        }
        val page = fixture.send("GET", "/session?limit=10")!!.asJsonObject
        assertEquals(setOf("ses_root", "ses_nested", "ses_tree"), page.arr("items")!!.map { it.asJsonObject.str("id") }.toSet())
        assertEquals(false, page.bool("hasMore"))
        val listing = fixture.calls.single { it.path.startsWith("/experimental/session") }
        assertTrue(listing.unscoped)
        assertEquals("/experimental/session?limit=1000", listing.path)
        // Their prompts are then owned by this window.
        assertEquals("/worktrees/feature", fixture.catalog.ownedDirectory("ses_tree"))
        assertNull(other.ownedDirectory("ses_tree"))

        // The `directory` scope keeps OpenCode's exact listing.
        fixture.store.sessionHistoryScope = "directory"
        fixture.calls.clear()
        fixture.send("GET", "/session?limit=10")
        assertEquals(listOf("/session?limit=10"), fixture.calls.map { it.path })
    }
}
