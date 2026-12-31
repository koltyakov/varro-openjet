package varro.host

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import varro.protocol.*
import java.nio.file.Files

class NativePermissionRulesTest {
    @get:Rule val temporary = TemporaryFolder()
    private fun rule(resource: String, effect: String = "allow", action: String = "shell") =
        Json.obj("action" to action, "resource" to resource, "effect" to effect)
    private fun rules() = Json.array(listOf(rule("git *"), rule("git push*", "deny"), rule("git reset --hard*", "ask")))

    @Test fun `last match uses concrete resources native wildcard normalization and malformed rule safety`() {
        for ((resource, expected) in listOf("git fetch origin" to "allow", "git" to "allow",
            "git push origin main" to "deny", "git reset --hard HEAD" to "ask", "npm test" to null)) {
            assertEquals(expected, NativePermissionRules.resolve(rules(), "shell", resource))
        }
        val wildcard = Json.array(listOf(rule("echo [a].?*", action = "sh?ll")))
        assertEquals("allow", NativePermissionRules.resolve(wildcard, "shell", "echo [a].x"))
        assertNull(NativePermissionRules.resolve(wildcard, "shell", "echo a.x"))
        assertNull(NativePermissionRules.resolve(wildcard, "shell", "prefix echo [a].x"))
        assertEquals("deny", NativePermissionRules.resolve(Json.array(listOf(rule("git *"), rule("git show private\\*", "deny"))),
            "shell", "git show private/secret"))
        assertNull(NativePermissionRules.resolve(rules().apply { add(Json.obj("action" to "shell")) }, "shell", "git fetch"))
    }

    @Test fun `redundant grants are skipped without crossing exceptions or broadening syntax`() {
        val existing = rules()
        assertEquals(existing, NativePermissionRules.appendAllows(existing, "shell", listOf("git fetch *", "git fetch origin")))
        assertEquals(4, NativePermissionRules.appendAllows(existing, "shell", listOf("git *", "git push*", "git reset --hard*")).size())
        assertEquals(5, NativePermissionRules.appendAllows(existing, "shell", listOf("git push*", "git reset --hard*")).size())
        val fresh = NativePermissionRules.appendAllows(JsonArray(), "shell", listOf("git fetch *", "git fetch *", "git fetch origin", "head *"))
        assertEquals(2, fresh.size())
        assertEquals(fresh, NativePermissionRules.appendAllows(fresh, "shell", listOf("git fetch")))
        assertEquals(3, NativePermissionRules.appendAllows(fresh, "shell", listOf("git fetch*")).size())
        assertEquals(3, NativePermissionRules.appendAllows(fresh, "shell", listOf("git ?etch *")).size())
        val overlap = Json.array(listOf(rule("*", action = "*"), rule("git * --force", "ask")))
        assertEquals(3, NativePermissionRules.appendAllows(overlap, "shell", listOf("git fetch *")).size())
        assertEquals(overlap, NativePermissionRules.appendAllows(overlap, "shell", listOf("head *")))
        val malformed = existing.deepCopy().apply { add(Json.obj("action" to "shell", "effect" to "unknown")) }
        assertEquals(5, NativePermissionRules.appendAllows(malformed, "shell", listOf("git fetch *")).size())
        assertEquals(3, existing.size())
    }

    @Test fun `project and global grants preserve exact documents for redundant scopes and append past exceptions`() {
        for (global in listOf(false, true)) {
            val root = temporary.newFolder().toPath()
            val path = root.resolve("opencode.jsonc")
            val original = "{ /* keep */ \"permissions\": ${rules()}, \"model\":\"p/m\" }\n"
            Files.writeString(path, original)
            fun allow(patterns: List<String>) = if (global) GlobalPermissionConfig(root).allow("bash", patterns)
                else ProjectPermissionConfig(root, { true }).allow("bash", patterns)
            assertEquals(3, allow(listOf("git fetch *")).size())
            assertEquals(original, Files.readString(path))
            assertEquals(4, allow(listOf("git push*")).size())
            assertTrue(Files.readString(path).contains("/* keep */"))
            assertEquals("allow", NativePermissionRules.resolve(Json.parse(ProjectPermissionConfig.stripJsonComments(Files.readString(path)))
                .asJsonObject.arr("permissions")!!, "shell", "git push origin main"))
        }
    }

    private fun permission(resources: Any? = listOf("git fetch origin")) = Json.obj("permission" to Json.obj(
        "id" to "perm", "sessionID" to "child", "type" to "bash", "patterns" to resources, "always" to listOf("*"),
        "metadata" to Json.obj("command" to "git fetch origin")))

    @Test fun `managed approvals require a person and never infer savable scopes from resources`() {
        val pending = varro.server.OpenCodeV2Projection.permission(Json.obj("id" to "perm", "sessionID" to "child",
            "action" to "shell", "resources" to listOf("git fetch origin"), "metadata" to Json.obj("required" to true)))
        assertEquals(listOf("git fetch origin"), pending.arr("patterns")!!.strings())
        assertEquals(0, pending.arr("always")!!.size())
        val judge = PermissionJudge({ error("No model lookup") }, { _, _, _, _ -> error("No automatic review") }, {})
        assertEquals("ask", judge.judge(Json.obj("permission" to pending)).str("decision"))
    }

    @Test fun `configured shell decisions precede inference recheck every request and preserve deny and ask exceptions`() {
        var config = rules()
        var reads = 0
        val judge = PermissionJudge({ error("No model lookup") }, { method, path, _, timeout ->
            if (path == "/api/agent") return@PermissionJudge Json.obj("data" to listOf(Json.obj("id" to "build", "permissions" to config)))
            assertEquals("GET", method); assertEquals("/config", path); assertEquals(2000L, timeout)
            reads++
            Json.obj("permissions" to config)
        }, { error("No helper") }, apiVersion = { 2 })
        for ((resources, expected) in listOf(
            listOf("git fetch origin") to "allow", listOf("git fetch origin", "git push origin main") to "reject",
            listOf("git reset --hard HEAD") to "ask")) {
            assertEquals(expected, judge.judge(permission(resources)).str("decision"))
        }
        config = config.deepCopy().apply { add(rule("git *", "ask")) }
        assertEquals("ask", judge.judge(permission()).str("decision"))
        assertEquals(4, reads)
    }

    @Test fun `only scoped grants bypass review and an agent restriction wins over a matching tool grant`() {
        for (action in listOf("*", "*_*", "?*_*")) {
            assertNull(NativePermissionRules.resolve(Json.array(listOf(rule("*", action = action))), "docs_read", "*"))
        }
        assertNull(NativePermissionRules.resolve(Json.array(listOf(rule("*"))), "shell", "git push"))
        val grant = rule("*", action = "docs_*")
        var agent: String? = "build"
        var required = false
        val judge = PermissionJudge({ error("No inference") }, { _, path, _, _ ->
            assertFalse(required)
            when (path) {
                "/config" -> Json.obj("permissions" to listOf(grant))
                "/api/agent" -> Json.obj("data" to listOf(
                    Json.obj("id" to "build", "permissions" to listOf(grant)),
                    Json.obj("id" to "plan", "permissions" to listOf(grant, rule("*", "deny", "docs_read")))))
                "/api/session/child/message/msg%201" -> Json.obj("data" to Json.obj("type" to "assistant", "agent" to agent))
                else -> fail("Unexpected request $path").let { null }
            }
        }, {}, apiVersion = { 2 })
        val input = permission(listOf("*"))
        val request = input.obj("permission")!!
        request.addProperty("type", "docs_read")
        request.addProperty("messageID", "msg 1")
        assertEquals("allow", judge.judge(input).str("decision"))
        agent = "plan"
        assertEquals("reject", judge.judge(input).str("decision"))
        agent = null
        assertEquals("ask", judge.judge(input).str("decision"))
        agent = "build"
        required = true
        request.obj("metadata")!!.addProperty("required", true)
        assertEquals("ask", judge.judge(input).str("decision"))
    }

    @Test fun `a broad OpenCode tool grant does not skip review of calls that act on other sessions`() {
        val grant = Json.obj("permissions" to listOf(rule("*", action = "opencode_*")))
        var configReads = 0
        val judge = PermissionJudge({ "p/m" }, { _, path, _, _ -> when (path) {
            "/config" -> { configReads++; grant }
            "/api/agent" -> Json.obj("data" to listOf(grant.deepCopy().apply { addProperty("id", "build") }))
            else -> error("Reviewer unavailable")
        } }, {}, apiVersion = { 2 })
        for (tool in listOf("opencode_api", "opencode_session_prompt", "opencode_session_create")) {
            val input = permission(listOf("*")).apply { obj("permission")!!.addProperty("type", tool) }
            assertTrue(judge.judge(input).str("reason")!!.startsWith("Permission review failed"))
        }
        assertEquals(0, configReads)
    }

    @Test fun `unverified config asks and missing malformed or partially configured resources never auto allow`() {
        val failed = PermissionJudge({ error("No model") }, { _, _, _, _ -> error("timeout") }, {}, apiVersion = { 2 })
        assertEquals("Cannot verify configured shell permissions.", failed.judge(permission()).str("reason"))
        for (resources in listOf(null, listOf(3), listOf(""), listOf("git fetch", "cargo build"))) {
            val judge = PermissionJudge({ "p/m" }, { _, path, _, _ ->
                if (path == "/config") Json.obj("permissions" to rules()) else error("No available reviewer")
            }, {}, apiVersion = { 2 })
            assertEquals("ask", judge.judge(permission(resources)).str("decision"))
        }
        var configReads = 0
        val defaultAsk = PermissionJudge({ "p/m" }, { _, path, _, _ ->
            if (path == "/config") { configReads++; Json.obj("permissions" to listOf(rule("*", "ask"))) } else error("Reviewer unavailable")
        }, {}, apiVersion = { 2 })
        assertTrue(defaultAsk.judge(permission(listOf("cargo build"))).str("reason")!!.startsWith("Permission review failed"))
        assertEquals(1, configReads)
    }

    /** A server whose agents have the configured rules followed by their own. */
    private fun agentJudge(config: List<JsonObject>, agents: Map<String, List<JsonObject>>?, reads: MutableList<String> = mutableListOf()) =
        PermissionJudge({ error("No inference") }, { _, path, _, _ ->
            reads += path
            when {
                path == "/config" -> Json.obj("permissions" to config)
                path == "/api/agent" -> Json.obj("data" to (agents ?: error("offline")).map { (id, own) ->
                    Json.obj("id" to id, "permissions" to listOf(rule("*", action = "*")) + config + own) })
                path.startsWith("/api/session/") -> Json.obj("data" to Json.obj("type" to "assistant", "agent" to path.substringAfterLast('/')))
                else -> error("Unexpected request $path")
            }
        }, {}, apiVersion = { 2 })

    private fun call(agent: String?, type: String, resource: String = "*") = Json.obj("permission" to Json.obj("id" to "perm",
        "sessionID" to "child", "messageID" to agent, "type" to type, "pattern" to listOf(resource), "metadata" to Json.obj()))

    @Test fun `the rules of the requesting agent decide in both directions`() {
        val deny = rule("*", "deny", "mytool_*")
        val permit = rule("*", action = "mytool_*")
        for ((config, parent) in listOf(emptyList<JsonObject>() to listOf(deny), listOf(deny) to emptyList())) {
            val judge = agentJudge(config, mapOf("parent" to parent, "child" to listOf(permit)))
            val denied = judge.judge(call("parent", "mytool_list"))
            assertEquals("reject" to "Denied by the parent agent's configured tool permissions.", denied.str("decision") to denied.str("reason"))
            assertEquals("allow", judge.judge(call("child", "mytool_list")).str("decision"))
        }
        val asks = agentJudge(listOf(permit), mapOf("child" to listOf(rule("*", "ask", "mytool_*"))))
        assertEquals("ask", asks.judge(call("child", "mytool_list")).str("decision"))
        assertEquals("ask", asks.judge(call("missing", "mytool_list")).str("decision"))
    }

    @Test fun `an agent denial rejects built-in actions and unreadable rules ask`() {
        for ((type, action) in listOf("websearch" to "websearch", "edit" to "edit", "skill" to "skill", "task" to "subagent", "read" to "read")) {
            val reads = mutableListOf<String>()
            val judge = agentJudge(emptyList(), mapOf("build" to emptyList(), "reviewer" to listOf(rule("*", "deny", action))), reads)
            val denied = judge.judge(call("reviewer", type, "target"))
            assertEquals("reject" to "Denied by the reviewer agent's configured tool permissions.", denied.str("decision") to denied.str("reason"))
            assertFalse("/config" in reads)
        }
        // An allowance of the agent leaves the action to the usual checks.
        assertEquals("ask", agentJudge(emptyList(), mapOf("build" to emptyList())).judge(call("build", "external_directory", "/x/*")).str("decision"))
        assertEquals("allow", agentJudge(emptyList(), mapOf("build" to emptyList())).judge(call("build", "read", "a.ts")).str("decision"))
        val unreadable = agentJudge(emptyList(), null)
        assertEquals("ask", unreadable.judge(call("build", "read", "a.ts")).str("decision"))
        assertEquals("allow", unreadable.judge(call(null, "read", "a.ts")).str("decision"))
    }
}
