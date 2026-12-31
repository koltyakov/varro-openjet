package varro.server

import com.google.gson.JsonElement
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import varro.host.PermissionRule
import varro.host.SessionPermissionRules
import varro.host.SessionRules
import varro.host.SessionSend
import varro.protocol.*
import java.net.ServerSocket
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

/** Released V1 regressions for sharing retirement, configured reasoning variants and session rules. */
class OpenCodeV1IntegrationTest {
    /** Rules can only be removed from a V1 session through an empty message, which must leave no other trace. */
    private fun verifySessionRules(transport: OpenCodeTransport, events: List<JsonElement>, workspace: Path) {
        val directory = workspace.toString()
        val notices = mutableListOf<String>()
        fun request(method: String, path: String, body: JsonElement? = null, scope: String? = directory) =
            transport.request(method, path, body, RequestOptions(directory = scope)).data
        val rules = SessionRules({ 1 }, notify = { text, _ -> notices += text }, request = ::request)
        val denial = PermissionRule("bash", "rm *", "deny")
        val removed = PermissionRule("bash", "git push *", "deny")
        val agent = listOf(PermissionRule("*", "*", "allow"), PermissionRule("edit", "*", "deny"))
        val id = request("POST", "/session", Json.obj("title" to "Rules")).asObjectOrNull().str("id")!!
        fun session() = request("GET", "/session/$id").asObjectOrNull()!!
        fun stored() = SessionPermissionRules.read(session().get("permission"))
        fun messages() = request("GET", "/session/$id/message").asArrayOrNull()!!.map { it.asObjectOrNull().obj("info").str("id") }
        try {
            request("POST", "/session/$id/message", Json.obj("noReply" to true, "agent" to "plan", "variant" to "high",
                "model" to Json.obj("providerID" to "fixture", "modelID" to "model"), "parts" to listOf(Json.obj("type" to "text", "text" to "Fixture"))))
            val sent = messages()
            assertEquals(1, sent.size)
            for (mode in listOf(null, "auto", "full", "default")) {
                mode?.let { rules.installMode(id, it, agent, directory) }
                assertEquals(listOf(denial, removed), rules.update(id, listOf(denial, removed), agent, directory))
                assertEquals(listOf(denial), rules.update(id, listOf(denial), agent, directory))
                assertEquals("$mode", listOf(denial), stored().filter { it.action == "deny" })
                assertEquals(listOf(denial), rules.own(id, directory))
                val session = session()
                if (mode != null) assertEquals(mode, session.obj("metadata").obj("varro").str("permissionMode"))
                assertFalse(session.obj("metadata").obj("varro")!!.has("permissionRulesReplacement"))
                assertEquals("plan", session.str("agent"))
                assertEquals(listOf("fixture", "model", "high"), session.obj("model").let { listOf(it.str("providerID"), it.str("id"), it.str("variant")) })
                assertEquals(sent, messages())
            }
            // Default installs the agent's rules, which must not follow the chat to another agent.
            rules.installMode(id, "default", agent, directory)
            assertTrue(agent.first() in stored())
            assertFalse(rules.prepareTurn(id, directory, SessionSend(Json.obj("agent" to "build"))))
            assertEquals(listOf(denial), stored().filterNot { it.permission.startsWith("varro-rule-reset") })
            assertEquals(listOf(denial), rules.own(id, directory))
            assertEquals(sent, messages())
            assertTrue(rules.limitV1Approval(id, "bash", listOf("rm *", "rmdir *"), directory))
            assertTrue(notices.single().startsWith("Allowed in this session."))
            assertFalse(rules.limitV1Approval(id, "bash", listOf("git status *"), directory))
            fun updates() = events.mapNotNull(ServerEvents::parse).filter { it.type == "message.updated" }.map { it.properties.obj("info").str("id") }
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (sent.single() !in updates() && System.nanoTime() < deadline) Thread.sleep(50)
            assertEquals(sent.toSet(), updates().toSet())
        } finally { request("DELETE", "/session/$id") }
    }

    /** V1 accepts a prompt for an unknown agent, then reports an error and no turn. The next message must not wait for one. */
    private fun verifyFailedStart(transport: OpenCodeTransport, events: List<JsonElement>, workspace: Path) {
        val directory = workspace.toString()
        fun request(method: String, path: String, body: JsonElement? = null, scope: String? = directory) =
            transport.request(method, path, body, RequestOptions(directory = scope)).data
        val rules = SessionRules({ 1 }, request = ::request)
        val id = request("POST", "/session", Json.obj("title" to "Failed start")).asObjectOrNull().str("id")!!
        try {
            val body = Json.obj("agent" to "varro-missing-agent", "parts" to listOf(Json.obj("type" to "text", "text" to "Fixture")))
            rules.prepareTurn(id, directory, SessionSend(body))
            request("POST", "/session/$id/prompt_async", body)
            rules.installMode(id, "default", listOf(PermissionRule("*", "*", "allow")), directory)
            fun reported(type: String) = events.mapNotNull(ServerEvents::parse).filter { it.type == type && it.properties.str("sessionID") == id }
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60)
            while (reported("session.error").isEmpty() && System.nanoTime() < deadline) Thread.sleep(50)
            rules.turnFailed(id, reported("session.error").first().properties.obj("error"))
            assertTrue(reported("session.status").none { it.properties.obj("status").str("type") == "busy" })
            val started = System.nanoTime()
            val next = Json.obj("agent" to "plan", "model" to Json.obj("providerID" to "fixture", "modelID" to "model"))
            assertFalse(rules.prepareTurn(id, directory, SessionSend(next)))
            assertTrue(System.nanoTime() - started < TimeUnit.SECONDS.toNanos(5))
        } finally { request("DELETE", "/session/$id") }
    }

    @Test fun `released V1 retains cleanup and server-generated reasoning variants`() {
        val binary = System.getenv("VARRO_OPENCODE_V1_TEST_BINARY")?.takeIf { it.isNotBlank() }
        assumeTrue("Set VARRO_OPENCODE_V1_TEST_BINARY to an isolated released V1 executable", binary != null)
        val root = Files.createTempDirectory("varro-v1-compatibility-")
        val workspace = Files.createDirectory(root.resolve("workspace"))
        val environment = System.getenv().filterKeys { it.uppercase() in setOf("PATH", "SYSTEMROOT") }.toMutableMap()
        environment.putAll(mapOf("HOME" to root.toString(), "USERPROFILE" to root.toString(),
            "XDG_CONFIG_HOME" to root.resolve("config").toString(), "XDG_DATA_HOME" to root.resolve("data").toString(),
            "XDG_STATE_HOME" to root.resolve("state").toString(), "XDG_CACHE_HOME" to root.resolve("cache").toString(),
            "APPDATA" to root.resolve("appdata").toString(), "LOCALAPPDATA" to root.resolve("local").toString(),
            "OPENCODE_DB" to root.resolve("fixture.db").toString(), "OPENCODE_DISABLE_DEFAULT_PLUGINS" to "true",
            "OPENCODE_DISABLE_MODELS_FETCH" to "true", "OPENCODE_SERVER_PASSWORD" to "fixture-password"))
        Files.writeString(workspace.resolve("opencode.json"), Json.stringify(Json.obj("model" to "fixture/model", "provider" to Json.obj("fixture" to Json.obj(
            "npm" to "@ai-sdk/openai-compatible", "name" to "Fixture", "options" to Json.obj("baseURL" to "http://127.0.0.1:1/v1", "apiKey" to "fixture-only"),
            "models" to Json.obj("model" to Json.obj("name" to "Fixture", "reasoning" to true,
                "reasoning_options" to listOf(Json.obj("type" to "effort", "values" to listOf("low", "high"))),
                 "limit" to Json.obj("context" to 32000, "output" to 1024))))))))
        val global = Files.createDirectories(root.resolve("config/opencode"))
        Files.writeString(global.resolve("opencode.json"), Json.obj("mcp" to Json.obj("fixture-docs" to Json.obj(
            "type" to "remote", "url" to "http://127.0.0.1:1/mcp", "enabled" to false,
        ))).toString())
        val version = ProcessBuilder(binary!!, "--version").directory(root.toFile()).apply { environment().clear(); environment().putAll(environment) }.start()
        val installed = version.inputStream.bufferedReader().readText().trim()
        assertTrue(version.waitFor(15, TimeUnit.SECONDS)); assertEquals(0, version.exitValue())
        assertEquals(System.getenv("VARRO_OPENCODE_V1_TEST_VERSION") ?: "1.19.3", installed)
        val injected = AskAgentConfig(environment, { workspace.toString() }, root, root)
        val runtimeEnvironment = injected.prepare(enabled = false)
        val port = ServerSocket(0).use { it.localPort }
        val log = root.resolve("server.log")
        fun launch() = ProcessBuilder(binary, "serve", "--hostname", "127.0.0.1", "--port", port.toString())
            .directory(workspace.toFile()).redirectErrorStream(true).redirectOutput(log.toFile()).apply {
                environment().clear(); environment().putAll(environment + runtimeEnvironment)
            }.start()
        var process = launch()
        val events = CopyOnWriteArrayList<JsonElement>()
        var listener: ((JsonElement) -> Unit)? = null
        val transport = OpenCodeTransport({ "http://127.0.0.1:$port" }, { workspace.toString() },
            { ServerStatus.Running("http://127.0.0.1:$port", EventStreamState.HEALTHY) }, { false }, {}, { events.add(it); listener?.invoke(it) },
            { OpenCodeConnection.authorization("fixture-password") }, root.resolve("annotations"))
        try {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(45)
            while (!transport.checkHealth() && process.isAlive && System.nanoTime() < deadline) Thread.sleep(100)
            assertTrue(Files.readString(log), transport.checkHealth()); assertEquals(1, transport.apiVersion)
            assertEquals(installed, transport.readHealthInfo().version)
            assertEquals(true, transport.request("GET", "/config").data.asObjectOrNull()
                .obj("experimental").bool("continue_loop_on_deny"))
            val model = transport.request("GET", "/provider").data.asObjectOrNull().arr("all")!!.mapNotNull { it.asObjectOrNull() }
                .single { it.str("id") == "fixture" }.obj("models").obj("model")
            // The 1.17.0 floor ignores the configured efforts and offers its own.
            if (OpenCodeCli.compareVersions(installed, "1.19.3") >= 0) assertEquals(setOf("low", "high"), model.obj("variants")!!.keySet())
            val defaults = varro.host.McpDefaults(workspace, global, false, refresh = { globalScope ->
                if (globalScope) {
                    // Match OpenJet's safe managed restart instead of V1's stale global cache.
                    process.destroy()
                    assertTrue(process.waitFor(10, TimeUnit.SECONDS))
                    process = launch()
                    val restartDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
                    while (!transport.checkHealth() && process.isAlive && System.nanoTime() < restartDeadline) Thread.sleep(50)
                    assertTrue(Files.readString(log), transport.checkHealth())
                } else transport.request("POST", "/instance/dispose")
            })
            transport.request("POST", "/global/dispose")
            assertEquals(false, defaults.read().obj("effective").bool("fixture-docs"))
            defaults.update(Json.obj("name" to "fixture-docs", "scope" to "project", "enabled" to true))
            assertEquals(true, transport.request("GET", "/config").data.asObjectOrNull().obj("mcp").obj("fixture-docs").bool("enabled"))
            defaults.update(Json.obj("name" to "fixture-docs", "scope" to "project", "enabled" to null))
            assertEquals(false, transport.request("GET", "/config").data.asObjectOrNull().obj("mcp").obj("fixture-docs").bool("enabled"))
            defaults.add(Json.obj("scope" to "project", "json" to """{"mcpServers":{"fixture-import":{"url":"http://127.0.0.1:1/mcp","oauth":false,"disabled":true}}}"""))
            val imported = transport.request("GET", "/config").data.asObjectOrNull().obj("mcp").obj("fixture-import")!!
            assertEquals(false, imported.bool("enabled")); assertFalse(imported.has("disabled")); assertEquals(false, imported.bool("oauth"))
            defaults.add(Json.obj("scope" to "global", "json" to """{"fixture-global":{"url":"http://127.0.0.1:2/mcp","oauth":false,"disabled":true}}"""))
            assertEquals(false, transport.request("GET", "/config").data.asObjectOrNull().obj("mcp").obj("fixture-global").bool("enabled"))
            defaults.update(Json.obj("name" to "fixture-docs", "scope" to "global", "enabled" to true))
            assertEquals(true, transport.request("GET", "/config").data.asObjectOrNull().obj("mcp").obj("fixture-docs").bool("enabled"))
            defaults.update(Json.obj("name" to "fixture-docs", "scope" to "global", "enabled" to false))
            assertEquals(false, transport.request("GET", "/config").data.asObjectOrNull().obj("mcp").obj("fixture-docs").bool("enabled"))
            transport.startEventStream()
            verifySessionRules(transport, events, workspace)
            verifyFailedStart(transport, events, workspace)
            verifyRalphFailure(transport, workspace) { listener = it }
            val metadata = Json.obj("varro" to Json.obj("setup" to Json.obj("kind" to "mcp", "scope" to "project")))
            val session = transport.request("POST", "/session", Json.obj("title" to "Isolated V1 compatibility", "metadata" to metadata)).data.asObjectOrNull()!!
            val id = session.str("id")!!
            try {
                assertEquals(metadata, transport.request("GET", "/session/$id").data.asObjectOrNull().obj("metadata"))
                // Older releases still offer sharing. Never ask them, because that would publish the session.
                if (OpenCodeCli.compareVersions(installed, "1.19.3") >= 0) {
                    try { transport.request("POST", "/session/$id/share", Json.obj()); fail("New shares must be rejected") }
                    catch (expected: OpenCodeRequestException) { assertTrue(expected.message!!.startsWith("500 ")) }
                    val cleaned = transport.request("DELETE", "/session/$id/share").data.asObjectOrNull()
                    assertFalse(cleaned.hasNonNull("share"))
                    assertEquals(session.obj("time").long("created"), cleaned.obj("time").long("created"))
                    // Native V1 bumps updated on cleanup; the webview preserves its displayed activity time.
                    assertTrue(cleaned.obj("time").long("updated")!! >= session.obj("time").long("updated")!!)
                }
                val archivedAt = System.currentTimeMillis()
                transport.request("PATCH", "/session/$id", Json.obj("time" to Json.obj("archived" to archivedAt)))
                val roots = transport.request("GET", "/session?limit=2&roots=true").data!!.asJsonArray
                assertEquals(archivedAt, roots.single { it.asObjectOrNull().str("id") == id }.asObjectOrNull().obj("time").long("archived"))
            } finally { transport.request("DELETE", "/session/$id") }
        } finally {
            transport.dispose(); process.destroy()
            if (!process.waitFor(5, TimeUnit.SECONDS)) { process.destroyForcibly(); process.waitFor(5, TimeUnit.SECONDS) }
            injected.close()
            Files.walk(root).use { paths -> paths.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) }
        }
    }
}
