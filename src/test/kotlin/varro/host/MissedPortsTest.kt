package varro.host

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import varro.protocol.*
import varro.store.VarroStore
import varro.server.OpenCodeResponse
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class MissedPortsTest {
    @JvmField @Rule val temporary = TemporaryFolder()

    private fun item(id: String = "queued", owner: String = "sidebar", session: String = "s") =
        Json.obj("id" to id, "ownerViewId" to owner, "sessionId" to session, "text" to "do work", "paused" to false)

    @Test fun `queue persistence retains automatic attachment identity without dropping explicit files`() {
        val queued = item().apply {
            add("queuedContext", Json.obj(
                "currentDocumentEnabled" to true,
                "autoAttachedFilePath" to "/workspace/app.kt",
                "editorContext" to Json.obj("workspacePath" to "/workspace"),
            ))
            add("droppedFiles", Json.array(listOf(
                Json.obj("path" to "/workspace/app.kt", "type" to "file"),
                Json.obj("path" to "/workspace/manual.kt", "type" to "file", "attachmentSequence" to 1),
            )))
        }
        val path = temporary.root.toPath().resolve("queue.json")
        val queue = QueuedDispatches(path, JsonArray())
        queue.update("sidebar", Json.array(listOf(queued)))
        queued.obj("queuedContext")!!.addProperty("autoAttachedFilePath", "/changed.kt")
        val restored = QueuedDispatches(path, JsonArray()).messages()[0].asJsonObject
        assertEquals("/workspace/app.kt", restored.obj("queuedContext").str("autoAttachedFilePath"))
        assertEquals(2, restored.arr("droppedFiles")!!.size())
        val store = VarroStore().apply { queuedMessages = Json.array(listOf(restored)) }
        val reloaded = VarroStore().apply { loadState(store.state) }
        assertEquals(restored, reloaded.queuedMessages[0])
    }

    @Test fun `queue admissions survive crashes and suppress stale renderer snapshots`() {
        val path = temporary.root.toPath().resolve("queue.json")
        val initial = Json.array(listOf(item()))
        val queue = QueuedDispatches(path, initial)
        val lease = queue.claim("sidebar", "s", "queued", false)!!
        assertNull(queue.claim("editor", "s", "queued", false))
        val request = Json.obj("method" to "POST", "path" to "/session/s/prompt_async",
            "body" to Json.obj("messageID" to "msg_unique"),
            "queuedMessageDispatch" to Json.obj("itemId" to "queued", "lease" to lease))
        assertFalse(queue.admit("editor", request))
        assertTrue(queue.admit("sidebar", request))
        assertFalse(queue.admit("sidebar", request))
        val recovered = QueuedDispatches(path, JsonArray())
        assertTrue(recovered.messages()[0].asJsonObject.bool("paused")!!)
        assertNull(recovered.claim("sidebar", "s", "queued", true))
        recovered.update("sidebar", JsonArray())
        assertEquals(1, recovered.messages().size())
        val cursors = mutableListOf<String?>()
        recovered.recover { session, cursor ->
            assertEquals("s", session)
            cursors += cursor
            when (cursor) {
                null -> OpenCodeResponse(JsonArray(), "older")
                "older" -> OpenCodeResponse(Json.array(listOf(Json.obj("info" to Json.obj("id" to "msg_unique")))), "never-read")
                else -> throw AssertionError("Read past the confirmed delivery")
            }
        }
        assertEquals(listOf(null, "older"), cursors)
        assertEquals(0, recovered.messages().size())
        recovered.update("sidebar", initial)
        assertEquals(0, recovered.messages().size())
        assertEquals(0, QueuedDispatches(path, initial).messages().size())
    }

    @Test fun `queue keeps owner isolation and retires completed session claims`() {
        val initial = Json.array(listOf(item(), item("editor-item", "editor", "other")))
        val queue = QueuedDispatches(temporary.root.toPath().resolve("queue.json"), initial)
        queue.update("sidebar", Json.array(listOf(item(), item("stolen", "editor"))))
        assertEquals(listOf("editor-item", "queued"), queue.messages().map { it.asJsonObject.str("id") })
        val lease = queue.claim("sidebar", "s", "queued", false)!!
        queue.release("sidebar", "s", "queued", lease + 1)
        assertEquals(lease, queue.claim("sidebar", "s", "queued", false))
        val request = Json.obj("method" to "POST", "path" to "/session/s/prompt_async", "body" to JsonObject(),
            "queuedMessageDispatch" to Json.obj("itemId" to "queued", "lease" to lease))
        assertTrue(queue.admit("sidebar", request))
        assertNotNull(request.obj("body").str("messageID"))
        queue.complete(request, true)
        queue.update("sidebar", Json.array(listOf(item("next"))))
        assertNotNull(queue.claim("sidebar", "s", "next", false))
    }

    @Test fun `queue snapshots acknowledge each view without losing ids on host dispatch updates`() {
        val path = temporary.root.toPath().resolve("queue.json")
        val queue = QueuedDispatches(path, JsonArray())
        assertFalse(queue.snapshot("sidebar").has("mutationId"))
        queue.update("sidebar", Json.array(listOf(item())), "sidebar-1")
        val older = queue.snapshot("sidebar")
        queue.update("sidebar", Json.array(listOf(item(), item("next"))), "sidebar-2")
        queue.update("editor", Json.array(listOf(item("editor-item", "editor", "other"))), "editor-1")
        assertEquals("sidebar-1", older.str("mutationId"))
        assertEquals(1, older.arr("messages")!!.size())
        assertEquals("sidebar-2", queue.snapshot("sidebar").str("mutationId"))
        assertEquals("editor-1", queue.snapshot("editor").str("mutationId"))

        val lease = queue.claim("sidebar", "s", "queued", false)!!
        val request = Json.obj("method" to "POST", "path" to "/session/s/prompt_async", "body" to JsonObject(),
            "queuedMessageDispatch" to Json.obj("itemId" to "queued", "lease" to lease))
        assertTrue(queue.admit("sidebar", request))
        queue.complete(request, true)
        val snapshot = queue.snapshot("sidebar")
        assertEquals("sidebar-2", snapshot.str("mutationId"))
        assertEquals(setOf("next", "editor-item"), snapshot.arr("messages")!!.map { it.asJsonObject.str("id") }.toSet())
        assertFalse(QueuedDispatches(path, JsonArray()).snapshot("sidebar").has("mutationId"))
    }

    @Test fun `uncertain queue failure remains paused after transport failure and restart`() {
        val path = temporary.root.toPath().resolve("queue.json")
        val queue = QueuedDispatches(path, Json.array(listOf(item())))
        val lease = queue.claim("sidebar", "s", "queued", false)!!
        val request = Json.obj("method" to "POST", "path" to "/session/s/prompt_async", "body" to JsonObject(),
            "queuedMessageDispatch" to Json.obj("itemId" to "queued", "lease" to lease))
        assertTrue(queue.admit("sidebar", request))
        queue.complete(request, false)
        val recovered = QueuedDispatches(path, JsonArray())
        recovered.recover { _, cursor ->
            if (cursor != null) error("server offline")
            OpenCodeResponse(JsonArray(), "older")
        }
        recovered.recover { _, _ -> OpenCodeResponse(JsonArray()) }
        assertEquals(1, recovered.messages().size())
        assertNull(recovered.claim("sidebar", "s", "queued", true))
    }

    @Test fun `recycle retains the complete tree and restore preserves session identities`() {
        val store = VarroStore().apply {
            listOf("root", "child", "other").forEach { setUnreadCompletion(it, true) }
        }
        val sessions = linkedMapOf("root" to Json.obj("id" to "root", "directory" to "/workspace", "time" to JsonObject()),
            "child" to Json.obj("id" to "child", "parentID" to "root", "directory" to "/workspace", "time" to Json.obj("archived" to 50)))
        val deleted = mutableListOf<String>()
        val interrupted = mutableListOf<String>()
        val trash = SessionTrash(store, { method, path, body, _ ->
            val id = path.split('/')[2]
            when {
                path == "/session/status" -> Json.obj("root" to Json.obj("type" to "busy"), "child" to Json.obj("type" to "retry"),
                    "other" to Json.obj("type" to "busy"))
                path.endsWith("/abort") -> {
                    assertEquals(Json.obj("hold" to true), body)
                    interrupted.add(id)
                    Json.toElement(true)
                }
                method == "DELETE" -> { deleted.add(id); Json.toElement(true) }
                path.endsWith("/children") -> Json.array(if (id == "root") listOf(sessions["child"]) else emptyList())
                method == "PATCH" -> sessions[id]!!.apply { add("time", body.asObjectOrNull().obj("time")) }.deepCopy()
                else -> sessions[id]!!.deepCopy()
            }
        }, { 1000 })
        trash.recycle("root", "/workspace")
        assertEquals(listOf("root", "child"), interrupted)
        assertTrue(trash.isHidden("root"))
        assertTrue(trash.isHidden("child"))
        assertFalse(trash.isHidden("other"))
        assertTrue(deleted.isEmpty())
        assertEquals(2, store.recycleBin[0].asJsonObject.arr("sessions")!!.size())
        assertEquals(1, store.unreadCompletionCount)
        trash.remove("root", true)
        assertFalse(trash.isHidden("root"))
        assertFalse(trash.isHidden("child"))
        assertTrue(sessions["root"].obj("time")!!.get("archived").isJsonNull)
        assertEquals(50L, sessions["child"].obj("time").long("archived"))
        assertEquals(0, store.recycleBin.size())
        trash.recycle("root", "/workspace")
        assertEquals(emptyList<String>(), trash.empty(mapOf("root" to 999L, "other" to 1000L)))
        assertFalse(trash.remove("root", false, 999))
        assertTrue(deleted.isEmpty())
        assertEquals(listOf("root"), trash.empty(mapOf("root" to 1000L)))
        assertEquals(listOf("root"), deleted)
    }

    @Test fun `unread completions count each chat once until it is read or gone`() {
        val store = VarroStore()
        listOf("a", "b", "c", "a").forEach { store.setUnreadCompletion(it, true) }
        assertEquals(3, store.unreadCompletionCount)
        store.setUnreadCompletion("a", false)
        store.forgetUnreadCompletions(listOf("b", "missing"))
        assertEquals(1, store.unreadCompletionCount)
    }

    @Test fun `failed restore and failed permanent deletion retain tombstones`() {
        val store = VarroStore().apply { recycleBin = Json.array(listOf(Json.obj("rootID" to "old", "deletedAt" to 1,
            "sessions" to Json.array(listOf(Json.obj("id" to "old")))))) }
        val trash = SessionTrash(store, { _, _, _, _ -> error("503 unavailable") })
        assertThrows(IllegalStateException::class.java) { trash.remove("old", true) }
        assertEquals(1, store.recycleBin.size())
        assertThrows(IllegalStateException::class.java) { trash.empty(mapOf("old" to 1L)) }
        assertEquals(1, store.recycleBin.size())
    }

    @Test fun `expired retained session is deleted before the tombstone is removed`() {
        val store = VarroStore().apply { recycleBin = Json.array(listOf(Json.obj("rootID" to "expired",
            "deletedAt" to 1, "expiresAt" to 5, "sessions" to JsonArray()))) }
        var removed = false
        val trash = SessionTrash(store, { method, path, _, _ ->
            if (path == "/session/expired/children") return@SessionTrash JsonArray()
            assertEquals("/session/expired", path)
            if (method == "GET") Json.obj("id" to "expired", "time" to Json.obj("archived" to 2, "updated" to 2))
            else {
                assertEquals("DELETE", method)
                assertEquals(1, store.recycleBin.size()); removed = true; Json.toElement(true)
            }
        }, { 10 })
        assertEquals(0, trash.list().size())
        assertTrue(removed)
    }

    @Test fun `expiry never deletes a tree that was restored or resumed elsewhere`() {
        val day = 24L * 60 * 60 * 1000
        for (current in listOf(
            Json.obj("id" to "root", "time" to Json.obj("updated" to 2 * day)),
            Json.obj("id" to "root", "time" to Json.obj("archived" to day, "updated" to 3 * day)),
        )) {
            val store = VarroStore().apply { recycleBin = Json.array(listOf(Json.obj("rootID" to "root",
                "deletedAt" to day, "expiresAt" to 8 * day, "sessions" to JsonArray()))) }
            val calls = mutableListOf<String>()
            val trash = SessionTrash(store, { method, _, _, _ -> calls += method; current }, { 9 * day })
            assertEquals(0, trash.list().size())
            assertEquals(listOf("GET"), calls)
        }
    }

    @Test fun `expiry keeps a chat whose side threads would be deleted with it`() {
        for (sides in listOf("root", "child", "none", "offline")) {
            var clock = 100L
            val records = listOf(Json.obj("id" to "root"), Json.obj("id" to "child", "parentID" to "root")).associateBy { it.str("id")!! }
            val calls = mutableListOf<String>()
            val trash = SessionTrash(VarroStore(), { method, path, body, _ ->
                calls += "$method $path"
                val id = path.split('/')[2]
                when {
                    path == "/session/status" -> Json.obj()
                    path.endsWith("/children") -> Json.array(records.values.filter { it.str("parentID") == id })
                    path.endsWith("/side-threads") -> if (sides == "offline") error("503 offline")
                        else Json.array(if (id == sides) listOf(Json.obj("id" to "side")) else emptyList<Any>())
                    method == "PATCH" -> records[id]!!.apply { add("time", Json.obj("archived" to body.asObjectOrNull().obj("time").long("archived"), "updated" to 100)) }
                    method == "DELETE" -> Json.toElement(true)
                    else -> records[id]
                }
            }, { clock }, supportsSideThreads = { true })
            trash.recycle("root", null)
            clock += SessionTrash.RETENTION_MS + 1
            val kept = sides != "none"
            assertEquals(sides, if (kept) 1 else 0, trash.list().size())
            assertEquals(sides, !kept, "DELETE /session/root" in calls)
            if (kept) assertTrue("The user can still delete it", trash.remove("root", false, 100))
        }
    }

    @Test fun `a failing expiry purge keeps the bin listable`() {
        val store = VarroStore().apply { recycleBin = Json.array(listOf(
            Json.obj("rootID" to "broken", "expiresAt" to 5, "sessions" to JsonArray()),
            Json.obj("rootID" to "fresh", "expiresAt" to 50, "sessions" to JsonArray()),
        )) }
        val trash = SessionTrash(store, { _, _, _, _ -> error("503 unavailable") }, { 10 })
        assertEquals(listOf("broken", "fresh"), trash.list().map { it.asJsonObject.str("rootID") })
    }

    @Test fun `expiry verifies the entire archived tree before deleting the root`() {
        for (change in listOf("unchanged", "updated", "renamed", "resumed", "rearchived", "new child", "missing child", "offline")) {
            var clock = 100L
            val records = listOf("root" to null, "child" to "root", "leaf" to "child").associate { (id, parent) ->
                id to Json.obj("id" to id, "parentID" to parent, "time" to Json.obj("updated" to 1))
            }.toMutableMap()
            var deleted = false
            val trash = SessionTrash(VarroStore(), { method, path, body, _ ->
                val id = path.split('/')[2]
                when {
                    path == "/session/status" -> Json.obj()
                    path.endsWith("/children") -> {
                        if (change == "offline" && clock > 100 && id == "child") error("503 offline")
                        Json.array(records.values.filter { it.str("parentID") == id })
                    }
                    method == "GET" -> records.getValue(id)
                    method == "PATCH" -> records.getValue(id).apply {
                        obj("time")!!.apply { add("archived", body.asObjectOrNull().obj("time")!!.get("archived")); addProperty("updated", clock) }
                    }
                    else -> { assertEquals("DELETE", method); assertEquals("root", id); deleted = true; Json.toElement(true) }
                }
            }, { clock })
            trash.recycle("root", null)
            val time = records.getValue("leaf").obj("time")!!
            when (change) {
                "updated" -> time.addProperty("updated", clock + 1)
                "renamed" -> records.getValue("leaf").addProperty("title", "Continued elsewhere")
                "resumed" -> time.remove("archived")
                "rearchived" -> time.addProperty("archived", clock + 1)
                "new child" -> records["new"] = Json.obj("id" to "new", "parentID" to "leaf")
                "missing child" -> records.remove("leaf")
            }
            clock += SessionTrash.RETENTION_MS
            assertEquals(change, if (change == "offline") 1 else 0, trash.list().size())
            assertEquals(change, change == "unchanged", deleted)
        }
    }

    @Test fun `old tree without post-archive timestamps needs manual deletion`() {
        val root = Json.obj("id" to "root", "time" to Json.obj("archived" to 10, "updated" to 10))
        val child = Json.obj("id" to "child", "parentID" to "root", "time" to root.obj("time"))
        val store = VarroStore().apply { recycleBin = Json.array(listOf(Json.obj("rootID" to "root",
            "sessions" to listOf(root, child), "deletedAt" to 10, "expiresAt" to 11))) }
        val trash = SessionTrash(store, { method, path, _, _ ->
            assertEquals("GET", method)
            when (path) {
                "/session/root" -> root
                "/session/root/children" -> Json.array(listOf(child))
                "/session/child/children" -> JsonArray()
                else -> error(path)
            }
        }, { 12 })
        assertEquals(1, trash.list().size())
    }

    @Test fun `unconfirmed deletion keeps the recycle entry until absence is confirmed`() {
        val store = VarroStore().apply { recycleBin = Json.array(listOf(Json.obj("rootID" to "root", "deletedAt" to 1,
            "root" to Json.obj("directory" to "/owner"), "sessions" to JsonArray()))) }
        var absent = false
        val trash = SessionTrash(store, { method, path, _, directory ->
            assertEquals("/session/root", path)
            assertEquals("/owner", directory)
            if (method == "DELETE") Json.toElement(false)
            else if (absent) error("404 Not Found") else Json.obj("id" to "root")
        })
        assertThrows(IllegalStateException::class.java) { trash.empty(mapOf("root" to 1L)) }
        assertEquals(1, store.recycleBin.size())
        absent = true
        trash.empty(mapOf("root" to 1L))
        assertEquals(0, store.recycleBin.size())
    }

    @Test fun `judge uses deny-all helper permissions and cleans up after failure`() {
        val calls = mutableListOf<String>()
        val hidden = mutableListOf<String>()
        val judge = PermissionJudge({ "provider/model" }, { method, path, body, timeout ->
            calls.add("$method $path")
            assertTrue(timeout in 1..20000)
            when ("$method $path") {
                "POST /session" -> {
                    val rules = body.asObjectOrNull().arr("permission")!!
                    assertEquals("deny", rules[0].asJsonObject.str("action"))
                    Json.obj("id" to "helper")
                }
                "POST /session/helper/message" -> {
                    assertEquals("model", body.asObjectOrNull().obj("model").str("modelID"))
                    error("timeout")
                }
                else -> Json.toElement(true)
            }
        }, hidden::add)
        val result = judge.judge(Json.obj("permission" to Json.obj("type" to "bash", "sessionID" to "s", "title" to "npm test")))
        assertEquals("ask", result.str("decision"))
        assertEquals(listOf("helper"), hidden)
        assertEquals("DELETE /session/helper", calls.last())
    }

    @Test fun `judge parses structured contracts and rejects malformed decisions`() {
        listOf("structured", "structured_output", "structuredOutput").forEach { key ->
            assertEquals("allow", PermissionJudge.parseDecision(Json.obj("info" to Json.obj(key to
                Json.obj("decision" to "allow", "reason" to "Local tests", "actionSummary" to "Run local tests")))).str("decision"))
        }
        assertEquals("ask", PermissionJudge.parseDecision(Json.obj("parts" to Json.array(listOf(
            Json.obj("type" to "text", "text" to "Sure, allow it"))))).str("decision"))
        val judge = PermissionJudge({ "" }, { _, _, _, _ -> fail("External paths must not reach a model"); null }, {})
        assertEquals("ask", judge.judge(Json.obj("permission" to Json.obj("permission" to "external_directory", "sessionID" to "s"))).str("decision"))
    }

    @Test fun `permission save applies server rules and rejects invalid actions`() {
        val rules = listOf(PermissionRule("bash", "npm test", "allow"))
        val service = SessionRules { method, path, body, directory ->
            assertEquals("/session/s", path); assertEquals("/workspace", directory)
            if (method == "PATCH") assertEquals(rules.toJson(), body.asObjectOrNull().arr("permission"))
            Json.obj("id" to "s", "permission" to body.asObjectOrNull().arr("permission"))
        }
        assertEquals(rules, service.update("s", rules, null, "/workspace"))
        assertThrows(IllegalStateException::class.java) { SessionRules { _, _, _, _ -> error("offline") }.update("s", rules, null, null) }
        assertThrows(IllegalArgumentException::class.java) {
            PermissionService.validateRules(Json.array(listOf(Json.obj("permission" to "bash", "pattern" to "*", "action" to "approve"))))
        }
    }

    @Test fun `permission allow validates pending session and leaves the reply to the webview`() {
        val calls = mutableListOf<String>()
        val request = { method: String, path: String, _: JsonElement?, _: String? ->
            calls.add("$method $path")
            when (path) {
                "/permission" -> Json.array(listOf(Json.obj("id" to "p", "sessionID" to "s", "permission" to "bash", "always" to listOf("npm test"))))
                "/session/s" -> Json.obj("id" to "s", "directory" to "/workspace", "permission" to JsonArray())
                else -> Json.toElement(true)
            }
        }
        val service = PermissionService(SessionRules(request = request), request = request)
        assertThrows(IllegalStateException::class.java) { service.allow(Json.obj("sessionId" to "wrong", "permissionId" to "p"), false, null) }
        val rules = service.allow(Json.obj("sessionId" to "s", "permissionId" to "p"), false, null)
        assertEquals("npm test", rules[0].asJsonObject.str("pattern"))
        assertEquals("PATCH /session/s", calls.last())
        assertFalse(calls.any { it.startsWith("POST") })
    }

    @Test fun `permission configuration respects scalar capabilities`() {
        val input = Json.obj("bash" to Json.obj("npm test" to "allow"), "webfetch" to "ask")
        assertEquals(input, PermissionService.toConfig(PermissionService.fromConfig(input)))
        assertThrows(IllegalArgumentException::class.java) {
            PermissionService.toConfig(Json.array(listOf(Json.obj("permission" to "webfetch", "pattern" to "https://example.com", "action" to "allow"))))
        }
    }

    @Test fun `Markdown export includes tools reasoning attachments and safe code fences`() {
        val markdown = SessionTranscript.render(Json.obj("id" to "s", "title" to "A conversation"), Json.array(listOf(
            Json.obj("info" to Json.obj("role" to "user"), "parts" to listOf(Json.obj("type" to "text", "text" to "Please check"))),
            Json.obj("info" to Json.obj("role" to "assistant", "providerID" to "p", "modelID" to "m"), "parts" to listOf(
                Json.obj("type" to "reasoning", "text" to "Reasoning text"),
                Json.obj("type" to "tool", "tool" to "bash", "state" to Json.obj("status" to "completed", "input" to Json.obj("command" to "test"), "output" to "```\noutput")),
                Json.obj("type" to "file", "filename" to "report.pdf", "url" to "file:///report.pdf")),
            ))))
        assertTrue(markdown.startsWith("# A conversation"))
        listOf("## User", "## Assistant", "Reasoning text", "### Tool: bash", "````\n```\noutput\n````", "report.pdf", "Model: p/m").forEach { assertTrue(it, markdown.contains(it)) }
    }

    @Test fun `Ralph command evidence overrides false PASS reports without guessing repeated commands`() {
        val iteration = Json.obj("filesChanged" to JsonArray())
        val messages = Json.array(listOf(Json.obj("info" to Json.obj("id" to "a", "role" to "assistant", "tokens" to Json.obj("input" to 10, "output" to 3)),
            "parts" to listOf(Json.obj("type" to "tool", "id" to "tool", "tool" to "bash", "state" to Json.obj("status" to "completed",
                "input" to Json.obj("command" to "npm test"), "metadata" to Json.obj("exit" to 1))),
                Json.obj("type" to "text", "text" to "test: PASS\nfmt: SKIPPED - no files")))))
        RalphRunner.applyReport(iteration, "child", messages)
        assertEquals("fail", iteration.obj("verification").str("test"))
        assertEquals("pass", iteration.obj("verificationEvidence").obj("test").str("reportedVerdict"))
        assertEquals("failed", RalphRunner.verificationStatus(iteration.obj("verification")!!))
        RalphRunner.applyReport(iteration, "child", messages)
        assertEquals(13L, iteration.obj("tokens").long("total"))
        assertEquals("unverified", RalphRunner.verificationStatus(RalphRunner.parseVerification("test: SKIPPED")))
        assertEquals("fail", RalphRunner.parseVerification("- **test**: PASS\n1. test: FAIL").str("test"))
    }

    private fun config() = Json.obj("managerSessionId" to "manager", "workspaceDirectory" to "/workspace",
        "planDocPath" to "plan.md", "iterations" to 1, "promptTemplate" to "Implement {{planContent}}", "permissionMode" to "full")

    @Test fun `Ralph start and resume clear the manager Stop and cancellation wins during native setup`() {
        val pool = ContinuationPool(temporary.root.toPath())
        val idle = java.util.concurrent.LinkedBlockingQueue<String>()
        val starts = mutableListOf<String>()
        val posts = AtomicInteger()
        lateinit var runner: RalphRunner
        runner = RalphRunner(JsonObject(), "/workspace", {}, { state ->
            if (state.arr("activeIds")!!.isEmpty && state.obj("runs").obj("manager").str("status") == "stopped") idle.add("done")
        }, { _, path, _, _ ->
            if (path == "/session") Json.obj("id" to "child") else JsonArray()
        }, { _, _ -> "- [ ] Work" }, onStarted = { id, at ->
            starts.add(id)
            pool.prompted(id, null, at)
        }, postPrompt = { _, _, _, check ->
            runner.stopRunsOf(setOf("manager"))
            check()
            posts.incrementAndGet()
        })
        try {
            for (action in listOf("start", "resume")) {
                pool.stop("manager", true, 1)
                runner.handle("ralph/$action", Json.obj("managerSessionId" to "manager", "config" to config()))
                assertEquals("done", idle.poll(5, TimeUnit.SECONDS))
                assertFalse(pool.stopped("manager"))
            }
            assertEquals(listOf("manager", "manager"), starts)
            assertEquals(0, posts.get())
        } finally { runner.close() }
    }

    @Test fun `Ralph executes primary verification and repair with durable prompt ids`() {
        val saved = AtomicReference(JsonObject())
        val done = CountDownLatch(1)
        val created = AtomicInteger()
        val prompts = mutableListOf<String>()
        val history = mutableMapOf<String, JsonArray>()
        val runner = RalphRunner(JsonObject(), "/workspace", saved::set, { state ->
            if (state.obj("runs").obj("manager").str("status") in setOf("done", "failed", "incomplete")) done.countDown()
        }, { method, path, body, directory ->
            assertEquals("/workspace", directory)
            when {
                path == "/session" -> Json.obj("id" to "child${created.incrementAndGet()}")
                path == "/session/status" -> JsonObject()
                path.endsWith("/prompt_async") -> {
                    val child = path.split('/')[2]
                    val promptId = body.asObjectOrNull().str("messageID")!!
                    assertEquals(promptId, saved.get().obj("manager").arr("iterations")!!.last().asJsonObject.str("promptId"))
                    prompts.add(path)
                    val text = when (prompts.size) { 1 -> "Implemented item"; 2 -> "test: FAIL - error"; else -> "test: PASS" }
                    history[child] = Json.array(listOf(Json.obj("info" to Json.obj("id" to promptId, "role" to "user")),
                        Json.obj("info" to Json.obj("id" to "a${prompts.size}", "role" to "assistant", "parentID" to promptId,
                            "time" to Json.obj("completed" to 1), "finish" to "stop"), "parts" to listOf(Json.obj("type" to "text", "text" to text)))))
                    Json.toElement(true)
                }
                path.endsWith("/message") -> history[path.split('/')[2]]
                else -> error("Unexpected $method $path")
            }
        }, { _, _ -> "- [ ] Work" }, pollMs = 1)
        try {
            runner.handle("ralph/start", Json.obj("config" to config()))
            assertTrue(done.await(5, TimeUnit.SECONDS))
            val run = saved.get().obj("manager")!!
            assertEquals(Json.stringify(run), "incomplete", run.str("status")) // plan remains unchecked
            assertEquals(3, prompts.size)
            assertEquals(2, created.get())
            assertEquals("passed", run.arr("iterations")!![0].asJsonObject.str("status"))
        } finally { runner.close() }
    }

    @Test fun `Ralph creates children with the rules of their mode and records no prompt while their rules are unconfirmed`() {
        val run = AtomicReference<JsonObject>()
        val done = CountDownLatch(1)
        val requests = java.util.concurrent.CopyOnWriteArrayList<String>()
        val prepared = java.util.concurrent.CopyOnWriteArrayList<String>()
        val runner = RalphRunner(JsonObject(), "/workspace", {}, { state ->
            val value = state.obj("runs").obj("manager")
            if (value.str("status") in setOf("done", "failed", "incomplete")) { run.set(value!!.deepCopy()); done.countDown() }
        }, { method, path, body, _ ->
            requests += "$method $path"
            assertEquals("/session", path)
            assertEquals(SessionPermissionRules.forMode("full").toJson(), body.asObjectOrNull().arr("permission"))
            Json.obj("id" to "child")
        }, { _, _ -> "- [ ] Work" }, prepareTurn = { child, directory, _ -> prepared += "$child $directory"; error("rules unconfirmed") }, pollMs = 1)
        try {
            runner.handle("ralph/start", Json.obj("config" to config()))
            assertTrue(done.await(5, TimeUnit.SECONDS))
            assertEquals("child /workspace", prepared.first())
            assertTrue(requests.none { "prompt" in it })
            assertTrue(run.get().arr("iterations")!!.all { it.asObjectOrNull().str("promptId") == null })
        } finally { runner.close() }
    }

    @Test fun `Ralph reports a prompt that certainly started no turn`() {
        fun released(post: (() -> Unit) -> Unit): Boolean {
            val done = CountDownLatch(1)
            val prepared = AtomicReference<SessionSend>()
            val released = AtomicReference<SessionSend>()
            val runner = RalphRunner(JsonObject(), "/workspace", {}, { state ->
                if (state.obj("runs").obj("manager").str("status") in setOf("done", "failed", "incomplete")) done.countDown()
            }, { _, _, _, _ -> Json.obj("id" to "child") }, { _, _ -> "- [ ] Work" },
                prepareTurn = { _, _, send -> prepared.set(send) },
                turnNotSent = { child, send -> assertEquals("child", child); released.set(send) },
                pollMs = 1, postPrompt = { _, _, _, check -> post(check) })
            try {
                runner.handle("ralph/start", Json.obj("config" to config()))
                assertTrue(done.await(5, TimeUnit.SECONDS))
                assertNotNull(prepared.get())
                return released.get()?.also { assertSame(prepared.get(), it) } != null
            } finally { runner.close() }
        }
        assertTrue(released { error("connection refused") })
        assertTrue(released { check -> check(); error("400 Bad Request") })
        assertTrue(released { check -> check(); throw varro.server.OpenCodeRequestException("refused", java.net.ConnectException()) })
        // The answer was lost, so OpenCode may be running it.
        assertFalse(released { check -> check(); error("timed out") })
        assertFalse(released { check -> check(); throw varro.server.OpenCodeRequestException("reset", java.io.IOException("Connection reset")) })
    }

    @Test fun `Ralph fails a prompt that OpenCode reports as failed without a reply`() {
        fun finished(status: (Int) -> String, reply: (Int) -> Boolean): JsonObject {
            val done = CountDownLatch(1)
            val last = AtomicReference<JsonObject>()
            val polls = AtomicInteger()
            val promptId = AtomicReference<String>()
            lateinit var runner: RalphRunner
            runner = RalphRunner(JsonObject(), "/workspace", {}, { state ->
                val run = state.obj("runs").obj("manager")!!
                if (run.str("status") != "running") { last.set(run.deepCopy()); done.countDown() }
            }, { _, path, _, _ -> when (path) {
                "/session" -> Json.obj("id" to "child")
                "/session/status" -> Json.obj("child" to Json.obj("type" to status(polls.get())))
                else -> Json.array(listOf(Json.obj("info" to Json.obj("id" to promptId.get(), "role" to "user"))) +
                    if (!reply(polls.incrementAndGet())) emptyList() else listOf(Json.obj(
                        "info" to Json.obj("id" to "a", "parentID" to promptId.get(), "role" to "assistant", "time" to Json.obj("completed" to 1)),
                        "parts" to listOf(Json.obj("type" to "text", "text" to "test: PASS")))))
            } }, { _, _ -> "- [ ] Work" }, pollMs = 1, timeoutMs = 3_000, postPrompt = { _, body, _, check ->
                check()
                promptId.set(body.str("messageID"))
                runner.sessionFailed("other", Json.obj("name" to "OtherError"))
                runner.sessionFailed("child", Json.obj("name" to "UnknownError", "data" to Json.obj("message" to "Agent not found\n    at prompt (server.js:1)")))
                runner.sessionFailed("child", Json.obj("name" to "UnknownError"))
            })
            try {
                runner.handle("ralph/start", Json.obj("config" to config().apply { addProperty("iterations", 1) }))
                assertTrue(done.await(10, TimeUnit.SECONDS))
                return last.get()
            } finally { runner.close() }
        }
        val failed = finished({ "idle" }) { false }
        assertEquals("failed", failed.str("status"))
        assertEquals("Ralph prompt failed: Agent not found", failed.str("note"))
        // OpenCode can compact a full context and go on, or save the reply just after the history was read.
        assertNotEquals("failed", finished({ if (it < 5) "busy" else "idle" }) { it >= 5 }.str("status"))
        assertNotEquals("failed", finished({ "idle" }) { it >= 2 }.str("status"))
    }

    @Test fun `an unread chat leaves the count while it is archived on both OpenCode versions`() {
        val store = VarroStore().apply { setUnreadCompletion("a", true) }
        fun receive(event: varro.server.ParsedServerEvent): Int {
            event.archiveState?.let { (id, archived) -> store.setArchived(id, archived) }
            return store.unreadCompletionCount
        }
        fun v1(time: JsonObject) = varro.server.ParsedServerEvent("session.updated", properties = Json.obj("info" to Json.obj("id" to "a", "time" to time)))
        fun v2(type: String, data: JsonObject = Json.obj("sessionID" to "a")) = varro.server.ServerEvents.parse(varro.server.OpenCodeV2Events.project(
            Json.obj("type" to type, "id" to "evt_1", "created" to 5, "data" to data), JsonObject()).single())!!
        assertEquals(1, receive(v1(Json.obj("created" to 1))))
        assertEquals(0, receive(v1(Json.obj("created" to 1, "archived" to 2))))
        assertEquals(1, receive(v1(Json.obj("created" to 1))))
        assertEquals(0, receive(v2("session.archived")))
        // A rename of an archived V2 chat does not say that it is archived.
        assertEquals(0, receive(v2("session.renamed", Json.obj("sessionID" to "a", "title" to "New"))))
        assertEquals(1, receive(v2("session.unarchived")))
        // A session list also tells, unless an event came after its request.
        val before = varro.server.ReadOrder.next()
        store.observeArchived("a", true, varro.server.ReadOrder.next())
        assertEquals(0, store.unreadCompletionCount)
        store.observeArchived("a", false, before)
        assertEquals(0, store.unreadCompletionCount)
        store.observeArchived("a", false, varro.server.ReadOrder.next())
        assertEquals(1, store.unreadCompletionCount)
    }

    @Test fun `Ralph resume repairs in the session whose prompt was refused`() {
        val run = Json.obj("config" to config().apply { addProperty("iterations", 1) }, "status" to "failed", "iterations" to listOf(Json.obj(
            "index" to 1, "childSessionId" to "child", "status" to "running", "phase" to "repair", "repairSessionIds" to listOf("first", "second"),
            "verification" to Json.obj("test" to "fail"), "filesChanged" to JsonArray())))
        val prompted = java.util.concurrent.CopyOnWriteArrayList<String>()
        val prompt = AtomicReference<String>()
        val ended = CountDownLatch(1)
        val runner = RalphRunner(Json.obj("manager" to run), "/workspace", {}, { state ->
            if (state.obj("runs").obj("manager").str("status") in setOf("done", "incomplete", "failed")) ended.countDown()
        }, { _, path, _, _ -> when (path) {
            "/session/status" -> JsonObject()
            "/session/second/message" -> Json.array(listOf(Json.obj("info" to Json.obj("id" to prompt.get(), "role" to "user")),
                Json.obj("info" to Json.obj("id" to "a", "parentID" to prompt.get(), "role" to "assistant", "time" to Json.obj("completed" to 1)),
                    "parts" to listOf(Json.obj("type" to "text", "text" to "test: PASS")))))
            else -> error("Unexpected $path")
        } }, { _, _ -> "- [ ] Work" }, pollMs = 1, postPrompt = { path, body, _, check -> check(); prompted += path; prompt.set(body.str("messageID")) })
        try {
            runner.handle("ralph/resume", Json.obj("managerSessionId" to "manager"))
            assertTrue(ended.await(5, TimeUnit.SECONDS))
            assertEquals(listOf("/session/second/prompt_async"), prompted.toList())
        } finally { runner.close() }
    }

    @Test fun `Ralph resume starts over after a failed turn and resends a refused prompt`() {
        fun resumed(fail: (RalphRunner) -> Unit): Pair<JsonObject, List<String>> {
            val posts = java.util.concurrent.CopyOnWriteArrayList<String>()
            val children = AtomicInteger()
            val ended = java.util.concurrent.LinkedBlockingQueue<JsonObject>()
            val prompts = java.util.concurrent.ConcurrentHashMap<String, String>()
            lateinit var runner: RalphRunner
            runner = RalphRunner(JsonObject(), "/workspace", {}, { state ->
                // The last snapshot of a run comes after it is no longer active.
                if (state.arr("activeIds")!!.isEmpty) state.obj("runs").obj("manager")?.takeIf { it.str("status") != "running" }?.let { ended.add(it.deepCopy()) }
            }, { _, path, _, _ -> when {
                path == "/session" -> Json.obj("id" to "child${children.incrementAndGet()}")
                path == "/session/status" -> JsonObject()
                else -> {
                    val child = path.split('/')[2]
                    val prompt = prompts[child]
                    Json.array(listOfNotNull(prompt).flatMap { listOf(Json.obj("info" to Json.obj("id" to it, "role" to "user")),
                        Json.obj("info" to Json.obj("id" to "a", "parentID" to it, "role" to "assistant", "time" to Json.obj("completed" to 1)),
                            "parts" to listOf(Json.obj("type" to "text", "text" to "test: PASS")))) })
                }
            } }, { _, _ -> "- [ ] Work" }, pollMs = 1, timeoutMs = 3_000, postPrompt = { path, body, _, check ->
                check()
                posts += path.split('/')[2]
                if (posts.size == 1) fail(runner) else prompts[path.split('/')[2]] = body.str("messageID")!!
            })
            try {
                runner.handle("ralph/start", Json.obj("config" to config().apply { addProperty("iterations", 1) }))
                assertEquals("failed", ended.poll(5, TimeUnit.SECONDS).str("status"))
                ended.clear()
                runner.handle("ralph/resume", Json.obj("managerSessionId" to "manager"))
                return ended.poll(5, TimeUnit.SECONDS)!! to posts.toList()
            } finally { runner.close() }
        }
        val (failed, failedPosts) = resumed { it.sessionFailed("child1", Json.obj("name" to "UnknownError")) }
        assertEquals("child2", failedPosts[1])
        assertNotEquals("failed", failed.str("status"))
        assertEquals("failed", failed.arr("iterations")!![0].asJsonObject.str("status"))
        val (refused, refusedPosts) = resumed { error("400 Bad Request") }
        assertEquals("child1", refusedPosts[1])
        assertNotEquals("failed", refused.str("status"))
    }

    @Test fun `Ralph recovery waits for persisted prompt instead of sending twice`() {
        val config = config()
        val run = Json.obj("config" to config, "status" to "running", "iterations" to listOf(Json.obj(
            "index" to 1, "childSessionId" to "child", "status" to "running", "phase" to "verification",
            "promptId" to "persisted", "promptStartedAt" to System.currentTimeMillis(), "filesChanged" to JsonArray())))
        val done = CountDownLatch(1)
        val runner = RalphRunner(Json.obj("manager" to run), "/workspace", {}, { state ->
            if (state.obj("runs").obj("manager").str("status") == "done") done.countDown()
        }, { method, path, _, _ ->
            assertEquals("GET", method)
            if (path == "/session/status") JsonObject() else Json.array(listOf(
                Json.obj("info" to Json.obj("id" to "persisted", "role" to "user")),
                Json.obj("info" to Json.obj("id" to "a", "parentID" to "persisted", "role" to "assistant", "time" to Json.obj("completed" to 1)),
                    "parts" to listOf(Json.obj("type" to "text", "text" to "test: PASS")))))
        }, { _, _ -> "DONE" }, pollMs = 1)
        try { runner.reattach(); assertTrue(done.await(5, TimeUnit.SECONDS)) } finally { runner.close() }
    }

    @Test fun `Ralph pause aborts children and never sends verification after cancellation`() {
        val sent = CountDownLatch(1)
        val aborted = CountDownLatch(1)
        val snapshot = AtomicReference(JsonObject())
        val promptCount = AtomicInteger()
        val runner = RalphRunner(JsonObject(), "/workspace", snapshot::set, {}, { _, path, _, _ ->
            when {
                path == "/session" -> Json.obj("id" to "child")
                path.endsWith("/prompt_async") -> { promptCount.incrementAndGet(); sent.countDown(); Json.toElement(true) }
                path.endsWith("/abort") -> { aborted.countDown(); Json.toElement(true) }
                path == "/session/status" -> Json.obj("child" to Json.obj("type" to "busy"))
                else -> JsonArray()
            }
        }, { _, _ -> "Work remains" }, pollMs = 1)
        try {
            runner.handle("ralph/start", Json.obj("config" to config()))
            assertTrue(sent.await(5, TimeUnit.SECONDS))
            runner.handle("ralph/pause", Json.obj("managerSessionId" to "manager"))
            assertTrue(aborted.await(5, TimeUnit.SECONDS))
            assertEquals("paused", snapshot.get().obj("manager").str("status"))
            assertEquals("aborted", snapshot.get().obj("manager").arr("iterations")!![0].asJsonObject.str("status"))
            assertEquals(1, promptCount.get())
        } finally { runner.close() }
    }

    @Test fun `Ralph rejects runs bound to another workspace`() {
        val runner = RalphRunner(JsonObject(), "/workspace", {}, {}, { _, _, _, _ -> fail("Must not dispatch"); null }, { _, _ -> "DONE" })
        try {
            val config = config().apply { addProperty("workspaceDirectory", "/other") }
            assertThrows(IllegalArgumentException::class.java) { runner.handle("ralph/start", Json.obj("config" to config)) }
        } finally { runner.close() }
    }

    @Test fun `idle maintenance respects disabled busy quiet retry and update intervals`() {
        var time = System.currentTimeMillis() + 100_000_000L
        var enabled = false
        var idle = true
        var succeeded = false
        var attempts = 0
        val maintenance = varro.server.IdleMaintenance({ enabled }, { idle }, { attempts++; succeeded }, { time })
        maintenance.tick(); time += 120000; maintenance.tick()
        assertEquals(0, attempts)
        enabled = true
        maintenance.tick(); time += 30000; idle = false; maintenance.tick()
        idle = true; maintenance.tick(); time += 59999; maintenance.tick()
        assertEquals(0, attempts)
        time++; maintenance.tick()
        assertEquals(1, attempts)
        time += 14 * 60000; maintenance.tick()
        assertEquals(1, attempts)
        time += 60000; succeeded = true; maintenance.tick()
        assertEquals(2, attempts)
        time += 5 * 60 * 60000; maintenance.tick()
        assertEquals(2, attempts)
        time += 60 * 60000; maintenance.tick()
        assertEquals(3, attempts)
    }

    @Test fun `definitively rejected queued sends can be retried with a fresh lease`() {
        val queue = QueuedDispatches(temporary.root.toPath().resolve("queue.json"), Json.array(listOf(item())))
        val lease = queue.claim("sidebar", "s", "queued", false)!!
        val request = Json.obj("method" to "POST", "path" to "/session/s/prompt_async", "body" to JsonObject(),
            "queuedMessageDispatch" to Json.obj("itemId" to "queued", "lease" to lease))
        assertTrue(queue.admit("sidebar", request))
        queue.complete(request, false, rejected = true)
        queue.update("sidebar", Json.array(listOf(item())))
        val next = queue.claim("sidebar", "s", "queued", false)!!
        assertTrue(next > lease)
        assertFalse(queue.admit("sidebar", request))
    }

    @Test fun `queued retry history reads validate a lease without consuming admission`() {
        val item = item().apply { addProperty("messageId", "msg_attempt") }
        val queue = QueuedDispatches(temporary.root.toPath().resolve("queue.json"), Json.array(listOf(item)))
        val lease = queue.claim("sidebar", "s", "queued", false)!!
        val request = Json.obj("method" to "GET", "path" to "/session/s/message?limit=200", "body" to Json.obj("messageID" to "msg_attempt"),
            "queuedMessageDispatch" to Json.obj("itemId" to "queued", "lease" to lease))
        assertTrue(queue.admit("sidebar", request))
        assertTrue(queue.admit("sidebar", request))
        queue.release("sidebar", "s", "queued", lease)
        assertFalse(queue.admit("sidebar", request))
        assertNotNull(queue.claim("sidebar", "s", "queued", false))
    }

    @Test fun `project permissions replace removed rules and preserve other JSONC settings`() {
        val file = temporary.newFile("opencode.jsonc").toPath()
        java.nio.file.Files.writeString(file, """
            {
              // Keep the provider setting, including comment-like strings.
              "provider": { "endpoint": "https://example.com/*path*/", },
              "permission": { "bash": { "*": "allow", }, },
            }
        """.trimIndent())
        val config = ProjectPermissionConfig(file.parent)
        assertEquals("allow", config.read()[0].asJsonObject.str("action"))
        config.write(JsonArray())
        val raw = java.nio.file.Files.readString(file)
        assertTrue(raw.contains("// Keep the provider setting"))
        val written = Json.parse(ProjectPermissionConfig.stripJsonComments(raw)).asJsonObject
        assertEquals("https://example.com/*path*/", written.obj("provider").str("endpoint"))
        assertEquals(0, written.obj("permission")!!.size())
        assertEquals(0, config.read().size())
    }

    @Test fun `project permission conversion refuses rule reordering that broadens access`() {
        val rules = Json.array(listOf(
            Json.obj("permission" to "bash", "pattern" to "secret", "action" to "deny"),
            Json.obj("permission" to "*", "pattern" to "*", "action" to "allow"),
            Json.obj("permission" to "bash", "pattern" to "delete", "action" to "deny")))
        assertThrows(IllegalArgumentException::class.java) { PermissionService.toConfig(rules) }
    }
}
