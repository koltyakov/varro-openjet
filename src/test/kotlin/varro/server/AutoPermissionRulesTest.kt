package varro.server

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import org.junit.Assert.*
import org.junit.Test
import varro.host.NativePermissionRule
import varro.host.NativePermissionRules
import varro.host.SessionPermissionRules
import varro.host.toJson
import varro.protocol.*

/** Port of `auto-permission-rules.test.ts` and the Auto approve cases of `adapter.test.ts`. */
class AutoPermissionRulesTest {
    private fun allow(action: String, resource: String = "*") = NativePermissionRule(action, resource, "allow")
    private fun ask(action: String, resource: String = "*") = NativePermissionRule(action, resource, "ask")
    private fun deny(action: String, resource: String = "*") = NativePermissionRule(action, resource, "deny")
    private val autoMode = SessionPermissionRules.forMode("auto").toJson()
    private val auto = AutoPermissionRules.native(autoMode)
    private val askAgent = AutoPermissionRules.native(Json.array(AskAgentConfig.definition().obj("permission")!!.entrySet()
        .map { Json.obj("permission" to it.key, "pattern" to "*", "action" to it.value) }))

    /** Agents as OpenCode resolves them: defaults, config rules, own rules, and those of a built-in plugin. */
    private fun agents(vararg config: NativePermissionRule, own: Map<String, List<NativePermissionRule>> = emptyMap()) = (listOf(
        "build" to listOf(allow("*"), allow("question"), *config) + own["build"].orEmpty(),
        "general" to listOf(allow("*"), deny("question"), *config),
        "explore" to listOf(allow("*"), deny("*"), allow("read"), allow("grep"), deny("subagent"), *config),
        "title" to listOf(allow("*"), deny("*"), *config),
        "ask" to listOf(allow("*"), *config) + askAgent,
    ) + own.filterKeys { it != "build" }.map { (id, rules) -> id to listOf(allow("*"), *config) + rules })
        .map { (id, rules) -> AutoPermissionRules.AgentRules(id, rules + deny("browser")) }

    /** What OpenCode decides for an agent in a session with Auto approve. */
    private fun evaluate(agents: List<AutoPermissionRules.AgentRules>, id: String, action: String, resource: String = "*") =
        NativePermissionRules.resolveAgent(AutoPermissionRules.toJson(agents.first { it.id == id }.rules +
            AutoPermissionRules.add(auto, AutoPermissionRules.carried(agents))), action, listOf(resource))

    @Test fun `configured denials stay in force after the Auto rules`() {
        val agents = agents(deny("mymcp_*"), deny("skill", "secret"), deny("websearch"), deny("subagent"), deny("read", "*.env"))
        for (id in listOf("build", "ask")) for ((action, resource) in listOf("mymcp_echo" to "*", "skill" to "secret",
            "websearch" to "weather", "subagent" to "general", "read" to "prod.env")) assertEquals("deny", evaluate(agents, id, action, resource))
        assertEquals("ask", evaluate(agents, "build", "skill", "release"))
        assertEquals("ask", evaluate(agents, "build", "other_echo"))
        assertEquals("allow", evaluate(agents, "build", "read", "src/a.ts"))
        assertEquals(listOf(deny("browser")), AutoPermissionRules.carried(agents()))
        assertEquals(listOf(deny("browser")), AutoPermissionRules.carried(agents(allow("mymcp_*"), ask("shell"))))
    }

    @Test fun `later config exceptions are reviewed and replaced denials dropped`() {
        val agents = agents(deny("mymcp_*"), allow("mymcp_read"), allow("mymcp_write*"), deny("mymcp_write_all"),
            deny("read", "*.env*"), allow("read", "*.env.example"))
        for ((action, expected) in listOf("mymcp_echo" to "deny", "mymcp_read" to "ask", "mymcp_write_one" to "ask", "mymcp_write_all" to "deny"))
            assertEquals(action, expected, evaluate(agents, "build", action))
        // Auto approve reads files without asking, so an allowed read does not start asking.
        assertEquals("allow", evaluate(agents, "build", "read", ".env.example"))
        for (config in listOf(arrayOf(deny("mymcp_*"), allow("mymcp_*")), arrayOf(deny("mymcp_echo"), ask("*"))))
            assertEquals(listOf(deny("browser")), AutoPermissionRules.carried(agents(*config)))
        val paths = agents(deny("edit", "docs/*"), allow("edit", "/repo/docs/a.md"))
        assertEquals("ask", evaluate(paths, "build", "edit", "/repo/docs/a.md"))
    }

    @Test fun `a denial is never carried into an agent that allows the tool`() {
        val own = agents(own = mapOf("parent" to listOf(deny("mytool_*")), "child" to listOf(allow("mytool_*"))))
        val shared = agents(deny("mytool_*"), deny("other_*"), own = mapOf("child" to listOf(allow("mytool_*"))))
        assertEquals("ask", evaluate(own, "parent", "mytool_list"))
        for (agents in listOf(own, shared)) assertEquals("ask", evaluate(agents, "child", "mytool_list"))
        assertEquals("deny", evaluate(shared, "child", "other_list"))
        val custom = agents(deny("skill", "secret"), own = mapOf("mine" to listOf(deny("*"), allow("skill"))))
        assertEquals("ask", evaluate(custom, "mine", "skill", "secret"))
    }

    @Test fun `directly allowed actions ask when a custom agent denies them`() {
        val agents = agents(deny("read", "*.env"), own = mapOf("reviewer" to listOf(deny("subagent"), deny("read", "secret/*"))))
        assertEquals("ask", evaluate(agents, "reviewer", "subagent", "general"))
        assertEquals("ask", evaluate(agents, "reviewer", "read", "secret/key.pem"))
        assertEquals("allow", evaluate(agents, "reviewer", "read", "src/a.ts"))
        assertEquals("deny", evaluate(agents, "reviewer", "read", "secret/a.env"))
        assertEquals("allow", evaluate(agents(), "build", "subagent", "general"))
    }

    @Test fun `carried rules are removed without touching those of the user`() {
        val own = listOf(deny("shell", "npm run db *"), allow("mymcp_read"))
        val carried = AutoPermissionRules.carried(agents(deny("mymcp_*"), allow("mymcp_read")))
        val stored = AutoPermissionRules.toJson(AutoPermissionRules.add(auto + own, carried))
        assertEquals(auto.size + own.size + carried.size + 1, stored.size())
        val visible = AutoPermissionRules.remove(stored)
        assertEquals(AutoPermissionRules.toJson(auto + own), visible)
        val layers = SessionPermissionRules.split(Json.obj("permission" to OpenCodeV2Projection.legacyRules(visible)))
        assertEquals("auto" to own.size, layers.mode to layers.own.size)
        assertEquals("allow", NativePermissionRules.resolveAgent(stored, "mymcp_read", listOf("*")))
        assertEquals("deny", NativePermissionRules.resolveAgent(stored, "mymcp_echo", listOf("*")))
        for (foreign in listOf(listOf(ask("varro_auto_v1_9")) + auto + carried, listOf(ask("varro_auto_v1_1")) + auto.drop(1) + deny("mymcp_*"),
            listOf(ask("varro_auto_v1_1")) + auto + allow("mymcp_*")))
            assertEquals(AutoPermissionRules.toJson(foreign), AutoPermissionRules.remove(AutoPermissionRules.toJson(foreign)))
        val full = AutoPermissionRules.native(SessionPermissionRules.forMode("full").toJson())
        assertEquals(full, AutoPermissionRules.add(full, carried))
    }

    private fun plugin(status: String) = Json.obj("id" to "opencode.config.agent", "state" to Json.obj("status" to status))
    private val active = listOf(plugin("active"))
    private fun agent(id: String, vararg rules: NativePermissionRule) = AutoPermissionRules.AgentRules(id, rules.toList())
    private fun document(rules: List<NativePermissionRule> = emptyList(), build: List<NativePermissionRule> = emptyList(), disabled: Boolean? = null) =
        Json.obj("type" to "document", "info" to Json.obj("permissions" to AutoPermissionRules.toJson(rules),
            "agents" to Json.obj("build" to Json.obj("disabled" to disabled, "permissions" to AutoPermissionRules.toJson(build)))))

    @Test fun `agents are complete only with the shared and their own configured rules`() {
        val config = listOf(Json.obj("type" to "directory", "path" to "/repo/.opencode"), document(listOf(deny("mymcp_*")), listOf(ask("read"))))
        val build = agent("build", allow("*"), deny("mymcp_*"), ask("read"))
        fun complete(plugins: List<JsonElement>, config: List<JsonElement>, vararg agents: AutoPermissionRules.AgentRules) =
            AutoPermissionRules.hasConfigured(agents.toList(), plugins, config)
        assertTrue(complete(active, config, build, agent("plan", deny("mymcp_*"))))
        assertFalse(complete(active, config, build, agent("plan")))
        assertFalse(complete(active, config, agent("build", deny("mymcp_*"))))
        assertFalse(complete(active, config))
        assertFalse(complete(emptyList(), emptyList(), agent("build")))
        assertTrue(complete(active, emptyList(), agent("build")))
        // OpenCode will not add these.
        assertTrue(complete(listOf(plugin("failed")), config, agent("build")))
        assertTrue(complete(listOf(Json.obj("id" to "other")), config, agent("build")))
        val enabledAgain = listOf(document(build = listOf(deny("shell")), disabled = true), document(build = listOf(deny("edit")), disabled = false))
        assertTrue(complete(active, enabledAgain, agent("build", deny("edit"))))
        assertFalse(complete(active, enabledAgain, agent("build")))
        for (resource in listOf("~/private/*", "\$HOME/private/*", "~")) {
            val home = listOf(document(listOf(deny("read", resource))))
            assertTrue(complete(active, home, agent("build", deny("read", "/home/me/private/*"))))
            assertFalse(complete(active, home, agent("build")))
        }
    }

    private inner class Server(var denied: List<String>, var loading: String = "done") {
        var stored = JsonArray()
        var writes = 0
        var now = 0L
        var failAgents = false
        var onPause: () -> Unit = {}
        val locations = mutableListOf<String>()
        val adapter = OpenCodeV2Adapter({ method, path, body, _ ->
            val rules = AutoPermissionRules.toJson(denied.map(::deny))
            OpenCodeResponse(when (path.substringBefore('?')) {
                "/api/agent" -> {
                    if (failAgents) error("Agents unavailable")
                    locations += path.substringAfter("%5D=")
                    Json.obj("data" to listOf(Json.obj("id" to "build", "permissions" to if (loading == "done") rules else JsonArray())))
                }
                "/api/plugin" -> Json.obj("data" to if (loading == "plugins") emptyList() else active)
                "/api/config" -> Json.array(listOf(Json.obj("type" to "document", "info" to Json.obj("permissions" to rules))))
                else -> {
                    body.asObjectOrNull().arr("permissions")?.let { stored = it; writes++ }
                    Json.obj("data" to Json.obj("id" to "ses_1", "location" to Json.obj("directory" to "/stored"),
                        "time" to Json.obj("created" to 1, "updated" to 1), "permissions" to stored))
                }
            })
        }, clock = { now }, pause = { now += it; onPause() })
        fun save(options: RequestOptions = RequestOptions()): JsonObject =
            adapter.request("PATCH", "/session/ses_1", Json.obj("permission" to autoMode), options).data!!.asJsonObject
    }

    @Test fun `denials are stored after the Auto rules without being reported and refreshed when they change`() {
        val created = Server(listOf("mymcp_*"))
        val session = created.adapter.request("POST", "/session", Json.obj("permission" to autoMode), RequestOptions(directory = "/repo")).data.asObjectOrNull()
        assertEquals(deny("mymcp_*").toJson(), created.stored.last())
        assertEquals(auto.size, session.arr("permission")!!.size())
        assertEquals(auto.size, session.arr("permissions")!!.size())
        assertEquals(listOf("%2Frepo"), created.locations)

        val server = Server(listOf("mymcp_*"))
        server.save(); server.save()
        assertEquals(1, server.writes)
        server.denied = listOf("mymcp_*", "websearch")
        server.save()
        assertEquals(2, server.writes)
        assertEquals(listOf(deny("mymcp_*").toJson(), deny("websearch").toJson()), server.stored.toList().takeLast(2))
        server.denied = emptyList()
        server.save()
        assertEquals(auto.size, server.stored.size())
        assertEquals(setOf("%2Fstored"), server.locations.toSet())
    }

    @Test fun `Auto rules wait for the configured denials and are not saved without them`() {
        for (loading in listOf("plugins", "reload")) {
            val server = Server(listOf("mymcp_*"), loading)
            server.onPause = { if (server.now >= 3000) server.loading = "done" else assertEquals(0, server.writes) }
            server.save()
            assertEquals(deny("mymcp_*").toJson(), server.stored.last())

            val never = Server(listOf("mymcp_*"), loading)
            assertTrue(assertThrows(IllegalStateException::class.java) { never.save() }.message!!.startsWith("Could not read the deny rules"))
            assertEquals(20_000L, never.now)
            assertEquals(0, never.writes)

            val cancelled = Server(listOf("mymcp_*"), loading)
            assertThrows(java.util.concurrent.CancellationException::class.java) {
                cancelled.save(RequestOptions(isCancelled = { cancelled.now > 0 }))
            }
            assertEquals(200L, cancelled.now)
            assertEquals(0, cancelled.writes)
        }
        val unknown = Server(listOf("mymcp_*")).apply { failAgents = true }
        assertTrue(assertThrows(IllegalStateException::class.java) { unknown.save() }.message!!.startsWith("Could not read the deny rules"))
        assertEquals(0, unknown.writes)
    }

    @Test fun `other modes are written without reading agents`() {
        val server = Server(listOf("mymcp_*"))
        val full = SessionPermissionRules.forMode("full").toJson()
        server.adapter.request("PATCH", "/session/ses_1", Json.obj("permission" to full), RequestOptions())
        assertEquals(full.size(), server.stored.size())
        assertTrue(server.locations.isEmpty())
    }

    @Test fun `a blank model never replaces the model of a session`() {
        for ((provider, model) in listOf("" to "", "fixture" to "", "" to "selected")) {
            assertNull(OpenCodeV2Projection.modelRef(Json.obj("providerID" to provider, "modelID" to model, "id" to "other")))
            val calls = mutableListOf<String>()
            OpenCodeV2Adapter({ _, path, _, _ -> calls += path; OpenCodeResponse(Json.obj("data" to Json.obj())) }).request("POST",
                "/session/ses_retry/prompt_async", Json.obj("messageID" to "msg_retry", "model" to Json.obj("providerID" to provider, "modelID" to model),
                    "parts" to listOf(Json.obj("type" to "text", "text" to "Try again"))), RequestOptions())
            assertFalse("/api/session/ses_retry/model" in calls)
            assertTrue("/api/session/ses_retry/prompt" in calls)
        }
        val selected = Json.obj("providerID" to "openai", "id" to "model", "variant" to "high")
        val blank = Json.obj("providerID" to "", "id" to "")
        fun switched(id: String, model: JsonObject, at: Int) = Json.obj("id" to id, "type" to "model-switched", "model" to model, "time" to Json.obj("created" to at))
        val history = OpenCodeV2Adapter({ _, path, _, _ -> OpenCodeResponse(Json.obj("data" to if ("/message" !in path) emptyList<String>() else listOf(
            Json.obj("id" to "msg_user", "type" to "user", "text" to "Run tests", "time" to Json.obj("created" to 3)),
            switched("msg_blank", blank, 2), switched("msg_model", selected, 1)))) })
        fun model() = history.request("GET", "/session/ses_1/message", null, RequestOptions()).data!!.asJsonArray.single().asObjectOrNull().obj("info").obj("model")
        assertEquals("openai" to "model", model().let { it.str("providerID") to it.str("modelID") })
        assertEquals("high", model().str("variant"))
    }
}
