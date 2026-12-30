package varro.server

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import varro.protocol.*

class OpenCodeV2Test {
    @Test fun `only matching canonical running envelopes retain a completed child as pending`() {
        for (child in listOf("ses_child", "ses_wrong")) for (state in listOf("completed", "error", "cancelled")) {
            val message = OpenCodeV2Projection.message(Json.obj("id" to "msg_notice", "type" to "synthetic",
                "text" to "<subagent sessionID=\"$child\" state=\"running\" description=\"Audit\">\nPartial\n</subagent>",
                "metadata" to Json.obj("source" to "subagent", "childID" to "ses_child", "state" to state)), "ses_parent")
            val result = message.arr("parts")!![0].asJsonObject.obj("subagentResult")
            assertEquals(child == "ses_child" && state == "completed", result.bool("backgroundPending") == true)
        }
    }

    @Test fun `v2_4 background-result envelopes retain only a matching running subagent as pending`() {
        for ((kind, child, pending) in listOf(Triple("subagent", "ses_child", true), Triple("subagent", "ses_wrong", false), Triple("shell", "ses_child", false))) {
            val message = OpenCodeV2Projection.message(Json.obj("id" to "msg_notice", "type" to "synthetic",
                "text" to "<background-result kind=\"$kind\" sessionID=\"$child\" state=\"running\" description=\"Audit\">\nPartial\n</background-result>",
                "metadata" to Json.obj("source" to "subagent", "childID" to "ses_child", "state" to "completed")), "ses_parent")
            val result = message.arr("parts")!![0].asJsonObject.obj("subagentResult")
            assertEquals("ses_child", result.str("sessionID"))
            assertEquals("completed", result.str("state"))
            assertEquals(pending, result.bool("backgroundPending") == true)
        }
    }
    @JvmField @Rule val temporary = TemporaryFolder()

    @Test fun `project and saved worktree inventories preserve native bare arrays without location loading`() {
        val calls = mutableListOf<String>()
        val native = adapter { method, path, _ ->
            assertEquals("GET", method)
            calls += path
            when (path) {
                "/api/project" -> Json.array(listOf(Json.obj("id" to "project", "vcs" to "git")))
                "/api/worktree?projectID=project%2Fone" -> Json.array(listOf(Json.obj("directory" to "/worktree", "strategy" to "git")))
                else -> error("Unexpected request $path")
            }
        }
        val options = RequestOptions(directory = "/approved")
        assertEquals("git", native.request("GET", "/project", null, options).data!!.asJsonArray.single().asJsonObject.str("vcs"))
        assertEquals("/worktree", native.request("GET", "/experimental/worktree?projectID=project%2Fone", null, options)
            .data!!.asJsonArray.single().asJsonObject.str("directory"))
        assertThrows(IllegalStateException::class.java) { native.request("GET", "/experimental/worktree", null, options) }
        assertEquals(listOf("/api/project", "/api/worktree?projectID=project%2Fone"), calls)
    }

    @Test fun `worktree removal never forces and refresh reconciles through the native worktree API`() {
        val calls = mutableListOf<Triple<String, String, JsonElement?>>()
        val native = adapter { method, path, body -> calls += Triple(method, path, body); null }
        val options = RequestOptions(directory = "/repo")
        assertEquals(true, native.request("DELETE", "/experimental/worktree?projectID=project%2F1",
            Json.obj("directory" to "/worktrees/feature"), options).data!!.asBoolean)
        assertEquals(true, native.request("POST", "/experimental/worktree/refresh?projectID=project%2F1",
            Json.obj("projectID" to "project/1"), options).data!!.asBoolean)
        assertEquals(listOf(
            Triple("DELETE", "/api/worktree", Json.obj("projectID" to "project/1", "directory" to "/worktrees/feature", "force" to false)),
            Triple("POST", "/api/worktree/refresh", Json.obj("projectID" to "project/1")),
        ), calls)
        assertThrows(IllegalStateException::class.java) { native.request("DELETE", "/experimental/worktree", Json.obj("directory" to "/w"), options) }
        assertThrows(IllegalStateException::class.java) { native.request("DELETE", "/experimental/worktree?projectID=p", Json.obj(), options) }
        assertThrows(IllegalStateException::class.java) { native.request("POST", "/experimental/worktree/refresh", null, options) }
        assertEquals(2, calls.size)
    }

    @Test fun `worktree inventory updates reach the host as known events`() {
        val projected = OpenCodeV2Events.project(Json.obj("id" to "evt_tree", "type" to "worktree.updated", "created" to 10,
            "location" to Json.obj("directory" to "/repo"), "data" to Json.obj("projectID" to "git")), Json.obj()).single()
        assertEquals("worktree.updated", projected.str("type"))
        assertEquals("git", projected.obj("properties").str("projectID"))
        assertEquals("worktree.updated", ServerEvents.parse(projected)?.type)
    }

    @Test fun `new durable step events preserve sequence without unknown UI activity`() {
        for (type in listOf("session.step.first-token", "session.step.future")) {
            val projected = OpenCodeV2Events.project(Json.obj("id" to "evt_first", "type" to type,
                "created" to 10, "durable" to Json.obj("seq" to 7), "location" to Json.obj("directory" to "/repo"),
                "data" to Json.obj("sessionID" to "ses_test", "private" to "not forwarded")), Json.obj()).single()
            assertEquals("session.next.context.updated", projected.str("type"))
            assertEquals(true, projected.bool("sequenceOnly"))
            assertEquals(7, projected.int("seq"))
            assertEquals("evt_first", projected.str("id"))
            assertEquals("/repo", projected.str("workspaceDirectory"))
            assertEquals(Json.obj("sessionID" to "ses_test"), projected.obj("properties"))
            val parsed = ServerEvents.parse(projected)!!
            assertTrue(parsed.sequenceOnly)
            assertEquals(7, parsed.seq)
            assertEquals("session.next.context.updated", parsed.type)
        }
    }

    @Test fun `provider methods expose stable OAuth and external IDs but not key IDs`() {
        val native = adapter { _, path, _ ->
            if (path == "/api/provider") Json.obj("data" to emptyList<Any>())
            else {
                assertEquals("/api/integration", path)
                Json.obj("data" to listOf(Json.obj("id" to "openai", "methods" to listOf(
                Json.obj("id" to "key", "type" to "key"),
                Json.obj("id" to "chatgpt-token-sharing", "type" to "oauth"),
                Json.obj("id" to "chatgpt-browser", "type" to "oauth"),
                Json.obj("id" to "external", "type" to "external")))))
            }
        }
        val methods = native.request("GET", "/provider/auth", null, RequestOptions()).data.asObjectOrNull().arr("openai")!!
        assertEquals(listOf(null, "chatgpt-token-sharing", "chatgpt-browser", "external"), methods.map { it.asJsonObject.text("id") })
        assertEquals(listOf("api", "oauth", "oauth", "external"), methods.map { it.asJsonObject.str("type") })
        assertFalse(methods.first().asJsonObject.has("id"))
    }

    @Test fun `MCP account switching disconnects and deletes only its integration credentials before a fresh OAuth attempt`() {
        val calls = mutableListOf<Pair<String, String>>()
        var connected = true
        val native = adapter { method, path, _ ->
            assertTrue(path.endsWith("?location%5Bdirectory%5D=%2Frepo"))
            val route = path.substringBefore('?')
            calls += method to route
            when (route) {
                "/api/mcp" -> Json.obj("data" to listOf(Json.obj("name" to "docs tenant", "integrationID" to "mcp_fixture",
                    "status" to Json.obj("status" to if (connected) "connected" else "disabled"))))
                "/api/experimental/mcp/docs%20tenant/disconnect" -> { connected = false; Json.obj() }
                "/api/integration/mcp_fixture" -> Json.obj("data" to Json.obj("connections" to listOf(
                    Json.obj("type" to "credential", "id" to "cred_one"), Json.obj("type" to "credential", "id" to "cred_two")),
                    "methods" to listOf(Json.obj("id" to "login", "type" to "oauth"))))
                "/api/credential/cred_one", "/api/credential/cred_two" -> { assertEquals("DELETE", method); Json.obj() }
                "/api/integration/mcp_fixture/connect/oauth" -> Json.obj("data" to Json.obj("attemptID" to "attempt_switch", "url" to "https://login.example/authorize", "mode" to "code"))
                "/api/integration/mcp_fixture/connect/oauth/attempt_switch/complete" -> { assertEquals("POST", method); connected = true; Json.obj() }
                "/api/integration/mcp_fixture/connect/oauth/attempt_switch" -> Json.obj("data" to Json.obj("status" to "complete"))
                else -> error("Unexpected MCP operation $method $route")
            }
        }
        val options = RequestOptions(directory = "/repo")
        native.request("POST", "/mcp/docs%20tenant/disconnect", null, options)
        assertEquals(true, native.request("DELETE", "/mcp/docs%20tenant/auth", null, options).data.asObjectOrNull().bool("success"))
        val auth = native.request("POST", "/mcp/docs%20tenant/auth", null, options).data.asObjectOrNull()!!
        assertEquals("https://login.example/authorize", auth.str("authorizationUrl"))
        assertEquals("attempt_switch", auth.str("oauthState"))
        assertEquals("connected", native.request("POST", "/mcp/docs%20tenant/auth/callback", Json.obj("code" to "fixture-code"), options).data.asObjectOrNull().str("status"))
        assertEquals(listOf("cred_one", "cred_two"), calls.filter { it.first == "DELETE" }.map { it.second.substringAfterLast('/') })
        assertTrue(calls.indexOf("DELETE" to "/api/credential/cred_two") < calls.indexOf("POST" to "/api/integration/mcp_fixture/connect/oauth"))
    }

    @Test fun `MCP sign out does not acknowledge rejected credential deletion or start a replacement login`() {
        val calls = mutableListOf<String>()
        val native = adapter { _, path, _ -> calls += path; when (path) {
            "/api/mcp" -> Json.obj("data" to listOf(Json.obj("name" to "docs", "integrationID" to "mcp_fixture")))
            "/api/integration/mcp_fixture" -> Json.obj("data" to Json.obj("connections" to listOf(Json.obj("type" to "credential", "id" to "cred_failed"))))
            "/api/credential/cred_failed" -> error("Credential removal rejected")
            else -> error("Unexpected route $path")
        } }
        assertThrows(IllegalStateException::class.java) { native.request("DELETE", "/mcp/docs/auth", null, RequestOptions()) }
        assertEquals(3, calls.size)
        assertTrue(calls.none { "/provider" in it || "/connect/oauth" in it || "/session" in it })
    }

    @Test fun `synthetic transcript text remains automatic rather than an editable user prompt`() {
        val record = Json.obj("id" to "automatic", "type" to "synthetic", "text" to "Continue with the next task.",
            "time" to Json.obj("created" to 1000))
        assertTrue(OpenCodeV2Projection.transcript(record))
        val projected = OpenCodeV2Projection.message(record, "session")
        assertEquals("user", projected.obj("info").str("role"))
        val part = projected.arr("parts")!!.single().asJsonObject
        assertEquals(true, part.bool("synthetic"))
        assertEquals("automatic:content:0", part.str("id"))
        assertEquals(record.str("text"), part.str("text"))
    }

    private fun adapter(wire: (String, String, JsonElement?) -> JsonElement?) = OpenCodeV2Adapter(
        { method, path, body, options -> assertTrue(options.unscoped); OpenCodeResponse(wire(method, path, body)) },
        OpenCodeV2SessionState(temporary.newFolder().toPath()),
    )

    @Test fun `global config reload is unscoped and project disposal targets only its location`() {
        val calls = mutableListOf<Pair<String, String>>()
        val native = adapter { method, path, _ -> calls.add(method to path); Json.obj() }
        native.request("POST", "/global/dispose", null, RequestOptions(directory = "/repo"))
        native.request("POST", "/instance/dispose", null, RequestOptions(directory = "/repo"))
        assertEquals(listOf("POST" to "/api/location/reload", "DELETE" to "/api/debug/location?location%5Bdirectory%5D=%2Frepo"), calls)
    }

    @Test fun `command discovery uses native precedence and retains noncolliding skills without config templates`() {
        val native = adapter { _, path, _ -> when (path) {
            "/api/command?location%5Bdirectory%5D=%2Frepo" -> Json.obj("data" to listOf(Json.obj("name" to "audit", "description" to "Native audit", "subagent" to true, "private" to "omitted")))
            "/api/skill?location%5Bdirectory%5D=%2Frepo" -> Json.obj("data" to listOf(
                Json.obj("id" to "audit", "content" to "Must not override"), Json.obj("id" to "docs", "content" to "Skill instructions")))
            else -> error("Discovery must not read configuration: $path")
        } }
        assertEquals(Json.array(listOf(
            Json.obj("name" to "audit", "description" to "Native audit", "source" to "command", "template" to "", "hints" to emptyList<Any>()),
            Json.obj("name" to "docs", "description" to "", "source" to "skill", "template" to "Skill instructions", "hints" to emptyList<Any>()))),
            native.request("GET", "/command", null, RequestOptions(directory = "/repo")).data)
    }

    @Test fun `command and skill updates refresh the workspace catalog`() {
        for (type in listOf("command.updated", "skill.updated")) {
            val event = OpenCodeV2Events.project(Json.obj("id" to "evt_catalog", "created" to 10, "type" to type,
                "location" to Json.obj("directory" to "/repo"), "data" to Json.obj()), Json.obj()).single()
            assertEquals("catalog.updated", event.str("type"))
            assertEquals("/repo", event.str("workspaceDirectory"))
        }
    }

    @Test fun `native synthetic child results use canonical metadata on history and direct reads`() {
        for (state in listOf("completed", "error", "cancelled")) {
            val record = Json.obj("id" to "msg_result", "type" to "synthetic", "text" to "<subagent sessionID=\"wrong\">Result</subagent>",
                "description" to "Audit auth", "metadata" to Json.obj("source" to "subagent", "childID" to "ses_child", "state" to state,
                    "agent" to "general", "private" to "omitted"))
            val native = adapter { _, path, _ -> when {
                path.endsWith("/inbox") -> Json.obj("data" to emptyList<Any>())
                path.contains("/message/") -> Json.obj("data" to record)
                else -> Json.obj("data" to listOf(record), "cursor" to Json.obj())
            } }
            val direct = native.request("GET", "/session/ses_parent/message/msg_result", null, RequestOptions()).data
            assertEquals(Json.array(listOf(direct)), native.request("GET", "/session/ses_parent/message", null, RequestOptions()).data)
            val part = direct.asObjectOrNull().arr("parts")!!.single().asJsonObject
            assertEquals(true, part.bool("synthetic"))
            assertEquals(Json.obj("sessionID" to "ses_child", "state" to state, "description" to "Audit auth", "agent" to "general"), part.obj("subagentResult"))
            assertFalse(direct.toString().contains("omitted"))
        }
        for (metadata in listOf(null, Json.obj("source" to "other", "childID" to "ses_child", "state" to "completed"),
            Json.obj("source" to "subagent", "childID" to "", "state" to "completed"),
            Json.obj("source" to "subagent", "childID" to "ses_child", "state" to "running"))) {
            val part = OpenCodeV2Projection.message(Json.obj("id" to "msg_result", "type" to "synthetic",
                "text" to "<subagent sessionID=\"ses_child\" state=\"completed\">Result</subagent>", "metadata" to metadata), "ses_parent")
                .arr("parts")!!.single().asJsonObject
            assertFalse(part.has("subagentResult"))
        }
    }

    @Test fun `provider catalog uses integration connections and respects workspace deny policies`() {
        for (effect in listOf("deny", "allow")) {
            val native = adapter { _, path, _ -> when (path) {
                "/api/model" -> Json.obj("data" to emptyList<Any>())
                "/api/provider" -> Json.obj("data" to listOf(
                    Json.obj("id" to "lmstudio"), Json.obj("id" to "cloud", "integrationID" to "login")))
                "/api/integration" -> Json.obj("data" to listOf(
                    Json.obj("id" to "login", "connections" to listOf(Json.obj("type" to "credential"))),
                    Json.obj("id" to "environment", "connections" to listOf(Json.obj("type" to "env", "name" to "API_KEY")))))
                "/api/config" -> Json.obj("data" to listOf(Json.obj("info" to Json.obj(
                    "providers" to Json.obj("ollama" to Json.obj("models" to Json.obj("local" to Json.obj()))),
                    "experimental" to Json.obj("policies" to listOf(
                        Json.obj("action" to "provider.use", "resource" to "ollama", "effect" to "deny"),
                        Json.obj("action" to "provider.use", "resource" to "ollama", "effect" to effect)))))))
                else -> error("Unexpected request $path")
            } }
            val catalog = native.request("GET", "/provider", null, RequestOptions()).data!!.asJsonObject
            val providers = catalog.arr("all")!!.map { it.asJsonObject }.associateBy { it.str("id") }
            assertEquals("disable", providers["lmstudio"].str("disconnectMode"))
            assertEquals("api", providers["cloud"].str("source"))
            assertNull(providers["cloud"].str("disconnectMode"))
            assertEquals("env", providers["environment"].str("source"))
            assertEquals("API_KEY", providers["environment"].arr("env")!![0].asString)
            assertEquals(effect == "allow", providers.containsKey("ollama"))
            if (effect == "allow") {
                assertEquals("disable", providers["ollama"].str("disconnectMode"))
                assertTrue(providers["ollama"].obj("models")!!.has("local"))
            } else assertFalse(catalog.arr("connected")!!.any { it.asString == "ollama" })
        }
    }

    @Test fun `native OpenCode model exclusions respect the server version without losing custom fallback or overrides`() {
        val ids = listOf("opencode", "opencode-go", "custom")
        for (version in listOf(null, "unknown", "2.0.5", "2.1.1", "opencode v2.1.1", "2.1.2-beta.1", "2.1.2", "opencode v2.1.2", "2.1.2+build-test", "2.2.0-beta.1")) {
            val excludes = version in listOf("2.1.2", "opencode v2.1.2", "2.1.2+build-test", "2.2.0-beta.1")
            val native = adapter { _, path, _ -> when (path) {
                "/api/model" -> Json.obj("data" to ids.map { id -> Json.obj("id" to "available", "providerID" to id,
                    "capabilities" to Json.obj("tools" to true, "input" to listOf("text"), "output" to listOf("text")),
                    "limit" to Json.obj("context" to 32000, "output" to 1000)) })
                "/api/provider" -> Json.obj("data" to ids.map { Json.obj("id" to it, "name" to it) })
                "/api/integration" -> Json.obj("data" to emptyList<Any>())
                "/api/config" -> Json.obj("data" to listOf(Json.obj("info" to Json.obj("providers" to Json.obj(*ids.map { id ->
                    id to Json.obj("models" to Json.obj("hidden" to Json.obj("cost" to Json.obj("input" to 0, "output" to 0)),
                        "available" to Json.obj("limit" to Json.obj("context" to 64000))))
                }.toTypedArray())))))
                else -> error(path)
            } }
            native.setServerVersion(version)
            for (route in listOf("/provider", "/config/providers")) {
                val catalog = native.request("GET", route, null, RequestOptions()).data.asObjectOrNull()
                val providers = catalog.arr(if (route == "/provider") "all" else "providers")!!.map { it.asJsonObject }
                for (id in ids) {
                    val models = providers.single { it.str("id") == id }.obj("models")!!
                    assertEquals("$version $route $id", id == "custom" || !excludes, models.has("hidden"))
                    assertEquals(Json.obj("context" to 64000, "output" to 1000), models.obj("available").obj("limit"))
                }
            }
            native.reset()
            val providers = native.request("GET", "/config/providers", null, RequestOptions()).data.asObjectOrNull().arr("providers")!!
            assertTrue(providers.all { it.asObjectOrNull().obj("models")!!.has("hidden") })
        }
    }

    @Test fun `modern chat catalog is authoritative but keeps config labels and deny filtering`() {
        for (version in listOf("2.1.4", "2.2.0", "2.2.1")) {
            val native = adapter { _, path, _ -> when (path) {
                "/api/model" -> Json.obj("data" to listOf(Json.obj("id" to "chat", "providerID" to "custom",
                    "limit" to Json.obj("context" to 32000, "output" to 1000))))
                "/api/provider" -> Json.obj("data" to listOf(Json.obj("id" to "custom"), Json.obj("id" to "denied")))
                "/api/integration" -> Json.obj("data" to emptyList<Any>())
                "/api/config" -> Json.obj("data" to listOf(Json.obj("info" to Json.obj(
                    "policies" to listOf(Json.obj("action" to "provider.use", "resource" to "denied", "effect" to "deny")),
                    "providers" to Json.obj("custom" to Json.obj("models" to Json.obj(
                        "chat" to Json.obj("limit" to Json.obj("context" to 64000)),
                        "missing" to Json.obj(), "image" to Json.obj("type" to "image"), "judge" to Json.obj("type" to "decision"))),
                        "unavailable" to Json.obj("models" to Json.obj("missing" to Json.obj())), "denied" to Json.obj())))))
                else -> error(path)
            } }
            native.setServerVersion(version)
            for (route in listOf("/provider", "/config/providers")) {
                val catalog = native.request("GET", route, null, RequestOptions()).data.asObjectOrNull()
                val providers = catalog.arr(if (route == "/provider") "all" else "providers")!!.map { it.asJsonObject }
                assertFalse(providers.any { it.str("id") == "denied" })
                assertEquals(version == "2.1.4", providers.any { it.str("id") == "unavailable" })
                val custom = providers.single { it.str("id") == "custom" }
                assertEquals("config", custom.str("source"))
                val models = custom.obj("models")!!
                assertFalse(models.has("image")); assertFalse(models.has("judge"))
                assertEquals(version == "2.1.4", models.has("missing"))
                assertEquals(if (version == "2.1.4") 64000 else 32000, models.obj("chat").obj("limit").int("context"))
            }
        }
    }

    @Test fun `session results omit transcript generation timing without changing stored annotations`() {
        val state = OpenCodeV2SessionState(temporary.newFolder().toPath())
        state.update("ses_test", Json.obj("generationTiming" to Json.obj("msg_test" to Json.obj("elapsed" to 10)), "metadata" to Json.obj("kept" to true)))
        val native = OpenCodeV2Adapter({ _, path, _, _ -> OpenCodeResponse(when (path) {
            "/api/session/ses_test" -> Json.obj("data" to Json.obj("id" to "ses_test", "title" to "Fixture", "time" to Json.obj("created" to 1, "updated" to 2)))
            else -> error(path)
        }) }, state)
        val result = native.request("GET", "/session/ses_test", null, RequestOptions()).data.asObjectOrNull()!!
        assertFalse(result.has("generationTiming")); assertTrue(result.obj("metadata").bool("kept")!!)
        assertTrue(state.read("ses_test").has("generationTiming"))
    }

    @Test fun `startup credentials are redacted across every chunk boundary`() {
        val text = "server listening on http://127.0.0.1:1234\nserver password secret-value\nready\n"
        for (split in 0..text.length) {
            val passwords = mutableListOf<String>()
            val output = OpenCodeStartupOutput(passwords::add)
            val visible = output.write(text.take(split)) + output.write(text.drop(split))
            assertEquals(listOf("secret-value"), passwords)
            assertFalse(visible.contains("secret-value"))
            assertTrue(visible.contains("ready"))
        }
    }

    @Test fun `assistant history preserves automatic retry metadata for recovery notices`() {
        val response = Json.obj("id" to "msg_retry", "type" to "assistant", "finish" to "error",
            "time" to Json.obj("created" to 1000, "completed" to 2000),
            "error" to Json.obj("type" to "provider.transport", "message" to "Connection closed"),
            "retry" to Json.obj("attempt" to 2, "at" to 3000))
        val info = OpenCodeV2Projection.message(response, "ses_test", parentID = "msg_user").obj("info")
        assertEquals(response.obj("retry"), info.obj("retry"))
        assertEquals("msg_user", info.str("parentID"))
        assertEquals("error", info.str("finish"))
        assertEquals("Connection closed", info.obj("error").obj("data").str("message"))

        response.remove("retry")
        assertFalse(OpenCodeV2Projection.message(response, "ses_test").obj("info")!!.has("retry"))
    }

    @Test fun `Windows location queries normalize absolute drive letters only`() {
        for ((directory, expected) in listOf("c:\\Users\\Andrew\\Repo" to "C:\\Users\\Andrew\\Repo", "d:/Projects/Repo" to "D:/Projects/Repo",
            "C:\\Repo" to "C:\\Repo", "/workspace/repo" to "/workspace/repo", "\\\\server\\share\\Repo" to "\\\\server\\share\\Repo", "c:relative" to "c:relative")) {
            val native = adapter { _, path, _ ->
                assertEquals("/api/location?location[directory]=$expected", java.net.URLDecoder.decode(path, Charsets.UTF_8))
                Json.obj()
            }
            native.request("GET", "/path", null, RequestOptions(directory = directory))
            native.request("GET", "/path?directory=${java.net.URLEncoder.encode(directory, Charsets.UTF_8)}", null, RequestOptions(directory = "/other"))
        }
    }

    @Test fun `interleaved history identities match type-local stream ordinals including empty blocks`() {
        val history = OpenCodeV2Projection.message(Json.obj("id" to "msg_test", "type" to "assistant", "content" to listOf(
            Json.obj("type" to "reasoning", "text" to "Inspecting"),
            Json.obj("type" to "tool", "id" to "call_test", "name" to "read", "state" to Json.obj("status" to "running", "input" to Json.obj())),
            Json.obj("type" to "text", "text" to ""), Json.obj("type" to "reasoning", "text" to "Checked"), Json.obj("type" to "text", "text" to "Answer"))), "ses_test")
        val expected = listOf("msg_test:reasoning:0", "call_test", "msg_test:text:0", "msg_test:reasoning:1", "msg_test:text:1")
        assertEquals(expected, history.arr("parts")!!.map { it.asJsonObject.str("id") })
        for (phase in listOf("started", "delta", "ended")) for (kind in listOf("text", "reasoning")) for (ordinal in 0..1) {
            val event = OpenCodeV2Events.project(Json.obj("type" to "session.$kind.$phase", "data" to Json.obj("sessionID" to "ses_test", "assistantMessageID" to "msg_test", "ordinal" to ordinal)), Json.obj()).single()
            assertEquals("msg_test:$kind:$ordinal", event.obj("properties").str("${kind}ID"))
        }
        for (started in listOf(null, 0L, 1000L)) {
            val event = OpenCodeV2Events.project(Json.obj("type" to "session.step.started", "created" to 2000, "data" to Json.obj("started" to started)), Json.obj()).single()
            assertEquals(started ?: 2000L, event.obj("properties").long("timestamp"))
        }
    }

    @Test fun `hidden OAuth fields use conditional defaults and respect supplied answers`() {
        val integration = Json.obj("id" to "opencode", "methods" to listOf(Json.obj("id" to "login", "type" to "oauth", "form" to listOf(
            Json.obj("key" to "server", "type" to "string", "hidden" to true, "default" to "https://console.example"),
            Json.obj("key" to "account", "type" to "string", "title" to "Account"),
            Json.obj("key" to "inactive", "type" to "boolean", "hidden" to true, "default" to true,
                "when" to listOf(Json.obj("key" to "account", "op" to "eq", "value" to "other")))))))
        for (inputs in listOf(null, Json.obj("server" to "https://custom.example"), Json.obj("account" to "other"))) {
            var sent: JsonObject? = null
            val native = adapter { _, path, body -> when (path) {
                "/api/provider" -> Json.obj("data" to emptyList<Any>())
                "/api/integration" -> Json.obj("data" to listOf(integration))
                "/api/provider/opencode" -> Json.obj("data" to Json.obj("integrationID" to "opencode"))
                "/api/integration/opencode" -> Json.obj("data" to integration)
                "/api/integration/opencode/connect/oauth" -> { sent = body.asObjectOrNull().obj("answer"); Json.obj("data" to Json.obj("attemptID" to "attempt_test")) }
                else -> error("Unexpected route $path")
            } }
            val methods = native.request("GET", "/provider/auth", null, RequestOptions()).data.asObjectOrNull().arr("opencode")!!
            val prompts = methods[0].asJsonObject.arr("prompts")!!.map { it.asJsonObject }
            assertEquals(listOf("server", "account", "inactive"), prompts.map { it.str("key") })
            assertEquals(true, prompts[0].bool("hidden"))
            assertEquals("https://console.example", prompts[0].str("default"))
            assertEquals("true", prompts[2].str("default"))
            assertEquals("select", prompts[2].str("type"))
            native.request("POST", "/provider/opencode/oauth/authorize", Json.obj("method" to 0, "inputs" to inputs), RequestOptions())
            assertEquals(inputs.str("server") ?: "https://console.example", sent.str("server"))
            assertEquals(inputs.str("account") == "other", sent!!.has("inactive"))
        }
    }

    @Test fun `Claude Agent registers through Claude Code external login without OAuth`() {
        val integration = Json.obj("id" to "claude-agent", "methods" to listOf(
            Json.obj("id" to "claude-login", "type" to "external", "label" to "Claude Code login (claude auth login)")))
        var sent: JsonObject? = null
        val native = adapter { method, path, body -> when (path) {
            "/api/provider" -> Json.obj("data" to emptyList<Any>())
            "/api/integration" -> Json.obj("data" to listOf(integration))
            "/api/provider/claude-agent" -> Json.obj("data" to Json.obj("integrationID" to "claude-agent"))
            "/api/integration/claude-agent" -> Json.obj("data" to integration)
            "/api/integration/claude-agent/connect/external" -> { assertEquals("POST", method); sent = body.asObjectOrNull(); null }
            else -> error("Unexpected request $path")
        } }
        val methods = native.request("GET", "/provider/auth", null, RequestOptions()).data.asObjectOrNull().arr("claude-agent")!!
        assertEquals("external", methods.single().asJsonObject.str("type"))
        assertEquals("Claude Code login (claude auth login)", methods.single().asJsonObject.str("label"))
        assertEquals(Json.obj("url" to "", "method" to "complete", "instructions" to ""), native.request(
            "POST", "/provider/claude-agent/oauth/authorize", Json.obj("method" to 0), RequestOptions()).data)
        assertEquals("claude-login", sent.str("methodID"))
    }

    @Test fun `external credentials accept custom profiles without starting OAuth`() {
        val integration = Json.obj("id" to "amazon-bedrock", "methods" to listOf(
            Json.obj("id" to "env", "type" to "env"),
            Json.obj("id" to "api-key", "type" to "key"),
            Json.obj("id" to "aws-profile", "type" to "external", "label" to "AWS profile", "form" to listOf(
                Json.obj("key" to "profile", "type" to "string", "custom" to true, "placeholder" to "Profile name",
                    "options" to listOf(Json.obj("label" to "Default", "value" to "default")))))))
        var sent: JsonObject? = null
        val native = adapter { method, path, body -> when (path) {
            "/api/provider" -> Json.obj("data" to emptyList<Any>())
            "/api/integration" -> Json.obj("data" to listOf(integration))
            "/api/provider/amazon-bedrock" -> Json.obj("data" to Json.obj())
            "/api/integration/amazon-bedrock" -> Json.obj("data" to integration)
            "/api/integration/amazon-bedrock/connect/external" -> { assertEquals("POST", method); sent = body.asObjectOrNull(); null }
            else -> error("Unexpected request $path")
        } }
        val methods = native.request("GET", "/provider/auth", null, RequestOptions()).data.asObjectOrNull().arr("amazon-bedrock")!!
        assertEquals(listOf("api", "external"), methods.map { it.asJsonObject.str("type") })
        val prompt = methods[1].asJsonObject.arr("prompts")!![0].asJsonObject
        assertEquals("text", prompt.str("type"))
        assertEquals("Profile name", prompt.str("placeholder"))
        assertNull(prompt.arr("options"))
        assertEquals(Json.obj("url" to "", "method" to "complete", "instructions" to ""), native.request(
            "POST", "/provider/amazon-bedrock/oauth/authorize",
            Json.obj("method" to 1, "inputs" to Json.obj("profile" to "new-profile")), RequestOptions()).data)
        assertEquals(Json.obj("methodID" to "aws-profile", "answer" to Json.obj("profile" to "new-profile")), sent)
        assertThrows(IllegalStateException::class.java) {
            native.request("POST", "/provider/amazon-bedrock/oauth/callback", null, RequestOptions())
        }
    }

    @Test fun `external credentials preserve typed answers hidden defaults and workspace scope`() {
        val integration = Json.obj("methods" to listOf(Json.obj("id" to "external", "type" to "external", "form" to listOf(
            Json.obj("key" to "enabled", "type" to "boolean", "default" to false),
            Json.obj("key" to "count", "type" to "integer", "default" to 0),
            Json.obj("key" to "ratio", "type" to "number"),
            Json.obj("key" to "internal", "type" to "string", "hidden" to true, "default" to "default",
                "when" to listOf(Json.obj("key" to "enabled", "op" to "eq", "value" to false))),
            Json.obj("key" to "inactive", "type" to "string", "hidden" to true, "default" to "omit",
                "when" to listOf(Json.obj("key" to "enabled", "op" to "eq", "value" to true)))))))
        var sent: JsonObject? = null
        val native = adapter { _, path, body ->
            assertTrue(path.endsWith("?location%5Bdirectory%5D=%2Frepo"))
            when (path.substringBefore('?')) {
                "/api/provider/fixture" -> Json.obj("data" to Json.obj())
                "/api/integration/fixture" -> Json.obj("data" to integration)
                "/api/integration/fixture/connect/external" -> { sent = body.asObjectOrNull().obj("answer"); null }
                else -> error("Unexpected request $path")
            }
        }
        native.request("POST", "/provider/fixture/oauth/authorize", Json.obj("inputs" to Json.obj(
            "enabled" to "false", "count" to "0", "ratio" to "1.25")), RequestOptions(directory = "/repo"))
        assertEquals(Json.obj("enabled" to false, "count" to 0, "ratio" to 1.25, "internal" to "default"), sent)
    }

    @Test fun `rejected external credentials are not reported as complete`() {
        val native = adapter { _, path, _ -> when (path) {
            "/api/provider/azure" -> Json.obj("data" to Json.obj())
            "/api/integration/azure" -> Json.obj("data" to Json.obj("methods" to listOf(Json.obj("id" to "azure-cli", "type" to "external"))))
            "/api/integration/azure/connect/external" -> error("400 Azure resource name is required")
            else -> error("Unexpected request $path")
        } }
        assertEquals("400 Azure resource name is required", assertThrows(IllegalStateException::class.java) {
            native.request("POST", "/provider/azure/oauth/authorize", Json.obj("method" to 0), RequestOptions())
        }.message)
    }

    @Test fun `native history skips control records and keeps inbox and parent identities`() {
        val native = adapter { _, path, _ -> when {
            path.endsWith("/inbox") -> Json.obj("data" to listOf(Json.obj("id" to "msg_pending", "type" to "user", "delivery" to "steer", "time" to Json.obj("created" to 4), "payload" to Json.obj("text" to "queued"))))
            path.contains("cursor=older") -> Json.obj("data" to listOf(Json.obj("id" to "msg_user", "type" to "user", "time" to Json.obj("created" to 1), "text" to "hello")), "cursor" to Json.obj())
            else -> Json.obj("data" to listOf(
                Json.obj("id" to "msg_assistant", "type" to "assistant", "agent" to "build", "model" to Json.obj("providerID" to "test", "id" to "model"), "time" to Json.obj("created" to 3),
                    "content" to listOf(Json.obj("type" to "reasoning", "text" to "thinking"), Json.obj("type" to "text", "text" to "answer"))),
                Json.obj("id" to "msg_control", "type" to "model-switched", "model" to Json.obj("providerID" to "test", "id" to "model"), "time" to Json.obj("created" to 2))),
                "cursor" to Json.obj("next" to "older"))
        } }
        val response = native.request("GET", "/session/ses_test/message?limit=1", null, RequestOptions(captureNextCursor = true))
        val messages = response.data!!.asJsonArray
        assertEquals("older", response.nextCursor)
        assertEquals(2, messages.size())
        val assistant = messages[0].asJsonObject
        assertEquals("msg_user", assistant.obj("info").str("parentID"))
        assertEquals("msg_assistant:reasoning:0", assistant.arr("parts")!![0].asJsonObject.str("id"))
        assertEquals("msg_pending", messages[1].asJsonObject.obj("info").str("id"))
        assertEquals("steer", messages[1].asJsonObject.obj("info").str("pendingDelivery"))
        val event = native.events(Json.obj("id" to "evt_delta", "type" to "session.reasoning.delta", "data" to Json.obj("sessionID" to "ses_test", "assistantMessageID" to "msg_assistant", "ordinal" to 0, "delta" to "thinking"))).single()
        assertEquals("msg_assistant:reasoning:0", event.obj("properties").str("reasoningID"))
    }

    @Test fun `permission failures retain owning child until acknowledgement`() {
        var fail = true
        val paths = mutableListOf<String>()
        val native = adapter { _, path, body ->
            paths.add(path)
            assertEquals("/api/session/ses_child/permission/perm_test/reply", path)
            assertEquals("once", body.asObjectOrNull().str("decision"))
            if (fail) error("503 unavailable")
            null
        }
        native.events(Json.obj("type" to "permission.asked", "data" to Json.obj("id" to "perm_test", "sessionID" to "ses_child", "action" to "shell", "resources" to listOf("pwd"))))
        assertThrows(IllegalStateException::class.java) { native.request("POST", "/permission/perm_test/reply", Json.obj("reply" to "once"), RequestOptions()) }
        fail = false
        assertTrue(native.request("POST", "/permission/perm_test/reply", Json.obj("reply" to "once"), RequestOptions()).data!!.asBoolean)
        assertEquals(2, paths.size)
    }

    @Test fun `permission rejection feedback uses v1 wording and other replies send no message`() {
        val bodies = mutableListOf<JsonObject?>()
        val native = adapter { _, _, body -> bodies.add(body.asObjectOrNull()); null }
        for (id in listOf("perm_reject", "perm_blank", "perm_once")) native.events(Json.obj("type" to "permission.asked",
            "data" to Json.obj("id" to id, "sessionID" to "ses_test", "action" to "shell", "resources" to listOf("pwd"))))
        native.request("POST", "/permission/perm_reject/reply", Json.obj("reply" to "reject", "message" to "  Use rg instead  "), RequestOptions())
        native.request("POST", "/permission/perm_blank/reply", Json.obj("reply" to "reject", "message" to "   "), RequestOptions())
        native.request("POST", "/permission/perm_once/reply", Json.obj("reply" to "once", "message" to "ignored"), RequestOptions())
        assertEquals("The user rejected permission to use this specific tool call with the following feedback: Use rg instead",
            bodies[0].str("message"))
        assertFalse(bodies[1]!!.has("message"))
        assertFalse(bodies[2]!!.has("message"))
        assertEquals(listOf("reject", "reject", "once"), bodies.map { it.str("decision") })
    }

    @Test fun `staged rewinds commit through the native revert route`() {
        val calls = mutableListOf<String>()
        val native = adapter { method, path, _ ->
            calls.add("$method $path")
            if (method == "GET" && path == "/api/session/ses_test") Json.obj("data" to Json.obj("id" to "ses_test", "title" to "Test",
                "time" to Json.obj("created" to 1, "updated" to 2))) else Json.obj()
        }
        val session = native.request("POST", "/session/ses_test/revert-commit", null, RequestOptions()).data.asObjectOrNull()
        assertEquals("ses_test", session.str("id"))
        assertEquals("POST /api/session/ses_test/revert/commit", calls.first())
        assertTrue("GET /api/session/ses_test" in calls)
    }

    @Test fun `turn diffs anchor a named reply on the user message that opened its turn`() {
        val calls = mutableListOf<String>()
        val page = Json.array(listOf(Json.obj("id" to "msg_reply", "type" to "assistant"), Json.obj("id" to "msg_tool", "type" to "assistant"),
            Json.obj("id" to "msg_prompt", "type" to "user"), Json.obj("id" to "msg_old_reply", "type" to "assistant")))
        val native = adapter { _, path, _ ->
            calls.add(path)
            when {
                path.startsWith("/api/session/ses_test/message?") -> Json.obj("data" to page)
                path.startsWith("/api/session/ses_test/diff") -> Json.obj("data" to Json.array(listOf(Json.obj("file" to path))))
                else -> error("Unexpected request $path")
            }
        }
        fun diff(query: String) = native.request("GET", "/session/ses_test/diff$query", null, RequestOptions()).data!!.asJsonArray
        assertEquals("/api/session/ses_test/diff?from=msg_prompt", diff("?messageID=msg_reply").single().asJsonObject.str("file"))
        assertEquals("/api/session/ses_test/message?limit=200&order=desc", calls[0])
        // A user message names its own turn.
        assertEquals("/api/session/ses_test/diff?from=msg_prompt", diff("?messageID=msg_prompt").single().asJsonObject.str("file"))
        // The opening prompt is outside the page, so no diff can be named.
        assertEquals(0, diff("?messageID=msg_old_reply").size())
        // A message outside the page is passed through unchanged.
        assertEquals("/api/session/ses_test/diff?from=msg_unknown", diff("?messageID=msg_unknown").single().asJsonObject.str("file"))
        calls.clear()
        assertEquals("/api/session/ses_test/diff", diff("").single().asJsonObject.str("file"))
        assertEquals(listOf("/api/session/ses_test/diff"), calls)
    }

    @Test fun `prompt admission commits staged edits and preserves system context`() {
        val calls = mutableListOf<Pair<String, JsonElement?>>()
        val native = adapter { _, path, body ->
            calls.add(path to body)
            if (path == "/api/session/ses_test") Json.obj("data" to Json.obj("revert" to Json.obj("messageID" to "old"))) else null
        }
        native.request("POST", "/session/ses_test/prompt_async", Json.obj("messageID" to "msg_new", "agent" to "build", "model" to Json.obj("providerID" to "test", "modelID" to "model"),
            "variant" to "high", "system" to "IDE context", "parts" to listOf(Json.obj("type" to "text", "text" to "hello"), Json.obj("type" to "file", "url" to "data:image/png;base64,eA==", "filename" to "x.png"))), RequestOptions())
        assertEquals(listOf("/api/session/ses_test/agent", "/api/session/ses_test/model", "/api/session/ses_test", "/api/session/ses_test/revert/commit",
            "/api/experimental/session/ses_test/instructions/entries/varro.system", "/api/session/ses_test/prompt"), calls.map { it.first })
        assertEquals("high", calls[1].second.asObjectOrNull().obj("model").str("variant"))
        val payload = calls.last().second.asObjectOrNull()
        assertEquals("steer", payload.str("delivery"))
        assertEquals("msg_new", payload.str("id"))
        assertEquals("hello", payload.str("text"))
        assertEquals("data:image/png;base64,eA==", payload.arr("files")!![0].asJsonObject.str("uri"))
    }

    @Test fun `steering resume uses a steer scoped interrupt without admitting input`() {
        val calls = mutableListOf<Pair<String, JsonElement?>>()
        val native = adapter { method, path, body ->
            calls.add(path to body)
            when (path) {
                "/api/session/ses_test/inbox" -> {
                    assertEquals("GET", method)
                    Json.obj("data" to listOf(Json.obj("id" to "msg_queue", "type" to "user", "delivery" to "queue"),
                        Json.obj("id" to "msg_steer", "type" to "user", "delivery" to "steer")))
                }
                "/api/session/ses_test/interrupt?resume=true" -> { assertEquals("POST", method); null }
                else -> error("Unexpected request $path")
            }
        }
        native.setServerVersion("2.6.4")
        assertTrue(native.request("POST", "/session/ses_test/resume-steering", null, RequestOptions()).data!!.asBoolean)
        assertEquals(listOf("/api/session/ses_test/inbox", "/api/session/ses_test/interrupt?resume=true"), calls.map { it.first })
        assertEquals(Json.obj(), calls.last().second)
    }

    @Test fun `steering and queued prompts stay pending where a separate resume is unsafe`() {
        for (version in listOf("2.6.5", "2.7.0", null)) {
            val calls = mutableListOf<String>()
            val native = adapter { method, path, _ ->
                calls.add("$method $path")
                Json.obj("data" to listOf(Json.obj("id" to "msg_steer", "type" to "user", "delivery" to "steer"),
                    Json.obj("id" to "msg_queue", "type" to "user", "delivery" to "queue")))
            }
            native.setServerVersion(version)
            val failure = assertThrows(IllegalStateException::class.java) {
                native.request("POST", "/session/ses_test/resume-steering", null, RequestOptions())
            }
            assertTrue(failure.message!!.startsWith("Cannot resume steering separately"))
            assertEquals(listOf("GET /api/session/ses_test/inbox"), calls)
        }
    }

    @Test fun `steering without queued prompts resumes on current servers`() {
        val calls = mutableListOf<String>()
        val native = adapter { method, path, _ ->
            calls.add("$method $path")
            if (method == "GET") Json.obj("data" to listOf(Json.obj("id" to "msg_steer", "type" to "user", "delivery" to "steer"))) else null
        }
        native.setServerVersion("2.6.7")
        assertTrue(native.request("POST", "/session/ses_test/resume-steering", null, RequestOptions()).data!!.asBoolean)
        assertEquals("POST /api/session/ses_test/interrupt?resume=true", calls.last())
    }

    @Test fun `steering resume is a no-op when only queued or non-user input remains`() {
        val native = adapter { method, path, _ ->
            assertEquals("GET", method)
            assertEquals("/api/session/ses_test/inbox", path)
            Json.obj("data" to listOf(Json.obj("id" to "msg_queue", "type" to "user", "delivery" to "queue"),
                Json.obj("id" to "msg_synthetic", "type" to "synthetic", "delivery" to "steer")))
        }
        assertFalse(native.request("POST", "/session/ses_test/resume-steering", null, RequestOptions()).data!!.asBoolean)
    }

    @Test fun `steering resume surfaces failures without deleting pending input`() {
        val calls = mutableListOf<String>()
        val native = adapter { method, path, _ ->
            calls.add(path)
            if (method == "GET") Json.obj("data" to listOf(Json.obj("id" to "msg_steer", "type" to "user", "delivery" to "steer")))
            else error("Resume failed")
        }
        assertThrows(IllegalStateException::class.java) {
            native.request("POST", "/session/ses_test/resume-steering", null, RequestOptions())
        }
        assertEquals(listOf("/api/session/ses_test/inbox", "/api/session/ses_test/interrupt?resume=true"), calls)
    }

    @Test fun `invalid steering inboxes never admit new input`() {
        for (inbox in listOf(Json.obj(), Json.array(listOf(Json.obj("type" to "user", "delivery" to "steer"))))) {
            val native = adapter { method, path, _ ->
                assertEquals("GET", method)
                assertEquals("/api/session/ses_test/inbox", path)
                Json.obj("data" to inbox)
            }
            assertThrows(IllegalStateException::class.java) {
                native.request("POST", "/session/ses_test/resume-steering", null, RequestOptions())
            }
        }
    }

    @Test fun `explicit prompt delivery survives transcript reload`() {
        for (delivery in listOf(null, "steer", "queue", "invalid")) {
            var admitted: JsonObject? = null
            val native = adapter { _, path, body ->
                if (path.endsWith("/prompt")) admitted = body.asObjectOrNull()
                if (path == "/api/session/ses_test") Json.obj("data" to Json.obj("id" to "ses_test")) else null
            }
            native.request("POST", "/session/ses_test/prompt_async", Json.obj("messageID" to "msg_sent",
                "delivery" to delivery, "parts" to listOf(Json.obj("type" to "text", "text" to "Continue"))), RequestOptions())
            val expected = delivery?.takeIf { it == "steer" || it == "queue" }
            assertEquals(expected, admitted.obj("metadata").str("varroDelivery"))
            val restored = OpenCodeV2Projection.message(Json.obj("id" to "msg_sent", "type" to "user",
                "text" to "Continue", "metadata" to admitted?.get("metadata")), "ses_test", "/project").obj("info")
            assertEquals(expected, restored.str("delivery"))
            assertFalse(restored.hasNonNull("pendingDelivery"))
        }
    }

    @Test fun `follow-up attribution survives native admission history direct reads and inbox projection`() {
        for (title in listOf(null, "  Fix parser  ", "x".repeat(41), "Fix\nall", "Fix\u202eall")) {
            var admitted: JsonObject? = null
            val native = adapter { _, path, body ->
                when {
                    path.endsWith("/prompt") -> { admitted = body.asObjectOrNull(); Json.obj("data" to true) }
                    path.endsWith("/message/msg_sent") -> Json.obj("data" to Json.obj("id" to "msg_sent", "type" to "user", "text" to "Fix it", "metadata" to admitted?.get("metadata")))
                    path.endsWith("/inbox") -> Json.obj("data" to listOf(Json.obj("id" to "msg_sent", "type" to "user", "delivery" to "queue", "payload" to admitted)))
                    path.contains("/message?") -> Json.obj("data" to emptyList<Any>())
                    path == "/api/session/ses_test" -> Json.obj("data" to Json.obj("id" to "ses_test"))
                    else -> null
                }
            }
            native.request("POST", "/session/ses_test/prompt_async", Json.obj("messageID" to "msg_sent", "delivery" to "queue",
                "followupTitle" to title, "parts" to listOf(Json.obj("type" to "text", "text" to "Fix it"))), RequestOptions())
            val expected = if (title == "  Fix parser  ") "Fix parser" else null
            assertEquals(expected, admitted.obj("metadata").str("varroFollowupTitle"))
            assertEquals("queue", admitted.obj("metadata").str("varroDelivery"))
            val direct = native.request("GET", "/session/ses_test/message/msg_sent", null, RequestOptions()).data.asObjectOrNull()
            assertEquals(expected, direct.obj("info").str("followupTitle"))
            val pending = native.request("GET", "/session/ses_test/message?limit=2", null, RequestOptions()).data!!.asJsonArray.single().asJsonObject
            assertEquals(expected, pending.obj("info").str("followupTitle"))
            assertEquals("queue", pending.obj("info").str("pendingDelivery"))
        }
    }

    @Test fun `metadata and archive times survive adapter recreation without server patches`() {
        val root = temporary.newFolder().toPath()
        val value = Json.obj("id" to "ses_test", "title" to "test", "location" to Json.obj("directory" to "/project"), "time" to Json.obj("created" to 1, "updated" to 2))
        fun create() = OpenCodeV2Adapter({ method, path, _, _ ->
            assertEquals("GET", method)
            OpenCodeResponse(if (path == "/openapi.json") Json.obj("paths" to Json.obj()) else Json.obj("data" to value))
        }, OpenCodeV2SessionState(root))
        create().request("PATCH", "/session/ses_test", Json.obj("metadata" to Json.obj("varro" to Json.obj("permissionMode" to "auto",
            "pauses" to listOf(Json.obj("messageId" to "msg_paused", "pausedAt" to 1000)))), "time" to Json.obj("archived" to 3)), RequestOptions())
        val restored = create().request("GET", "/session/ses_test", null, RequestOptions()).data.asObjectOrNull()
        assertEquals("auto", restored.obj("metadata").obj("varro").str("permissionMode"))
        assertEquals(1000L, restored.obj("metadata").obj("varro").arr("pauses")!![0].asJsonObject.long("pausedAt"))
        assertEquals(1L, restored.obj("time").long("created"))
        assertEquals(3L, restored.obj("time").long("archived"))
        assertEquals("2", restored.str("version"))
        assertEquals(false, restored.bool("sharingSupported"))
    }

    @Test fun `generated skill and shell records remain completed transcript activity`() {
        val skill = OpenCodeV2Projection.message(Json.obj("id" to "msg_skill", "type" to "skill", "skill" to "review", "text" to "instructions", "time" to Json.obj("created" to 1)), "ses_test")
        assertEquals("assistant", skill.obj("info").str("role"))
        val tool = skill.arr("parts")!![0].asJsonObject
        assertEquals("skill", tool.str("tool"))
        assertEquals("completed", tool.obj("state").str("status"))
        assertEquals("instructions", tool.obj("state").str("output"))
        val shell = OpenCodeV2Projection.message(Json.obj("id" to "msg_shell", "shellID" to "shell_test", "type" to "shell", "command" to "false", "status" to "exited", "exit" to 1, "time" to Json.obj("created" to 1)), "ses_test")
        assertEquals("error", shell.arr("parts")!![0].asJsonObject.obj("state").str("status"))
    }

    @Test fun `pre-turn errors precede idle and retain a stable history identity`() {
        val native = adapter { _, _, _ -> error("No requests expected") }
        val events = native.events(Json.obj("id" to "evt_failure", "type" to "session.execution.failed", "created" to 10,
            "data" to Json.obj("sessionID" to "ses_test", "error" to Json.obj("message" to "Provider refused", "status" to 401))))
        assertEquals(listOf("message.updated", "session.error", "session.status"), events.map { it.str("type") })
        assertEquals("msg_failure", events[0].obj("properties").obj("info").str("id"))
        assertEquals("Provider refused", events[0].obj("properties").obj("info").obj("error").obj("data").str("message"))
    }

    @Test fun `message pagination enforces aggregate byte budget and repeated cursor detection`() {
        val native = adapter { _, path, _ -> if (path.endsWith("inbox")) Json.obj("data" to emptyList<Any>()) else Json.obj("data" to listOf(Json.obj("id" to "control", "type" to "model-switched")), "cursor" to Json.obj("next" to "same")) }
        assertThrows(IllegalArgumentException::class.java) { native.request("GET", "/session/ses_test/message", null, RequestOptions()) }
        assertThrows(OpenCodeResponseTooLargeException::class.java) { native.request("GET", "/session/ses_test/message", null, RequestOptions(maxResponseBytes = 8)) }
    }

    @Test fun `projected histories share one wire limit across pages and limit what is kept`() {
        val limits = mutableListOf<Long>()
        val native = OpenCodeV2Adapter({ _, path, _, options ->
            limits.add(options.maxResponseBytes)
            options.onResponseBytes?.invoke(100)
            OpenCodeResponse(if (path.endsWith("inbox")) Json.obj("data" to emptyList<Any>()) else Json.obj("data" to listOf(Json.obj("id" to "msg_${limits.size}",
                "type" to "user", "text" to "hi")), "cursor" to Json.obj("next" to "page-${limits.size}".takeIf { limits.size < 3 })))
        }, OpenCodeV2SessionState(temporary.newFolder().toPath()))
        fun read(kept: Long) = native.request("GET", "/session/ses_test/message", null, RequestOptions(maxResponseBytes = 1000, maxProjectedHistoryBytes = kept))
        assertEquals(2, read(1000).data.asArrayOrNull()!!.size())
        assertEquals(listOf(1000L, 900L, 800L), limits)
        limits.clear()
        assertThrows(OpenCodeResponseTooLargeException::class.java) { read(80) }
    }

    @Test fun `interruption events record cancellation before idle without duplicating durable sequence`() {
        val projected = OpenCodeV2Events.project(Json.obj("id" to "evt_interrupted", "type" to "session.execution.interrupted",
            "created" to 10, "durable" to Json.obj("seq" to 7), "data" to Json.obj("sessionID" to "ses_test")), Json.obj())
        assertEquals(listOf("session.error", "session.status"), projected.map { it.str("type") })
        assertEquals("MessageAbortedError", projected[0].obj("properties").obj("error").str("name"))
        assertEquals(7L, projected[0].long("seq"))
        assertEquals("evt_interrupted:idle", projected[1].str("id"))
        assertFalse(projected[1].has("seq"))
        assertEquals("idle", projected[1].obj("properties").obj("status").str("type"))
    }

    @Test fun `interrupted history retains markers and user parent across page boundaries`() {
        val interrupted = Json.obj("id" to "msg_interrupted", "type" to "idle", "outcome" to "interrupted", "time" to Json.obj("created" to 10))
        assertTrue(OpenCodeV2Projection.transcript(interrupted))
        assertFalse(OpenCodeV2Projection.transcript(interrupted.deepCopy().apply { addProperty("outcome", "succeeded") }))
        val projected = OpenCodeV2Projection.message(interrupted, "ses_test")
        assertEquals("MessageAbortedError", projected.obj("info").obj("error").str("name"))
        assertEquals(10L, projected.obj("info").obj("time").long("completed"))
        assertTrue(projected.arr("parts")!!.isEmpty)
        val calls = mutableListOf<String>()
        val native = adapter { _, path, _ ->
            calls.add(path)
            when {
                path.endsWith("inbox") -> Json.obj("data" to emptyList<Any>())
                path.contains("cursor=older") -> Json.obj("data" to listOf(Json.obj("id" to "msg_user", "type" to "user", "text" to "Prompt")))
                path.contains("/message?") -> Json.obj("data" to listOf(interrupted), "cursor" to Json.obj("next" to "older"))
                else -> error("Unexpected request $path")
            }
        }
        val response = native.request("GET", "/session/ses_test/message?limit=1", null, RequestOptions(captureNextCursor = true))
        val messages = response.data!!.asJsonArray
        assertEquals(1, messages.size())
        assertEquals("msg_user", messages.single().asJsonObject.obj("info").str("parentID"))
        assertEquals("MessageAbortedError", messages.single().asJsonObject.obj("info").obj("error").str("name"))
        assertEquals("older", response.nextCursor)
        assertEquals(1, calls.count { it.contains("cursor=older") })
    }

    @Test fun `setup requires explicit free text pricing without configuration or credentials`() {
        val free = Json.obj("id" to "free", "providerID" to "opencode", "enabled" to true,
            "capabilities" to Json.obj("input" to listOf("text"), "output" to listOf("text/plain")),
            "cost" to listOf(Json.obj("input" to 0, "output" to 0)))
        val models = listOf(free, free.deepCopy().apply { addProperty("id", "unknown"); remove("cost") },
            free.deepCopy().apply { addProperty("id", "paid"); arr("cost")!![0].asJsonObject.add("cache", Json.obj("read" to 1)) },
            free.deepCopy().apply { addProperty("id", "disabled"); addProperty("enabled", false) },
            free.deepCopy().apply { addProperty("id", "images"); obj("capabilities")!!.add("output", Json.array(listOf("image"))) })
        for (mode in listOf("public", "connected", "configured")) {
            val config = Json.obj().apply { if (mode == "configured") add("providers", Json.obj("opencode" to Json.obj())) }
            val native = adapter { _, path, _ -> Json.obj("data" to when (path) {
                "/api/config" -> listOf(Json.obj("info" to config))
                "/api/model" -> models
                "/api/provider" -> listOf(Json.obj("id" to "opencode", "activation" to "enabled"))
                "/api/integration" -> if (mode == "connected") listOf(Json.obj("id" to "opencode",
                    "connections" to listOf(Json.obj("type" to "credential")))) else emptyList()
                else -> error(path)
            }) }
            val catalog = native.request("GET", "/config/providers", null, RequestOptions()).data.asObjectOrNull()
            val provider = catalog.arr("providers")!!.single().asJsonObject
            assertEquals(if (mode == "public") listOf("free") else null, provider.arr("freeModelIDs")?.strings())
            val connected = native.request("GET", "/provider", null, RequestOptions()).data.asObjectOrNull().arr("connected")!!
            assertEquals(mode == "connected", "opencode" in connected.strings())
        }
    }

    @Test fun `aborted assistant keeps the failed idle explanation after restart recovery expires`() {
        val native = adapter { _, path, _ ->
            if (path.endsWith("inbox")) Json.obj("data" to emptyList<Any>()) else Json.obj("data" to listOf(
                Json.obj("id" to "failure", "type" to "idle", "outcome" to "failed", "time" to Json.obj("created" to 3)),
                Json.obj("id" to "step", "type" to "assistant", "error" to Json.obj("type" to "MessageAbortedError"), "time" to Json.obj("created" to 2)),
                Json.obj("id" to "prompt", "type" to "user", "text" to "Prompt", "time" to Json.obj("created" to 1))))
        }
        val messages = native.request("GET", "/session/ses_test/message", null, RequestOptions()).data!!.asJsonArray
        assertEquals(listOf("prompt", "step", "failure"), messages.map { it.asJsonObject.obj("info").str("id") })
    }

    @Test fun `interruption markers are not suppressed by preceding assistant failure`() {
        val native = adapter { _, path, _ ->
            if (path.endsWith("inbox")) Json.obj("data" to emptyList<Any>()) else Json.obj("data" to listOf(
                Json.obj("id" to "msg_interrupted", "type" to "idle", "outcome" to "interrupted", "time" to Json.obj("created" to 3)),
                Json.obj("id" to "msg_failed", "type" to "idle", "outcome" to "failed", "time" to Json.obj("created" to 2)),
                Json.obj("id" to "msg_assistant", "type" to "assistant", "error" to Json.obj("type" to "APIError"), "time" to Json.obj("created" to 2)),
                Json.obj("id" to "msg_user", "type" to "user", "text" to "Prompt", "time" to Json.obj("created" to 1))))
        }
        val messages = native.request("GET", "/session/ses_test/message", null, RequestOptions()).data!!.asJsonArray
        assertEquals(listOf("msg_user", "msg_assistant", "msg_interrupted"), messages.map { it.asJsonObject.obj("info").str("id") })
        assertEquals("msg_user", messages.last().asJsonObject.obj("info").str("parentID"))
    }
}
