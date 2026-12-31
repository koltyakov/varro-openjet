package varro.server

import com.google.gson.JsonObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import varro.host.toJson
import varro.protocol.*
import java.net.ServerSocket
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** Opt-in released-binary test. Every server gets a separate HOME, XDG roots and database. */
class OpenCodeV2IntegrationTest {
    @JvmField @Rule val temporary = TemporaryFolder()

    private fun verifySchedules(transport: OpenCodeTransport, workspace: java.nio.file.Path) {
        val path = varro.host.Schedules.PATH
        val session = transport.request("POST", "/session", Json.obj("title" to "Schedule fixture",
            "permission" to listOf(Json.obj("permission" to "shell", "pattern" to "echo openjet-schedule-fixture", "action" to "allow"))),
            RequestOptions(directory = workspace.toString())).data.asObjectOrNull().str("id")!!
        val created = transport.request("POST", path, Json.obj("name" to "OpenJet schedule fixture",
            "sessionID" to session, "trigger" to Json.obj("type" to "every", "every" to "1 day"),
            "action" to Json.obj("type" to "shell", "command" to "echo openjet-schedule-fixture")),
            RequestOptions(unscoped = true)).data.asObjectOrNull().obj("data")!!
        val id = created.str("id")!!
        val executor = java.util.concurrent.ScheduledThreadPoolExecutor(1)
        val service = varro.host.Schedules(transport::request, { true }, { 2 }, { "fixture" }, { false }, executor, {})
        try {
            service.refresh()
            executor.submit {}.get(5, TimeUnit.SECONDS)
            assertTrue(service.state.schedules.any { it.str("id") == id })
            assertEquals(1, service.summary(listOf(workspace.toString())).int("count"))
            val source = service.state.source!!
            service.control(id, "run", source)
            waitFor("Native schedule did not finish its fixture command") {
                val job = transport.request("GET", "$path/$id", options = RequestOptions(unscoped = true)).data.asObjectOrNull().obj("data")
                job.bool("running") != true && job.str("lastOutput").orEmpty().contains("openjet-schedule-fixture")
            }
            service.control(id, "pause", source)
            executor.submit {}.get(5, TimeUnit.SECONDS)
            assertEquals("paused", service.state.schedules.single { it.str("id") == id }.str("status"))
            service.control(id, "resume", source)
            service.control(id, "pause", source)
            service.control(id, "delete", source)
            executor.submit {}.get(5, TimeUnit.SECONDS)
            assertFalse(service.state.schedules.any { it.str("id") == id })
        } finally {
            service.close()
            executor.shutdownNow()
            // Fixture-only cleanup is allowed even if a control assertion failed.
            runCatching { transport.request("DELETE", "$path/$id", options = RequestOptions(unscoped = true)) }
            transport.request("DELETE", "/session/$session", options = RequestOptions(directory = workspace.toString()))
        }
    }

    /** V2 replaces the whole list, which is empty while Default leaves every decision to the agent. */
    private fun verifySessionRules(transport: OpenCodeTransport, workspace: java.nio.file.Path) {
        val directory = workspace.toString()
        val rules = varro.host.SessionRules({ 2 }) { method, path, body, scope ->
            transport.request(method, path, body, RequestOptions(directory = scope)).data
        }
        val denial = varro.host.PermissionRule("bash", "npm run db *", "deny")
        val removed = varro.host.PermissionRule("bash", "git push *", "deny")
        val approval = varro.host.PermissionRule("bash", "npm run *", "allow")
        val id = transport.request("POST", "/session", Json.obj("title" to "Rules"), RequestOptions(directory = directory)).data.asObjectOrNull().str("id")!!
        fun layers() = varro.host.SessionPermissionRules.split(transport.request("GET", "/session/$id", options = RequestOptions(directory = directory)).data.asObjectOrNull()!!)
        try {
            for (mode in listOf("auto", "full", "default")) {
                rules.installMode(id, mode, emptyList(), directory)
                assertEquals(mode.takeIf { it != "default" }, layers().mode)
                assertEquals(listOf(denial, removed), rules.update(id, listOf(denial, removed), emptyList(), directory))
                assertEquals(listOf(denial), rules.update(id, listOf(denial), emptyList(), directory))
                // A broader approval keeps the denial in force behind it.
                assertEquals(listOf(approval, denial), rules.allow(id, "bash", listOf("npm run *"), directory))
                assertEquals(listOf(approval, denial), rules.own(id, directory))
                assertEquals(mode.takeIf { it != "default" }, layers().mode)
                assertTrue(layers().exact)
            }
            assertEquals(emptyList<varro.host.PermissionRule>(), rules.update(id, emptyList(), emptyList(), directory))
            assertEquals(emptyList<varro.host.PermissionRule>(), layers().own)
        } finally { transport.request("DELETE", "/session/$id", options = RequestOptions(directory = directory)) }
    }

    /** Auto rules follow the agent's, so the adapter repeats configured denials behind them. Nothing reports those as the user's. */
    private fun verifyAutoDenials(transport: OpenCodeTransport, root: java.nio.file.Path) {
        val workspace = Files.createDirectories(root.resolve("auto-denials"))
        val file = workspace.resolve("opencode.json")
        val options = RequestOptions(directory = workspace.toString())
        fun rule(action: String, effect: String, resource: String = "*") = Json.obj("action" to action, "resource" to resource, "effect" to effect)
        fun configure(vararg rules: JsonObject) = Files.writeString(file, Json.stringify(Json.obj("permissions" to rules.toList(),
            "agents" to Json.obj("build" to Json.obj("permissions" to listOf(rule("websearch", "deny")))))))
        configure(rule("mymcp_*", "deny"), rule("mymcp_read", "allow"), rule("read", "deny", "~/private/*"))
        val auto = varro.host.SessionPermissionRules.forMode("auto")
        val body = Json.obj("permission" to auto.toJson())
        // The first request of this folder: OpenCode still loads its plugins and agents.
        val created = transport.request("POST", "/session", body, options).data.asObjectOrNull()!!
        val id = created.str("id")!!
        fun stored() = transport.request("GET", "/api/session/$id", options = options).data.asObjectOrNull().obj("data").arr("permissions")!!
        fun decide(action: String) = varro.host.NativePermissionRules.resolveAgent(stored(), action, listOf("*"))
        fun hidden(session: JsonObject) {
            assertFalse(varro.host.SessionPermissionRules.read(session.get("permission")).any { it.permission.contains("mcp_") || it.permission.startsWith("varro_auto") })
            varro.host.SessionPermissionRules.split(session).let { assertEquals("auto", it.mode); assertTrue(it.own.isEmpty()) }
        }
        fun read() = transport.request("GET", "/session/$id", options = options).data.asObjectOrNull()!!
        try {
            hidden(created); hidden(read())
            assertTrue(stored().size() > auto.size)
            assertEquals("deny", decide("mymcp_echo"))
            assertEquals("ask", decide("mymcp_read"))
            assertEquals("ask", decide("othermcp_echo"))
            // Every send saves the rules again, which applies denials that were configured meanwhile.
            configure(rule("mymcp_*", "deny"), rule("othermcp_*", "deny"))
            transport.request("POST", "/instance/dispose", options = options)
            varro.host.SessionRules({ 2 }) { method, path, value, scope ->
                transport.request(method, path, value, RequestOptions(directory = scope)).data
            }.prepareTurn(id, workspace.toString())
            assertEquals("deny", decide("mymcp_read"))
            assertEquals("deny", decide("othermcp_echo"))
            hidden(read())
        } finally { transport.request("DELETE", "/session/$id", options = options) }
    }

    private fun verifyMcpDefaults(root: java.nio.file.Path, transport: OpenCodeTransport) {
        val workspace = Files.createDirectories(root.resolve("mcp-workspace"))
        val globalDirectory = root.resolve("config/opencode")
        val globalFile = globalDirectory.resolve("opencode.json")
        val original = Files.readString(globalFile)
        val config = Json.parse(original).asJsonObject.apply {
            add("mcp", Json.obj("servers" to Json.obj("fixture-docs" to Json.obj(
                "type" to "remote", "url" to "http://127.0.0.1:1/mcp", "disabled" to true,
            ))))
        }
        Files.writeString(globalFile, config.toString())
        fun reload() { transport.request("POST", "/global/dispose", options = RequestOptions(directory = workspace.toString())) }
        val defaults = varro.host.McpDefaults(workspace, globalDirectory, true, refresh = { global ->
            transport.request("POST", if (global) "/global/dispose" else "/instance/dispose", options = RequestOptions(directory = workspace.toString()))
        })
        fun configured() = transport.request("GET", "/config", options = RequestOptions(directory = workspace.toString()))
            .data.asObjectOrNull().obj("mcp").obj("servers").obj("fixture-docs")!!
        try {
            reload()
            assertEquals(true, configured().bool("disabled"))
            assertEquals(false, defaults.read().obj("effective").bool("fixture-docs"))
            defaults.update(Json.obj("name" to "fixture-docs", "scope" to "project", "enabled" to true))
            assertEquals(false, configured().bool("disabled"))
            assertEquals("http://127.0.0.1:1/mcp", configured().str("url"))
            defaults.update(Json.obj("name" to "fixture-docs", "scope" to "project", "enabled" to null))
            assertEquals(true, configured().bool("disabled"))
            assertEquals(Json.obj(), defaults.read().obj("project"))
            defaults.add(Json.obj("scope" to "project", "json" to """{"mcpServers":{"fixture-import":{"url":"http://127.0.0.1:1/mcp","oauth":false,"enabled":false}}}"""))
            val imported = transport.request("GET", "/config", options = RequestOptions(directory = workspace.toString()))
                .data.asObjectOrNull().obj("mcp").obj("servers").obj("fixture-import")!!
            assertEquals(true, imported.bool("disabled")); assertFalse(imported.has("enabled")); assertEquals(false, imported.bool("oauth"))
            defaults.add(Json.obj("scope" to "global", "json" to """{"fixture-other":{"type":"remote","url":"http://127.0.0.1:2/mcp","disabled":true}}"""))
            assertNotNull(transport.request("GET", "/config", options = RequestOptions(directory = workspace.toString()))
                .data.asObjectOrNull().obj("mcp").obj("servers").obj("fixture-other"))
            verifyMcpSignOut(transport, workspace)
        } finally {
            Files.writeString(globalFile, original)
            reload()
        }
    }

    private fun verifyMcpSignOut(transport: OpenCodeTransport, workspace: java.nio.file.Path) {
        val options = RequestOptions(directory = workspace.toString())
        var servers = com.google.gson.JsonArray()
        waitFor("Fixture MCP integrations were not registered") {
            servers = transport.request("GET", "/api/mcp", options = options).data.asObjectOrNull().arr("data")!!
            listOf("fixture-docs", "fixture-other").all { name -> servers.any {
                it.asJsonObject.str("name") == name && it.asJsonObject.text("integrationID") != null
            } }
        }
        val ids = mutableListOf<String>()
        fun create(name: String, token: String): String {
            val integration = servers.map { it.asJsonObject }.single { it.str("name") == name }.str("integrationID")!!
            val id = transport.request("POST", "/api/credential", Json.obj("integrationID" to integration, "activate" to true,
                "value" to Json.obj("type" to "oauth", "methodID" to integration, "access" to token, "refresh" to "unused-fixture-refresh",
                    "expires" to System.currentTimeMillis() + 86_400_000)), options).data.asObjectOrNull().obj("data").str("id")!!
            ids += id
            return id
        }
        try {
            // Disabled loopback MCPs register real integrations but cannot receive these synthetic tokens.
            val first = create("fixture-docs", "fixture-tenant-one")
            val second = create("fixture-docs", "fixture-tenant-two")
            val unrelated = create("fixture-other", "fixture-other-server")
            transport.request("POST", "/mcp/fixture-docs/disconnect", options = options)
            assertEquals(true, transport.request("DELETE", "/mcp/fixture-docs/auth", options = options).data.asObjectOrNull().bool("success"))
            val remaining = transport.request("GET", "/api/credential", options = options).data.asObjectOrNull().arr("data")!!.map { it.asJsonObject.str("id") }
            assertFalse(first in remaining); assertFalse(second in remaining); assertTrue(unrelated in remaining)
            assertEquals("disabled", transport.request("GET", "/mcp", options = options).data.asObjectOrNull().obj("fixture-docs").str("status"))
        } finally {
            val remaining = transport.request("GET", "/api/credential", options = options).data.asObjectOrNull().arr("data")!!.map { it.asJsonObject.str("id") }
            ids.reversed().filter { it in remaining }.forEach { transport.request("DELETE", "/api/credential/$it", options = options) }
        }
    }

    private fun verifySymlinkedWorkspace(root: java.nio.file.Path, workspace: java.nio.file.Path, port: Int,
        password: AtomicReference<String?>, version: String) {
        if (System.getProperty("os.name").startsWith("Windows", true)) return
        val physical = workspace.toRealPath().toString()
        val logical = Files.createSymbolicLink(root.resolve("workspace-alias"), workspace.toRealPath()).toString()
        val events = CopyOnWriteArrayList<com.google.gson.JsonElement>()
        val url = "http://127.0.0.1:$port"
        fun transport(directory: String, managed: Boolean) = OpenCodeTransport({ url }, { directory },
            { ServerStatus.Running(url) }, { false }, {}, events::add,
            { password.get()?.let(OpenCodeConnection::authorization) }, root.resolve("alias-annotations"),
            canAliasWorkspacePaths = { managed })
        val editor = transport(logical, true)
        val terminal = transport(physical, false)
        try {
            assertTrue(editor.checkHealth()); assertTrue(terminal.checkHealth())
            editor.startEventStream()
            waitFor("Aliased event stream did not connect") {
                events.any { it.asObjectOrNull().str("type") == "server.connected" }
            }
            val created = editor.request("POST", "/session", Json.obj("title" to "Symlink fixture")).data.asObjectOrNull()!!
            val id = created.str("id")!!
            try {
                assertEquals(logical, created.str("directory"))
                assertEquals(physical, terminal.request("GET", "/session/$id").data.asObjectOrNull().str("directory"))
                val listed = editor.request("GET", "/session").data!!.asJsonArray
                assertTrue(listed.any { it.asObjectOrNull().str("id") == id && it.asObjectOrNull().str("directory") == logical })
                val native = terminal.request("GET", "/api/session?directory=${java.net.URLEncoder.encode(physical, Charsets.UTF_8)}").data.asObjectOrNull().arr("data")!!
                assertTrue(native.any { it.asObjectOrNull().str("id") == id })
                waitFor("Created session event did not restore the editor path") {
                    events.any { it.asObjectOrNull().obj("properties").obj("info").let { info ->
                        info.str("id") == id && info.str("directory") == logical
                    } }
                }
                // Cleanup's database identity check needs the physical server record, not the UI alias.
                if (OpenCodeCli.compareVersions(version, "2.2.3") >= 0) {
                    val cleanup = varro.host.SessionCleanup(varro.host.UsageArchive(root.resolve("test.db")) { Json.obj() },
                        2, { true }, { method, path, options -> editor.request(method, path, options = options) },
                        { error("This fixture must not stop the server") })
                    assertEquals(physical, cleanup.inventory().sessions.single { it.id == id }.directory)
                    assertEquals(logical, editor.observedSessionDirectories()[id])
                }
            } finally { editor.request("DELETE", "/session/$id") }
        } finally { editor.dispose(); terminal.dispose() }
    }

    @Test(timeout = 180_000) fun `released server supports authenticated lifecycle history and pending input`() {
        val binary = System.getenv("VARRO_OPENCODE_TEST_BINARY")
        assumeTrue("Set VARRO_OPENCODE_TEST_BINARY to a released v2 CLI", !binary.isNullOrBlank())
        val root = temporary.newFolder().toPath()
        val workspace = Files.createDirectory(root.resolve("workspace"))
        val providerRequests = java.util.concurrent.atomic.AtomicInteger()
        val providerInputs = CopyOnWriteArrayList<com.google.gson.JsonObject>()
        val shellCommand = if (System.getProperty("os.name").startsWith("Windows")) "ping -n 30 127.0.0.1 > NUL" else "sleep 30"
        val shellRequested = java.util.concurrent.atomic.AtomicBoolean()
        val oneShotOutput = AtomicReference("OpenJet stream verified.")
        val streamGate = AtomicReference<java.util.concurrent.CountDownLatch?>()
        val provider = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
        val providerExecutor = java.util.concurrent.Executors.newCachedThreadPool { runnable -> Thread(runnable, "fixture-provider").apply { isDaemon = true } }
        provider.executor = providerExecutor
        provider.createContext("/ask-page") { exchange ->
            val bytes = "ASK_PAGE_CONTENT".toByteArray()
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        provider.createContext("/") { exchange ->
            providerRequests.incrementAndGet()
            val input = Json.parse(exchange.requestBody.bufferedReader().readText()).asJsonObject
            providerInputs.add(input)
            if (input.str("model") == "fixture-error") {
                val bytes = Json.stringify(Json.obj("error" to Json.obj("message" to "Fixture child execution failed", "type" to "invalid_request_error"))).toByteArray()
                exchange.responseHeaders.add("Content-Type", "application/json")
                exchange.sendResponseHeaders(400, bytes.size.toLong())
                exchange.responseBody.use { it.write(bytes) }
                return@createContext
            }
            val usage = Json.obj("prompt_tokens" to 10, "completion_tokens" to 3, "total_tokens" to 13)
            val response = if (input.bool("stream") == true) {
                streamGate.get()?.await(20, TimeUnit.SECONDS)
                exchange.responseHeaders.add("Content-Type", "text/event-stream")
                val startShell = input.arr("messages")?.lastOrNull { it.asObjectOrNull().str("role") == "user" }
                    .asObjectOrNull()?.get("content").toString().contains("RUN_BACKGROUND_FIXTURE") &&
                    input.arr("tools")?.any { it.asObjectOrNull().obj("function").str("name") == "shell" } == true &&
                    shellRequested.compareAndSet(false, true)
                val messages = input.arr("messages")?.map { it.asObjectOrNull() }.orEmpty()
                val lastUser = messages.indexOfLast { it.str("role") == "user" }
                val askFetch = messages.getOrNull(lastUser)?.get("content").toString().contains("RUN_ASK_FETCH") &&
                    messages.drop(lastUser + 1).none { it.str("role") == "tool" } &&
                    input.arr("tools")?.any { it.asObjectOrNull().obj("function").str("name") == "execute" } == true
                val delta = if (askFetch) Json.obj("tool_calls" to listOf(Json.obj(
                    "index" to 0, "id" to "call_fixture_execute", "type" to "function",
                    "function" to Json.obj("name" to "execute", "arguments" to Json.stringify(Json.obj(
                        "code" to askFetchScript("http://127.0.0.1:${exchange.localAddress.port}/ask-page")))))))
                else if (startShell) Json.obj("tool_calls" to listOf(Json.obj(
                    "index" to 0, "id" to "call_fixture_shell", "type" to "function",
                    "function" to Json.obj("name" to "shell", "arguments" to Json.stringify(Json.obj(
                        "command" to shellCommand, "background" to true))))))
                else Json.obj("content" to oneShotOutput.get())
                val chunks = listOf(
                    Json.obj("id" to "chatcmpl-fixture", "object" to "chat.completion.chunk", "created" to 1, "model" to "fixture", "choices" to listOf(Json.obj("index" to 0, "delta" to delta, "finish_reason" to null))),
                    Json.obj("id" to "chatcmpl-fixture", "object" to "chat.completion.chunk", "created" to 1, "model" to "fixture", "choices" to listOf(Json.obj("index" to 0, "delta" to Json.obj(), "finish_reason" to if (startShell || askFetch) "tool_calls" else "stop")), "usage" to usage))
                chunks.joinToString("") { "data: $it\n\n" } + "data: [DONE]\n\n"
            } else {
                exchange.responseHeaders.add("Content-Type", "application/json")
                Json.obj("id" to "chatcmpl-fixture", "object" to "chat.completion", "created" to 1, "model" to "fixture", "choices" to listOf(
                    Json.obj("index" to 0, "message" to Json.obj("role" to "assistant", "content" to oneShotOutput.get()), "finish_reason" to "stop")), "usage" to usage).toString()
            }
            val bytes = response.toByteArray()
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        provider.start()
        Files.writeString(workspace.resolve("opencode.json"), Json.stringify(Json.obj("model" to "fixture/fixture", "provider" to Json.obj("fixture" to Json.obj(
            "npm" to "@ai-sdk/openai-compatible", "name" to "Fixture", "options" to Json.obj("baseURL" to "http://127.0.0.1:${provider.address.port}/v1", "apiKey" to "fixture-only"),
             "models" to Json.obj("fixture" to Json.obj("name" to "Fixture", "cost" to Json.obj("input" to 2, "output" to 8), "limit" to Json.obj("context" to 32000, "output" to 1000))))))))
        val environment = System.getenv().filterKeys { it.equals("PATH", true) || it.equals("SystemRoot", true) } + mapOf(
            "HOME" to root.toString(), "USERPROFILE" to root.toString(), "LOCALAPPDATA" to root.resolve("local").toString(),
            "APPDATA" to root.resolve("appdata").toString(), "TMPDIR" to root.toString(), "TEMP" to root.toString(),
            "XDG_CONFIG_HOME" to root.resolve("config").toString(), "XDG_DATA_HOME" to root.resolve("data").toString(),
            "XDG_STATE_HOME" to root.resolve("state").toString(), "XDG_CACHE_HOME" to root.resolve("cache").toString(),
            "OPENCODE_DB" to root.resolve("test.db").toString(), "VARRO_TEST_STATE_ROOT" to root.toString(),
            "OPENCODE_DISABLE_FREE_MODELS" to "true",
        )
        val installedVersion = OpenCodeCli({ binary!! }, { workspace.toString() }, environment).readInstalledVersion()
            ?: error("Could not verify the released fixture CLI version")
        System.getenv("VARRO_OPENCODE_TEST_VERSION")?.let { assertEquals(it, installedVersion) }
        if (OpenCodeCli.compareVersions(installedVersion, "2.0.27") >= 0) {
            // Keep the legacy project config, and exercise stateless generation with a native V2 provider.
            val global = Files.createDirectories(root.resolve("config/opencode"))
            Files.writeString(global.resolve("opencode.json"), Json.stringify(Json.obj(
                "\$schema" to "https://opencode.ai/config.json", "providers" to Json.obj("fixture" to Json.obj(
                    "package" to "@opencode/ai/providers/openai-compatible",
                    "settings" to Json.obj("baseURL" to "http://127.0.0.1:${provider.address.port}/v1", "apiKey" to "fixture-only"),
                    "models" to Json.obj(*listOf("fixture", "fixture-command", "fixture-error").map {
                        it to Json.obj("name" to it, "limit" to Json.obj("context" to 32000, "output" to 1000))
                    }.toTypedArray()),
                )),
            )))
        }
        if (OpenCodeCli.compareVersions(installedVersion, "2.0.29") >= 0) {
            val commands = Files.createDirectories(workspace.resolve(".opencode/commands"))
            Files.writeString(commands.resolve("fixture-audit.md"), "---\ndescription: Audit fixture\nagent: general\nmodel: fixture/fixture-command\nsubagent: true\n---\nAudit \$ARGUMENTS. Do not call tools.\n")
            Files.writeString(commands.resolve("fixture-launch-error.md"), "---\nagent: fixture-agent-does-not-exist\nsubagent: true\n---\nReply.\n")
            Files.writeString(commands.resolve("fixture-child-error.md"), "---\nagent: general\nmodel: fixture/fixture-error\nsubagent: true\n---\nReply.\n")
            // Native policies must not be undone by the older-server custom-model fallback.
            val config = Json.parse(Files.readString(workspace.resolve("opencode.json"))).asJsonObject
            config.add("providers", Json.obj("openai" to Json.obj("models" to Json.obj("policy-fixture" to Json.obj("name" to "Denied fixture")))))
            config.add("policies", Json.array(listOf(Json.obj("action" to "provider.use", "resource" to "openai", "effect" to "deny"))))
            Files.writeString(workspace.resolve("opencode.json"), Json.stringify(config))
        }
        if (OpenCodeCli.compareVersions(installedVersion, "2.4.3") >= 0) {
            val agents = Files.createDirectories(workspace.resolve(".opencode/agents"))
            Files.writeString(agents.resolve("fixture-filename.md"),
                "---\nname: fixture-reviewer\nmode: primary\nrequest:\n  body:\n    icon: binocular\n---\nReview code.\n")
            Files.writeString(agents.resolve("fixture-observer.md"), "---\nmode: subagent\nicon: eye\n---\nObserve code.\n")
        }
        Files.writeString(workspace.resolve("opencode.json"), Json.stringify(Json.parse(Files.readString(workspace.resolve("opencode.json"))).asJsonObject.apply {
            add("agent", Json.obj("varro-ask" to AskAgentConfig.definition()))
        }))
        val port = ServerSocket(0).use { it.localPort }
        val password = AtomicReference<String?>()
        val parser = OpenCodeStartupOutput { password.set(it) }
        val process = ProcessBuilder(binary!!, "serve", "--port", port.toString()).directory(workspace.toFile()).redirectErrorStream(true).apply {
            environment().clear()
            environment().putAll(environment)
        }.start()
        val output = StringBuilder()
        val reader = Thread {
            process.inputStream.reader().use { stream ->
                val buffer = CharArray(4096)
                while (true) {
                    val size = stream.read(buffer)
                    if (size < 0) break
                    synchronized(output) { output.append(parser.write(String(buffer, 0, size))) }
                }
            }
        }.apply { isDaemon = true; start() }
        val events = CopyOnWriteArrayList<com.google.gson.JsonElement>()
        var listener: ((com.google.gson.JsonElement) -> Unit)? = null
        val permissionStore = varro.store.VarroStore()
        fun newTransport() = OpenCodeTransport({ "http://127.0.0.1:$port" }, { workspace.toString() },
            { ServerStatus.Running("http://127.0.0.1:$port", EventStreamState.HEALTHY) }, { false }, {}, { events.add(it); listener?.invoke(it) },
            { password.get()?.let(OpenCodeConnection::authorization) }, root.resolve("annotations"),
            initialSavedPermissions = permissionStore.serverMemoryPermissions,
            persistSavedPermissions = { permissionStore.serverMemoryPermissions = it })
        val transport = newTransport()
        try {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
            while (!transport.checkHealth() && process.isAlive && System.nanoTime() < deadline) Thread.sleep(100)
            assertTrue(synchronized(output) { output.toString() }, transport.checkHealth())
            assertEquals(2, transport.apiVersion)
            val version = transport.readHealthInfo().version ?: error("Released server did not report its version")
            assertEquals(installedVersion, version)
            System.getenv("VARRO_OPENCODE_TEST_VERSION")?.let { assertEquals(it, version) }
            if (OpenCodeCli.compareVersions(version, "2.1.1") >= 0) {
                val capabilities = OpenCodeApiCapabilities.read(transport.request("GET", "/openapi.json").data)
                assertTrue(capabilities.sessionArchiving)
                assertTrue(capabilities.savedPermissionEditing)
            }
            assertNotNull(password.get())
            verifySessionRules(transport, workspace)
            verifyAutoDenials(transport, root)
            if (OpenCodeCli.compareVersions(version, "2.4.5") >= 0) verifySchedules(transport, workspace)
            if (OpenCodeCli.compareVersions(version, "2.0.27") >= 0) verifyMcpDefaults(root, transport)
            verifySymlinkedWorkspace(root, workspace, port, password, version)
            if (OpenCodeCli.compareVersions(version, "2.2.6") >= 0) verifyPermissionScopes(root, transport)
            if (OpenCodeCli.compareVersions(version, "2.1.2") >= 0) verifyFreeModelExclusions(transport, root)
            if (OpenCodeCli.compareVersions(version, "2.0.27") >= 0) verifyGlobalProviderReload(root, transport)
            if (OpenCodeCli.compareVersions(version, "2.2.0") >= 0) {
                val requestsBefore = providerRequests.get()
                val native = varro.host.NativeDecisions({ transport.apiVersion }, { "" }, transport::request)
                val nativeStatus = native.status()
                assertEquals(nativeStatus.toString(), true, nativeStatus.bool("supported"))
                assertNotNull(nativeStatus.arr("models")); assertTrue(nativeStatus.get("model").isJsonNull)
                val limits = transport.request("GET", "/api/experimental/usage/limits", options =
                    RequestOptions(directory = workspace.toString(), maxResponseBytes = 1024 * 1024)).data.asObjectOrNull()!!
                assertTrue(limits.get("data").isJsonNull)
                assertEquals(workspace.toString(), limits.obj("location").str("directory"))
                val nonChat = Files.createDirectory(root.resolve("non-chat-models"))
                Files.writeString(nonChat.resolve("opencode.json"), Json.stringify(Json.obj("providers" to Json.obj("non-chat-fixture" to Json.obj(
                    "package" to "@opencode/ai/providers/openai-compatible",
                    "settings" to Json.obj("baseURL" to "http://127.0.0.1:1/v1", "apiKey" to "fixture-only"),
                    "models" to Json.obj("picture" to Json.obj("type" to "image"), "reviewer" to Json.obj("type" to "decision")),
                )))))
                for (route in listOf("/provider", "/config/providers")) {
                    val catalog = transport.request("GET", route, options = RequestOptions(directory = nonChat.toString())).data.asObjectOrNull()
                    val providers = catalog.arr(if (route == "/provider") "all" else "providers")!!
                    val provider = providers.map { it.asJsonObject }.firstOrNull { it.str("id") == "non-chat-fixture" }
                    assertTrue(provider.obj("models")?.size() in listOf(null, 0))
                }
                assertEquals(requestsBefore, providerRequests.get())
            }
            if (OpenCodeCli.compareVersions(version, "2.0.29") >= 0) {
                val config = transport.request("GET", "/config").data.asObjectOrNull()
                assertTrue(config.arr("policies")!!.any { it.asObjectOrNull().str("resource") == "openai" })
                val providers = transport.request("GET", "/provider").data.asObjectOrNull()
                assertFalse(providers.arr("all")!!.any { it.asObjectOrNull().str("id") == "openai" })
                assertFalse(providers.arr("connected")!!.strings().contains("openai"))
                assertFalse(transport.request("GET", "/config/providers").data.asObjectOrNull().arr("providers")!!.any { it.asObjectOrNull().str("id") == "openai" })
            }
            val beforeGeneration = transport.request("GET", "/session").data
            val generationCalls = mutableListOf<String>()
            val oneShot = varro.host.OneShotGeneration { method, path, body, options ->
                generationCalls += "$method $path"
                try { transport.request(method, path, body, options) }
                catch (failure: OpenCodeRequestException) { generationCalls += failure.message.orEmpty(); throw failure }
            }
            val generated = oneShot.generate(2, "Return a short summary",
                Json.obj("providerID" to "fixture", "modelID" to "fixture"), RequestOptions(directory = workspace.toString()),
                retryDirectory = root.resolve("config/opencode").toString().takeIf { OpenCodeCli.compareVersions(version, "2.0.27") >= 0 },
                isCurrent = { transport.apiVersion == 2 })
            if (OpenCodeCli.compareVersions(version, "2.0.27") >= 0) {
                assertEquals("One-shot requests: $generationCalls", "OpenJet stream verified.", generated)
                assertEquals(1, providerRequests.get())
                assertNull(oneShot.generate(2, "Must not reach the provider", Json.obj("providerID" to "fixture", "modelID" to "missing"),
                    RequestOptions(directory = workspace.toString())))
                assertEquals(1, providerRequests.get())
                if (OpenCodeCli.compareVersions(version, "2.2.0") >= 0) {
                    assertTrue(generationCalls.contains("POST /api/experimental/generate/text"))
                    assertTrue(generationCalls.contains("404 Model not found: fixture/missing"))
                }
            } else {
                assertNull(generated)
                assertEquals(0, providerRequests.get())
            }
            assertEquals(beforeGeneration, transport.request("GET", "/session").data)
            for (name in listOf("日本語 🚀", "literal%2Fdirectory")) {
                val directory = Files.createDirectory(workspace.resolve(name)).toString()
                assertEquals(directory, transport.request("GET", "/path", options = RequestOptions(directory = directory)).data.asObjectOrNull().str("directory"))
            }
            assertTrue(transport.request("GET", "/session/status").data!!.isJsonObject)
            transport.startEventStream()
            val session = transport.request("POST", "/session", Json.obj("title" to "OpenJet isolated test")).data.asObjectOrNull()!!
            val id = session.str("id")!!
            assertEquals(workspace.toString(), session.str("directory"))
            assertEquals("2", session.str("version"))
            assertFalse(session.bool("sharingSupported")!!)
            val historyBeforeStop = transport.request("GET", "/session/$id/message").data
            val inboxBeforeStop = transport.request("GET", "/api/session/$id/inbox").data
            val callsBeforeStop = providerRequests.get()
            if (OpenCodeCli.compareVersions(version, "2.3.2") >= 0) {
                assertTrue(transport.request("GET", "/session/$id/goal", options = RequestOptions(directory = workspace.toString())).data!!.isJsonNull)
                assertEquals(historyBeforeStop, transport.request("GET", "/session/$id/message").data)
                assertEquals(inboxBeforeStop, transport.request("GET", "/api/session/$id/inbox").data)
                assertEquals(callsBeforeStop, providerRequests.get())
            }
            val shell = transport.request("POST", "/api/shell", Json.obj(
                "command" to shellCommand,
                "cwd" to workspace.toString(), "metadata" to Json.obj("sessionID" to id),
            )).data.asObjectOrNull().obj("data")!!
            val shellID = shell.str("id")!!
            val processOptions = RequestOptions(directory = workspace.toString())
            try {
                assertEquals("running", shell.str("status"))
                if (!System.getProperty("os.name").startsWith("Windows") && OpenCodeCli.compareVersions(version, "2.4.6") >= 0) {
                    val pid = requireNotNull(shell.long("pid"))
                    val samples = sampleBackgroundTree(pid, transport.readHealthInfo().pid)
                    assertTrue("Expected the fixture shell under the released server PID", samples?.any { it.pid == pid } == true)
                    assertNull(sampleBackgroundTree(pid, pid))
                }
                assertTrue(transport.request("GET", "/session/$id/background-process", options = processOptions).data.asArrayOrNull()!!.any {
                    it.asObjectOrNull().str("id") == shellID
                })
                if (OpenCodeCli.compareVersions(version, "2.2.6") >= 0) {
                    val jobs = transport.request("GET", "/api/experimental/job").data.asObjectOrNull().arr("data")!!
                    // A session-tagged shell created through the management API is not a native background job.
                    assertFalse(jobs.any { it.asObjectOrNull().str("shellID") == shellID })
                    assertFalse(transport.request("GET", "/session/status", options = processOptions).data.asObjectOrNull()!!.has(id))
                }
                assertEquals(true, transport.request("DELETE", "/session/$id/background-process/$shellID", options = processOptions).data!!.asBoolean)
                assertFalse(transport.request("GET", "/session/$id/background-process", options = processOptions).data.asArrayOrNull()!!.any {
                    it.asObjectOrNull().str("id") == shellID
                })
                assertEquals(historyBeforeStop, transport.request("GET", "/session/$id/message").data)
                assertEquals(inboxBeforeStop, transport.request("GET", "/api/session/$id/inbox").data)
                assertEquals(callsBeforeStop, providerRequests.get())
            } finally {
                transport.request("DELETE", "/api/shell/$shellID")
            }
            val agents = transport.request("GET", "/agent").data!!.asJsonArray.map { it.asJsonObject }
            if (OpenCodeCli.compareVersions(version, "2.4.3") >= 0) {
                assertFalse(agents.any { it.str("name") == "fixture-filename" })
                for ((name, mode, icon) in listOf(Triple("fixture-reviewer", "primary", "binocular"), Triple("fixture-observer", "subagent", "eye"))) {
                    val agent = agents.single { it.str("name") == name }
                    assertEquals(mode, agent.str("mode"))
                    assertEquals(icon, agent.obj("options").str("icon"))
                }
            }
            assertTrue(transport.request("GET", "/provider").data.asObjectOrNull().arr("all") != null)
            val fixture = transport.request("GET", "/config/providers").data.asObjectOrNull().arr("providers")!!.map { it.asJsonObject }.first { it.str("id") == "fixture" }.obj("models").obj("fixture")
            assertEquals(2.0, fixture.obj("cost").num("input"))
            assertEquals(8.0, fixture.obj("cost").num("output"))
            assertEquals(32000, fixture.obj("limit").int("context"))
            transport.request("PATCH", "/session/$id", Json.obj("title" to "Renamed", "permission" to listOf(Json.obj("permission" to "bash", "pattern" to "*", "action" to "ask"))))
            assertEquals("Renamed", transport.request("GET", "/session/$id").data.asObjectOrNull().str("title"))
            verifyArchive(transport, root, events, id)
            verifyRalphFailure(transport, workspace) { listener = it }
            transport.request("POST", "/session/$id/prompt_async", Json.obj("noReply" to true, "parts" to listOf(Json.obj("type" to "text", "text" to "Pending input only; no provider request"))))
            val messages = transport.request("GET", "/session/$id/message?limit=10", options = RequestOptions(captureNextCursor = true)).data!!.asJsonArray
            assertTrue(messages.any { it.asObjectOrNull().arr("parts")?.any { it.asObjectOrNull().str("text") == "Pending input only; no provider request" } == true })
            assertTrue(messages.any { it.asObjectOrNull().obj("info").str("pendingDelivery") == "steer" })
            val pendingUsage = transport.request("GET", "/session/$id/followup-usage").data.asObjectOrNull()!!
            assertEquals(true, pendingUsage.bool("supported"))
            assertEquals(true, pendingUsage.bool("complete"))
            assertTrue(pendingUsage.arr("intervals")!!.isEmpty)
            assertEquals(1, pendingUsage.arr("pendingPromptIDs")!!.size())
            assertEquals(messages, transport.request("GET", "/session/$id/message?limit=10").data)
            val eventDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (events.none { it.asObjectOrNull().str("type") == "session.next.prompt.admitted" } && System.nanoTime() < eventDeadline) Thread.sleep(20)
            assertTrue(events.any { it.asObjectOrNull().str("type") == "session.next.prompt.admitted" })
            val answer = transport.request("POST", "/session/$id/message", Json.obj("model" to Json.obj("providerID" to "fixture", "modelID" to "fixture"),
                "agent" to "build", "followupTitle" to "Verify fixture",
                "parts" to listOf(Json.obj("type" to "text", "text" to "Reply using the fixture provider"),
                    Json.obj("type" to "file", "mime" to "text/plain", "filename" to "annotation-1234abcd.txt",
                        "url" to "data:text/plain;charset=utf-8,Fixture%20annotation%20text")))).data.asObjectOrNull()
            assertTrue(answer.arr("parts")!!.any { it.asObjectOrNull().str("text") == "OpenJet stream verified." })
            val completedHistory = transport.request("GET", "/session/$id/message").data!!.asJsonArray
            if (OpenCodeCli.compareVersions(version, "2.4.4") >= 0) {
                val local = varro.host.LocalStepFiles.read(root.resolve("test.db"), id, 2, { false }, {})
                val record = requireNotNull(local) { "Released step history did not use the local database reader" }.first()
                assertTrue(record.steps.isNotEmpty())
                assertEquals(workspace.toRealPath(), java.nio.file.Path.of(record.steps.last().location!!.directory).toRealPath())
            }
            val sourceUserID = completedHistory.map { it.asJsonObject }.single { it.obj("info").str("id") == answer.obj("info").str("id") }.obj("info").str("parentID")!!
            assertEquals("Verify fixture", transport.request("GET", "/session/$id/message/$sourceUserID").data.asObjectOrNull().obj("info").str("followupTitle"))
            val nativePrompt = transport.request("GET", "/api/session/$id/message/$sourceUserID").data.asObjectOrNull().obj("data")!!
            assertTrue(nativePrompt.str("text")!!.contains("<attached-text name=\"annotation-1234abcd.txt\""))
            assertTrue(nativePrompt.arr("files")?.isEmpty != false)
            val restoredAttachment = transport.request("GET", "/session/$id/message/$sourceUserID").data.asObjectOrNull().arr("parts")!!
                .single { it.asObjectOrNull().str("filename") == "annotation-1234abcd.txt" }.asJsonObject
            assertEquals("Fixture annotation text", varro.host.TextAttachments.decode(restoredAttachment.str("url")!!))
            val callsBeforeUsage = providerRequests.get()
            if (OpenCodeCli.compareVersions(version, "2.5.1") >= 0) {
                val snapshot = varro.host.ContextInspection.snapshot(
                    transport.request("GET", "/session/$id/context-usage").data!!.asJsonObject, id)
                assertTrue(snapshot.estimatedTotal > 0)
                val index = varro.host.ContextInspection.index(
                    transport.request("GET", "/session/$id/context-raw").data!!.asJsonObject, id, snapshot.throughSeq)
                assertTrue(index.parts.isNotEmpty())
                assertNull(index.preview)
                val part = index.parts.first { it.identity != null }
                val preview = varro.host.ContextInspection.index(
                    transport.request("GET", "/session/$id/context-raw?includePrompt=true").data!!.asJsonObject,
                    id, index.throughSeq, part)
                assertFalse(preview.preview.isNullOrBlank())
            }
            val usage = transport.request("GET", "/session/$id/followup-usage").data.asObjectOrNull()!!
            assertEquals(true, usage.bool("complete"))
            val interval = usage.arr("intervals")!!.single().asJsonObject
            assertTrue(sourceUserID in interval.arr("promptIDs")!!.map { it.asString })
            assertEquals(1, interval.obj("usage").int("steps"))
            assertTrue(usage.arr("pendingPromptIDs")!!.isEmpty)
            assertEquals(callsBeforeUsage, providerRequests.get())
            assertEquals(completedHistory, transport.request("GET", "/session/$id/message").data)
            if (OpenCodeCli.compareVersions(version, "2.0.27") >= 0) {
                val historyBefore = transport.request("GET", "/session/$id/message").data
                val followupSource = Json.obj("assistantMessageId" to answer.obj("info").str("id"), "userMessageId" to sourceUserID,
                    "userPrompt" to "Reply using the fixture provider", "answer" to "OpenJet stream verified.")
                val expectedFollowups = Json.obj("summary" to "The fixture response is complete. A regression test can preserve it.",
                    "actions" to listOf(Json.obj("title" to "Add fixture test", "prompt" to "Add a focused fixture regression test.")))
                oneShotOutput.set(expectedFollowups.toString())
                val beforeCalls = providerRequests.get()
                val followupCache = varro.host.FollowupCache(root.resolve("followups/cache.json"))
                val followupCalls = CopyOnWriteArrayList<String>()
                try {
                    varro.host.FollowupService({ transport.apiVersion }, { method, path, body, options ->
                        // Diagnostics contain only this isolated deterministic fixture's data.
                        val response = transport.request(method, path, body, options)
                        followupCalls += "$method $path -> ${if (path == "/openapi.json") "specification" else response.data}"
                        response
                    }, followupCache).use { service ->
                        val selectedModel = Json.obj("providerID" to "fixture", "modelID" to "fixture")
                        val suggested = service.suggest(id, followupSource, selectedModel, workspace.toString(), true)
                        assertEquals("Follow-up fixture requests: ${followupCalls.joinToString("\n")}", expectedFollowups, suggested)
                        assertEquals(expectedFollowups, service.suggest(id, followupSource, selectedModel, workspace.toString()))
                        service.dismiss(id, followupSource, workspace.toString())
                        service.invalidate()
                        assertEquals(varro.protocol.Followups.empty(), service.suggest(id, followupSource, selectedModel, workspace.toString(), true))
                    }
                    assertEquals(beforeCalls + 1, providerRequests.get())
                    assertEquals(historyBefore, transport.request("GET", "/session/$id/message").data)
                } finally { oneShotOutput.set("OpenJet stream verified.") }
            }
            // The HTTP response can finish before the independent SSE reader delivers the delta.
            waitFor("Text delta for $id was not delivered over SSE") {
                events.any { it.asObjectOrNull().str("type") == "session.next.text.delta" && it.asObjectOrNull().obj("properties").str("sessionID") == id }
            }
            if (OpenCodeCli.compareVersions(version, "2.3.0") >= 0) {
                waitFor("First-token cursor for $id was not delivered over SSE") {
                    events.any { ServerEvents.parse(it)?.let { event ->
                        event.sequenceOnly && event.seq != null && event.properties.str("sessionID") == id
                    } == true }
                }
                assertFalse(events.any { it.asObjectOrNull().str("type") == "session.next.step.first-token" })
            }
            if (OpenCodeCli.compareVersions(version, "2.0.29") >= 0) {
                verifySideQuestions(transport, workspace.toString(), providerRequests, streamGate, version, root)
                verifyDelegatedCommands(transport, providerInputs)
            }
            for (samplingDelay in listOf(0L, 75L, 250L)) {
                val steeringSession = transport.request("POST", "/session", Json.obj("title" to "Isolated steering resume fixture")).data.asObjectOrNull().str("id")!!
                val gate = java.util.concurrent.CountDownLatch(1)
                streamGate.set(gate)
                val requestCount = providerRequests.get()
                try {
                    transport.request("POST", "/session/$steeringSession/prompt_async", Json.obj("model" to Json.obj("providerID" to "fixture", "modelID" to "fixture"),
                        "parts" to listOf(Json.obj("type" to "text", "text" to "Wait for cancellation."))))
                    waitFor { providerRequests.get() > requestCount }
                    transport.request("POST", "/session/$steeringSession/prompt_async", Json.obj("messageID" to "msg_pending_steer", "delivery" to "steer",
                        "parts" to listOf(Json.obj("type" to "text", "text" to "Keep this steering pending."))))
                    transport.request("POST", "/session/$steeringSession/abort")
                    waitFor {
                        transport.request("GET", "/session/$steeringSession/message").data!!.asJsonArray.any {
                            it.asObjectOrNull().obj("info").obj("error").str("name") in listOf("aborted", "MessageAbortedError")
                        }
                    }
                    gate.countDown()
                    streamGate.set(null)
                    transport.request("POST", "/api/session/$steeringSession/prompt", Json.obj("id" to "msg_still_queued", "text" to "Leave this queued prompt parked.",
                        "delivery" to "queue", "resume" to false))
                    val separateResume = OpenCodeCli.compareVersions(version, "2.6.5") < 0
                    if (!separateResume) {
                        val refused = assertThrows(IllegalStateException::class.java) {
                            transport.request("POST", "/session/$steeringSession/resume-steering")
                        }
                        assertTrue(refused.message!!.startsWith("Cannot resume steering separately"))
                        Thread.sleep(samplingDelay)
                        val inbox = "/api/session/$steeringSession/inbox"
                        val pending = transport.request("GET", inbox).data.asObjectOrNull().arr("data")!!
                            .associate { it.asJsonObject.str("id") to it.asJsonObject.str("delivery") }
                        assertEquals("steer", pending["msg_pending_steer"])
                        assertEquals("queue", pending["msg_still_queued"])
                        // Simulate the user clearing the conflicting prompt in OpenCode before retrying.
                        transport.request("DELETE", "$inbox/msg_still_queued")
                    }
                    assertTrue(transport.request("POST", "/session/$steeringSession/resume-steering").data!!.asBoolean)
                    waitFor {
                        val status = transport.request("GET", "/session/status").data.asObjectOrNull().obj(steeringSession)
                        val history = transport.request("GET", "/session/$steeringSession/message").data!!.asJsonArray
                        (status == null || status.str("type") == "idle") && history.any {
                            it.asObjectOrNull().arr("parts")?.any { part -> part.asObjectOrNull().str("text") == "OpenJet stream verified." } == true
                        }
                    }
                    Thread.sleep(samplingDelay)
                    val history = transport.request("GET", "/session/$steeringSession/message").data!!.asJsonArray.map { it.asJsonObject }
                    assertNull(history.single { it.obj("info").str("id") == "msg_pending_steer" }.obj("info").str("pendingDelivery"))
                    assertEquals(2, history.count { it.obj("info").str("role") == "user" && it.obj("info").str("pendingDelivery") == null })
                    val queued = history.singleOrNull { it.obj("info").str("id") == "msg_still_queued" }
                    if (separateResume) assertEquals("queue", queued?.obj("info").str("pendingDelivery")) else assertNull(queued)
                } finally {
                    gate.countDown()
                    streamGate.set(null)
                    transport.request("POST", "/session/$steeringSession/abort")
                    transport.request("DELETE", "/session/$steeringSession")
                }
            }
            val reopened = transport.request("GET", "/session/$id/message?limit=20").data!!.asJsonArray
            assertTrue(reopened.any { it.asObjectOrNull().obj("info").str("id") == answer.obj("info").str("id") })
            val helper = transport.request("POST", "/session/$id/message", Json.obj("system" to "Generate a short summary", "parts" to listOf(Json.obj("type" to "text", "text" to "Summarize")))).data.asObjectOrNull()
            assertEquals("OpenJet stream verified.", helper.arr("parts")!![0].asJsonObject.str("text"))
            transport.request("POST", "/session/$id/abort", Json.obj())
            val pausedMessage = transport.request("GET", "/session/$id/message?limit=1").data!!.asJsonArray.last().asJsonObject.obj("info").str("id")!!
            val pauseMetadata = Json.obj("varro" to Json.obj("pauses" to listOf(Json.obj("messageId" to pausedMessage, "pausedAt" to System.currentTimeMillis()))))
            transport.request("PATCH", "/session/$id", Json.obj("metadata" to pauseMetadata))
            assertEquals(pauseMetadata, transport.request("GET", "/session/$id").data.asObjectOrNull().obj("metadata"))
            val waiting = java.util.concurrent.CompletableFuture.supplyAsync {
                transport.request("POST", "/api/session/$id/permission", Json.obj("action" to "shell", "resources" to listOf("fixture permission only"), "save" to listOf("fixture permission only"), "metadata" to Json.obj()))
            }
            var permission: com.google.gson.JsonObject? = null
            val permissionDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (permission == null && System.nanoTime() < permissionDeadline) {
                permission = transport.request("GET", "/permission").data!!.asJsonArray.mapNotNull { it.asObjectOrNull() }.firstOrNull { it.str("sessionID") == id }
                if (permission == null) Thread.sleep(20)
            }
            assertEquals("bash", permission.str("permission"))
            transport.request("POST", "/permission/${permission.str("id")}/reply", Json.obj("reply" to "always"))
            waiting.get(5, TimeUnit.SECONDS)
            assertEquals(0, transport.request("GET", "/permission").data!!.asJsonArray.size())
            verifySavedPermission(transport, id, ::newTransport)
            val form = transport.request("POST", "/api/session/$id/form", Json.obj("title" to "Fixture question", "fields" to listOf(Json.obj("key" to "choice", "type" to "string", "title" to "Choose",
                "options" to listOf(Json.obj("value" to "accepted", "label" to "Accept")))))).data.asObjectOrNull().obj("data")!!
            val pendingForm = transport.request("GET", "/question").data!!.asJsonArray.single().asJsonObject
            assertEquals("native-form", pendingForm.str("kind"))
            assertEquals("accepted", pendingForm.obj("form").arr("fields")!!.single().asJsonObject.arr("options")!!.single().asJsonObject.str("value"))
            try {
                transport.request("POST", "/question/${form.str("id")}/reply", Json.obj("answers" to listOf(listOf("Accept"))))
                fail("Legacy positional answers must not acknowledge a native form")
            } catch (expected: IllegalArgumentException) { assertTrue(expected.message!!.contains("keyed, typed")) }
            assertEquals(1, transport.request("GET", "/question").data!!.asJsonArray.size())
            transport.request("POST", "/question/${form.str("id")}/reply", Json.obj("kind" to "native-form", "sessionID" to id, "answer" to Json.obj("choice" to "accepted")))
            assertEquals(0, transport.request("GET", "/question").data!!.asJsonArray.size())
            val fork = transport.request("POST", "/session/$id/fork", Json.obj()).data.asObjectOrNull().str("id")!!
            if (OpenCodeCli.compareVersions(version, "2.4.1") >= 0) {
                fun inbox() = transport.request("GET", "/api/session/$fork/inbox").data.asObjectOrNull().arr("data")!!
                val notice = inbox().single().asJsonObject
                assertEquals("msg_fork_notice_$fork", notice.str("id"))
                val history = transport.request("GET", "/session/$fork/message").data!!.asJsonArray
                val user = history.first { it.asJsonObject.obj("info").str("role") == "user" }.asJsonObject.obj("info")
                val beforeRedo = providerRequests.get()
                transport.request("POST", "/session/$fork/revert", Json.obj("messageID" to user.str("id")))
                val restored = transport.request("POST", "/session/$fork/unrevert", Json.obj()).data.asObjectOrNull()
                assertFalse(restored.hasNonNull("revert"))
                transport.request("POST", "/api/experimental/session/$fork/wait", Json.obj())
                assertEquals(beforeRedo, providerRequests.get())
                assertEquals(notice.str("id"), inbox().single().asJsonObject.str("id"))
                assertEquals(history.map { it.asJsonObject.obj("info").str("id") },
                    transport.request("GET", "/session/$fork/message").data!!.asJsonArray.map { it.asJsonObject.obj("info").str("id") })
            }
            val tail = transport.request("GET", "/session/$fork/message").data!!.asJsonArray.last().asJsonObject.obj("info").str("id")!!
            transport.request("DELETE", "/session/$fork/message/$tail")
            transport.request("DELETE", "/session/$fork")
            val legacyPath = root.resolve("legacy.db")
            Class.forName("org.sqlite.JDBC")
            java.sql.DriverManager.getConnection("jdbc:sqlite:$legacyPath").use { database -> database.createStatement().use { sql ->
                sql.execute("CREATE TABLE session(id TEXT,title TEXT,directory TEXT,parent_id TEXT,time_created INTEGER,time_updated INTEGER)")
                sql.execute("CREATE TABLE message(id TEXT,session_id TEXT,time_created INTEGER,data TEXT)")
                sql.execute("CREATE TABLE part(id TEXT,message_id TEXT,session_id TEXT,time_created INTEGER,data TEXT)")
                database.prepareStatement("INSERT INTO session VALUES('ses_legacy','Original',?,NULL,1,2)").use { it.setString(1, workspace.toString()); it.executeUpdate() }
                sql.execute("INSERT INTO message VALUES('msg_original','ses_legacy',1,'{\"role\":\"user\",\"time\":{\"created\":1}}')")
                sql.execute("INSERT INTO part VALUES('part_original','msg_original','ses_legacy',1,'{\"type\":\"text\",\"text\":\"Legacy fixture prompt\"}')")
            } }
            val original = Files.readAllBytes(legacyPath)
            val importer = varro.host.LegacySessionImport(legacyPath) { method, path, body -> transport.request(method, path, body).data }
            val imported = importer.importCopy(importer.list(workspace.toString()).single())
            val importedMessages = transport.request("GET", "/session/$imported/message").data!!.asJsonArray
            assertEquals("Legacy fixture prompt", importedMessages[0].asJsonObject.arr("parts")!![0].asJsonObject.str("text"))
            assertArrayEquals(original, Files.readAllBytes(legacyPath))
            transport.request("DELETE", "/session/$imported")
            if (OpenCodeCli.compareVersions(version, "2.2.3") >= 0) {
                val usage = varro.host.UsageArchive(root.resolve("test.db")) { Json.obj() }
                val cleanup = varro.host.SessionCleanup(usage, 2, { true },
                    { method, path, options -> transport.request(method, path, options = options) },
                    { error("The fixture has no dormant V1 history to maintain offline") })
                cleanup.locked {
                    val inventory = cleanup.inventory()
                    assertTrue(inventory.legacy.isEmpty())
                    assertTrue(inventory.sessions.any { it.id == id })
                    val target = inventory.sessions.single { it.id == id }
                    val tree = varro.host.SessionCleanup.tree(target, inventory.sessions.associateBy { it.id })
                    val result = cleanup.run(varro.host.SessionCleanup.Inventory(tree, emptyList()), System.currentTimeMillis() + 1000, true)
                    assertEquals(tree.size, result.deleted)
                    assertFalse(result.cancelled)
                    assertTrue(Files.exists(usage.archivePath))
                    assertTrue(Files.exists(usage.transcriptPath))
                    assertTrue(varro.host.UsageCsv.read(root.resolve("test.db"), readAnnotations = { Json.obj() }).rows > 0)
                }
            } else transport.request("DELETE", "/session/$id")
            assertFalse(transport.request("GET", "/session").data!!.asJsonArray.any { it.asObjectOrNull().str("id") == id })
            if (OpenCodeCli.compareVersions(version, "2.5.1") >= 0) verifyProcessStop(transport, workspace, providerInputs, shellCommand)
            if (OpenCodeCli.compareVersions(version, "2.0.32") >= 0) verifyAttachedQuotaCredentials(transport, root)
            if (OpenCodeCli.compareVersions(version, "2.0.32") >= 0) verifyReauthentication(transport)
            if (OpenCodeCli.compareVersions(version, "2.3.0") >= 0) verifyTransferredWorktree(transport, root)
            if (OpenCodeCli.compareVersions(version, "2.4.3") >= 0) verifyPrimaryModelRouting(transport, root, providerInputs)
            verifyAskAgent(transport, workspace, providerInputs, version)
            verifySideThreadExpiry(transport, version)
            verifyLargeUsage(transport)
        } finally {
            streamGate.getAndSet(null)?.countDown()
            transport.dispose()
            process.destroy()
            if (!process.waitFor(5, TimeUnit.SECONDS)) {
                process.destroyForcibly()
                assertTrue("Isolated OpenCode fixture did not stop", process.waitFor(5, TimeUnit.SECONDS))
            }
            reader.join(1000)
            provider.stop(0)
            providerExecutor.shutdownNow()
        }
    }

    private fun verifyProcessStop(transport: OpenCodeTransport, workspace: java.nio.file.Path,
        requests: List<com.google.gson.JsonObject>, command: String) {
        val options = RequestOptions(directory = workspace.toString())
        val session = transport.request("POST", "/session", Json.obj("title" to "Process stop fixture",
            "permission" to listOf(Json.obj("permission" to "shell", "pattern" to command, "action" to "allow"))), options)
        val id = requireNotNull(session.data.asObjectOrNull().text("id"))
        val path = "/session/$id/background-process"
        fun runningShell() = transport.request("GET", path, options = options).data.asArrayOrNull()!!
            .firstOrNull { it.asObjectOrNull().str("status") == "running" }.asObjectOrNull().text("id")
        try {
            transport.request("POST", "/session/$id/prompt_async", Json.obj(
                "model" to Json.obj("providerID" to "fixture", "modelID" to "fixture"),
                "parts" to listOf(Json.obj("type" to "text", "text" to "RUN_BACKGROUND_FIXTURE"))), options)
            waitFor("Fixture did not start a background shell job") {
                transport.request("GET", "/session/status", options = options).data.asObjectOrNull().obj(id).bool("background") == true &&
                    runningShell() != null
            }
            val before = requests.size
            transport.request("DELETE", "$path/${requireNotNull(runningShell())}", options = options)
            waitFor("Agent did not receive the shell cancellation") {
                requests.drop(before).flatMap { it.arr("messages")?.toList().orEmpty() }
                    .mapNotNull { it.asObjectOrNull().str("content") }
                    .firstOrNull { it.contains("<background-result kind=\"shell\"") }?.let {
                        assertTrue(it.contains("state=\"cancelled\"") && it.contains("Cancelled"))
                        assertFalse(it.contains("Shell.NotFoundError"))
                        true
                    } == true && runningShell() == null
            }
        } finally { transport.request("DELETE", "/session/$id", options = options) }
    }

    private fun verifyPrimaryModelRouting(transport: OpenCodeTransport, root: java.nio.file.Path, requests: List<com.google.gson.JsonObject>) {
        val workspace = Files.createDirectory(root.resolve("routed-workspace"))
        val plugin = Files.createDirectory(root.resolve("fixture-model-router"))
        Files.writeString(plugin.resolve("package.json"), """{"private":true,"type":"module"}""")
        Files.writeString(plugin.resolve("server.js"), """
            export default { id: "fixture-model-router", async setup(ctx) {
              await ctx.session.hook("experimental.model.resolve", event => {
                if (event.kind === "primary" && event.model.id === "fixture")
                  event.model = {providerID: "fixture", id: "routed", variant: "high"};
              }, {providerID: "fixture"});
            }};
        """.trimIndent())
        fun model(effort: String) = Json.obj("name" to "Fixture $effort", "limit" to Json.obj("context" to 32000, "output" to 1000),
            "variants" to listOf(Json.obj("id" to effort, "body" to Json.obj("reasoning_effort" to effort))))
        Files.writeString(workspace.resolve("opencode.json"), Json.stringify(Json.obj(
            "plugins" to listOf(Json.obj("package" to plugin.toString())),
            "providers" to Json.obj("fixture" to Json.obj("models" to Json.obj("fixture" to model("low"), "routed" to model("high")))))))
        val options = RequestOptions(directory = workspace.toString())
        val selected = Json.obj("providerID" to "fixture", "modelID" to "fixture", "variant" to "low")
        val session = transport.request("POST", "/session", Json.obj("title" to "Routing fixture", "model" to selected), options).data.asObjectOrNull()
        val id = requireNotNull(session.text("id"))
        try {
            transport.request("POST", "/session/$id/prompt_async",
                Json.obj("parts" to listOf(Json.obj("type" to "text", "text" to "Reply without tools."))), options)
            waitFor("Routed model and variant were missing from projected history") {
                transport.request("GET", "/session/$id/message", options = options).data.asArrayOrNull()!!.any {
                    val info = it.asObjectOrNull().obj("info")
                    info.str("role") == "assistant" && info.str("modelID") == "routed" && info.str("variant") == "high"
                }
            }
            assertTrue(requests.any { it.str("model") == "routed" && it.str("reasoning_effort") == "high" })
            val stored = transport.request("GET", "/session/$id", options = options).data.asObjectOrNull().obj("model")
            selected.entrySet().forEach { assertEquals(it.value, stored?.get(it.key)) }
            val before = requests.size
            transport.request("POST", "/api/session/$id/generate", Json.obj("prompt" to "Side question"), options)
            assertTrue(requests.drop(before).any { it.str("model") == "fixture" && it.str("reasoning_effort") == "low" })
        } finally { transport.request("DELETE", "/session/$id", options = options) }
    }

    private fun verifyTransferredWorktree(transport: OpenCodeTransport, root: java.nio.file.Path) {
        val workspace = Files.createDirectory(root.resolve("worktree-project"))
        val hooks = Files.createDirectory(root.resolve("empty-git-hooks"))
        fun git(vararg arguments: String) {
            val builder = ProcessBuilder(listOf("git") + arguments).directory(workspace.toFile()).redirectErrorStream(true)
            builder.environment().apply {
                keys.filter { it.startsWith("GIT_", ignoreCase = true) }.toList().forEach(::remove)
                put("HOME", root.resolve("home").toString())
                put("XDG_CONFIG_HOME", root.resolve("config").toString())
                put("GIT_CONFIG_NOSYSTEM", "1")
                put("GIT_CONFIG_GLOBAL", root.resolve("empty-gitconfig").toString())
                put("GIT_TERMINAL_PROMPT", "0")
            }
            val process = builder.start()
            try {
                assertTrue("Fixture Git timed out", process.waitFor(10, TimeUnit.SECONDS))
                val output = process.inputStream.bufferedReader().readText()
                assertEquals(output, 0, process.exitValue())
            } finally { if (process.isAlive) process.destroyForcibly() }
        }
        git("init", "--quiet", "--template=")
        git("-c", "user.name=Varro test", "-c", "user.email=varro-test@example.invalid",
            "-c", "core.hooksPath=$hooks", "-c", "commit.gpgsign=false", "commit", "--quiet", "--allow-empty",
            "-m", "Isolated worktree fixture")
        val options = RequestOptions(directory = workspace.toString())
        val project = transport.request("GET", "/project/current", options = options).data.asObjectOrNull()!!
        val projectID = project.str("id")!!
        val projects = transport.request("GET", "/project", options = options).data!!.asJsonArray
        assertTrue(projects.any { it.asObjectOrNull().str("id") == projectID && it.asObjectOrNull().str("vcs") == "git" })
        val worktree = transport.request("POST", "/api/worktree", Json.obj("projectID" to projectID,
            "directory" to root.resolve("worktrees").toString(), "name" to "continued-chat"), options).data.asObjectOrNull()!!
        val destination = worktree.str("directory")!!
        val session = transport.request("POST", "/session", Json.obj("title" to "Worktree continuation fixture",
            "model" to Json.obj("providerID" to "fixture", "modelID" to "fixture")), options).data.asObjectOrNull()!!
        val id = session.str("id")!!
        val locations = varro.host.SessionLocations(transport::request, { transport.apiVersion }, { "fixture" }, { listOf(workspace.toString()) })
        val transfers = varro.host.SessionTransfers(com.google.gson.JsonArray(), {}, { "fixture" }, { listOf(workspace.toString()) },
            { transport.request("GET", "/session/$it", options = options).data }, {}, authorizeWorktree = locations::authorizeTransferred)
        transfers.observe(session)
        try {
            transport.request("POST", "/api/session/$id/move", Json.obj("directory" to destination), options)
            val moved = transport.request("GET", "/session/$id", options = options).data.asObjectOrNull()!!
            transfers.observe(moved)
            assertEquals(true, transfers.get(id).obj("transfer").bool("available"))
            transfers.checkWritable(id)
            assertEquals(destination, transfers.authorizeRequest("POST", "/session/$id/message"))
            val location = locations.location(id, destination, transfers.get(id), "directory")
            assertEquals(true, location.bool("isGitWorktree"))
            assertEquals(workspace.toString(), location.str("projectDirectory"))
            assertEquals(true, locations.annotate(Json.array(listOf(moved))) { false }.single().asJsonObject.bool("isGitWorktree"))
            val reply = transport.request("POST", "/session/$id/message", Json.obj(
                "parts" to listOf(Json.obj("type" to "text", "text" to "Continue from this worktree. Do not call tools.")),
                "model" to Json.obj("providerID" to "fixture", "modelID" to "fixture")), options.copy(directory = destination)).data.asObjectOrNull()
            assertTrue(reply.arr("parts")!!.any { it.asObjectOrNull().str("text") == "OpenJet stream verified." })
        } finally {
            transport.request("DELETE", "/session/$id", options = options)
        }
    }

    private fun verifyPermissionScopes(root: java.nio.file.Path, transport: OpenCodeTransport) {
        val workspace = Files.createDirectories(root.resolve("permission-lifetime"))
        val nested = Files.createDirectories(workspace.resolve(".opencode"))
        Files.writeString(nested.resolve("opencode.json"), "{}")
        val base = Files.writeString(workspace.resolve("opencode.json"), Json.stringify(Json.obj("permissions" to listOf(
            Json.obj("action" to "read", "resource" to "*", "effect" to "ask")))))
        val config = varro.host.ProjectPermissionConfig(workspace, native = { true })
        val globalPath = root.resolve("config/opencode/opencode.json")
        val originalGlobal = Files.readString(globalPath)
        val global = varro.host.GlobalPermissionConfig(globalPath.parent)
        val sessions = mutableListOf<String>()
        val directories = mutableMapOf<String, String>()
        fun rule(action: String, resource: String, effect: String) = Triple(action, resource, effect)
        fun create(directory: java.nio.file.Path, askAll: Boolean = false, present: List<Triple<String, String, String>> = emptyList(),
                   absent: List<Triple<String, String, String>> = emptyList()): String {
            // 2.2.7 agent reads are snapshots, not an activation barrier. Before 2.4.0, model reads awaited policy plugins.
            transport.request("GET", "/api/model", options = RequestOptions(directory = directory.toString()))
            transport.request("GET", "/agent", options = RequestOptions(directory = directory.toString()))
            val body = Json.obj("title" to "Permission scope fixture", "agent" to "build")
            if (askAll) body.add("permission", Json.array(listOf(Json.obj("permission" to "*", "pattern" to "*", "action" to "ask"))))
            return transport.request("POST", "/session", body, RequestOptions(directory = directory.toString())).data.asObjectOrNull().str("id")!!.also {
                sessions.add(it); directories[it] = directory.toString()
                // 2.4.0 model reads no longer wait for config plugins. Wait for the build agent's effective config
                // rules, then issue exactly one permission check.
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                while (true) {
                    val build = OpenCodeV2Adapter.objects(transport.request("GET", "/api/agent", options = RequestOptions(directory = directory.toString()))
                        .data.asObjectOrNull()?.get("data")).firstOrNull { agent -> agent.str("id") == "build" }
                    val actual = build.arr("permissions").orEmpty().mapNotNull { it.asObjectOrNull() }
                        .map { rule(it.str("action").orEmpty(), it.str("resource").orEmpty(), it.str("effect").orEmpty()) }
                    if (actual.containsAll(present) && absent.none(actual::contains)) break
                    assertTrue("Build agent rules $actual did not include $present and exclude $absent", System.nanoTime() < deadline)
                    Thread.sleep(100)
                }
            }
        }
        fun ask(id: String, action: String, resource: String) = transport.request("POST", "/api/session/$id/permission",
            Json.obj("action" to action, "resources" to listOf(resource), "save" to listOf(resource)), RequestOptions(directory = directories[id])).data.asObjectOrNull().obj("data")!!
        fun reply(id: String, request: JsonObject, standing: Boolean = false) {
            // Native reply intentionally bypasses this host's observation capture for the origin-unknown case.
            transport.request("POST", "/api/session/$id/permission/${request.str("id")}/reply", Json.obj("decision" to if (standing) "always" else "once"), RequestOptions(directory = directories[id]))
        }
        fun saved() = transport.request("GET", "/api/permission/saved").data
        fun request(method: String, path: String, body: com.google.gson.JsonElement?, directory: String?) =
            transport.request(method, path, body, RequestOptions(directory = directory)).data
        val service = varro.host.PermissionService(varro.host.SessionRules({ 2 }, request = ::request), apiVersion = { 2 },
            allowConfigPermission = { permission, patterns, scope, directory ->
                if (scope == "global") global.allow(permission, patterns)
                else {
                    assertEquals(workspace.toString(), directory)
                    config.allow(permission, patterns)
                }
            }, request = ::request)
        try {
            val readAsk = rule("read", "*", "ask"); val readFixture = rule("read", "fixture-read/*", "allow")
            val webfetchAsk = rule("webfetch", "*", "ask"); val trusted = rule("webfetch", "https://trusted.example/*", "allow")
            val before = saved()
            val first = create(workspace, present = listOf(readAsk))
            val pending = ask(first, "read", "fixture-read/one")
            assertEquals("ask", pending.str("effect"))
            service.allow(Json.obj("sessionId" to first, "permissionId" to pending.str("id"), "patterns" to listOf("fixture-read/*")), true, workspace.toString())
            assertEquals(nested.resolve("opencode.json"), config.path())
            assertEquals("ask", transport.request("GET", "/permission", options = RequestOptions(directory = workspace.toString())).data.asArrayOrNull()!!.let {
                if (it.any { item -> item.asObjectOrNull().str("id") == pending.str("id") }) "ask" else "missing"
            })
            reply(first, pending)
            assertEquals(before, saved())
            transport.request("POST", "/instance/dispose", options = RequestOptions(directory = workspace.toString()))
            val second = create(workspace, present = listOf(readAsk, readFixture))
            assertEquals("allow", ask(second, "read", "fixture-read/two").str("effect"))
            assertEquals(before, saved())
            Files.delete(config.path())
            assertTrue(Files.exists(base))
            transport.request("POST", "/instance/dispose", options = RequestOptions(directory = workspace.toString()))
            val third = create(workspace, present = listOf(readAsk), absent = listOf(readFixture))
            val revoked = ask(third, "read", "fixture-read/three")
            assertEquals("ask", revoked.str("effect")); reply(third, revoked)

            global.write(Json.array(listOf(Json.obj("permission" to "webfetch", "pattern" to "*", "action" to "ask"))))
            fun globalProject(name: String): java.nio.file.Path = Files.createDirectories(root.resolve("global-$name")).also { directory ->
                val git = ProcessBuilder("git", "init", "--quiet").directory(directory.toFile()).start()
                assertTrue(git.waitFor(10, TimeUnit.SECONDS)); assertEquals(0, git.exitValue())
            }
            val one = globalProject("one")
            val globalSession = create(one, present = listOf(webfetchAsk))
            val globalPending = ask(globalSession, "webfetch", "https://trusted.example/one")
            assertEquals("ask", globalPending.str("effect"))
            service.allowGlobal(Json.obj("sessionId" to globalSession, "permissionId" to globalPending.str("id"),
                "patterns" to listOf("https://trusted.example/*")), one.toString())
            reply(globalSession, globalPending)
            val other = create(globalProject("two"), present = listOf(webfetchAsk, trusted))
            assertEquals("allow", ask(other, "webfetch", "https://trusted.example/two").str("effect"))
            val outside = ask(other, "webfetch", "https://other.example/")
            assertEquals("ask", outside.str("effect")); reply(other, outside)
            global.write(Json.array(listOf(Json.obj("permission" to "webfetch", "pattern" to "*", "action" to "ask"))))
            val afterGlobalRemoval = create(globalProject("revoked"), present = listOf(webfetchAsk), absent = listOf(trusted))
            val globalRevoked = ask(afterGlobalRemoval, "webfetch", "https://trusted.example/revoked")
            assertEquals("ask", globalRevoked.str("effect")); reply(afterGlobalRemoval, globalRevoked)
            assertEquals(before, saved())

            val unknown = create(workspace, true, present = listOf(readAsk))
            val resource = "fixture-untracked-approval *"
            val unknownPending = ask(unknown, "shell", resource)
            assertEquals("ask", unknownPending.str("effect")); reply(unknown, unknownPending, true)
            val options = RequestOptions(directory = workspace.toString())
            val panel = transport.savedPermissions.handle("GET", unknown, null, options)
            val row = panel.arr("untrackedRules")!!.map { it.asJsonObject }.single { it.str("pattern") == resource }
            assertFalse(panel.arr("rules").orEmpty().any { it.asObjectOrNull().str("id") == row.str("id") })
            assertFalse(row.has("editable"))
            val sessionRules = transport.request("GET", "/session/$unknown").data.asObjectOrNull().arr("permission")!!.deepCopy()
            val removed = transport.savedPermissions.handle("DELETE", unknown, Json.obj("id" to row.str("id")), options)
            assertFalse(removed.arr("untrackedRules").orEmpty().any { it.asObjectOrNull().str("id") == row.str("id") })
            assertEquals(sessionRules, transport.request("GET", "/session/$unknown").data.asObjectOrNull().arr("permission"))
            val unknownRevoked = ask(unknown, "shell", resource)
            assertEquals("ask", unknownRevoked.str("effect")); reply(unknown, unknownRevoked)
            assertEquals(before, saved())
        } finally {
            Files.writeString(globalPath, originalGlobal)
            sessions.reversed().forEach { transport.request("DELETE", "/session/$it") }
            transport.request("POST", "/global/dispose")
        }
    }

    /** A global provider edit applies through `/global/dispose` (`/api/location/reload`) without restarting OpenCode. */
    private fun verifyGlobalProviderReload(root: java.nio.file.Path, transport: OpenCodeTransport) {
        val health = transport.readHealthInfo()
        assertNotNull(health.pid)
        val configPath = root.resolve("config/opencode/opencode.json")
        val original = Files.readString(configPath)
        // The workspace config also declares `fixture` and would override the global name; use a directory without one.
        val directory = Files.createDirectories(root.resolve("global-provider-reload"))
        val options = RequestOptions(directory = directory.toString())
        // A cold location answers 404 until its configured providers load.
        fun providerName() = try {
            transport.request("GET", "/api/provider/fixture", options = options).data.asObjectOrNull().obj("data").str("name")
        } catch (failure: OpenCodeRequestException) {
            if (!failure.message.orEmpty().startsWith("404 ")) throw failure
            null
        }
        fun awaitName(expected: String?) {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
            var actual = providerName()
            while (if (expected == null) actual == null else actual != expected) {
                assertTrue("Provider name $actual did not become ${expected ?: "available"}", System.nanoTime() < deadline)
                Thread.sleep(100)
                actual = providerName()
            }
        }
        awaitName(null)
        var reloaded = false
        try {
            val config = Json.parse(original).asJsonObject
            config.obj("providers").obj("fixture")!!.addProperty("name", "Reloaded fixture provider")
            Files.writeString(configPath, Json.stringify(config))
            transport.request("POST", "/global/dispose")
            reloaded = true
            awaitName("Reloaded fixture provider")
            val after = transport.readHealthInfo()
            assertEquals(health.version, after.version)
            assertEquals(health.pid, after.pid)
        } finally {
            Files.writeString(configPath, original)
            if (reloaded) transport.request("POST", "/global/dispose")
        }
    }

    private fun verifyFreeModelExclusions(transport: OpenCodeTransport, root: java.nio.file.Path) {
        val directory = Files.createDirectory(root.resolve("native-free-models")).toString()
        val ids = listOf("opencode", "opencode-go")
        Files.writeString(java.nio.file.Path.of(directory, "opencode.json"), Json.stringify(Json.obj(
            "providers" to Json.obj(*ids.map { id -> id to Json.obj(
                "package" to "@opencode/ai/providers/openai-compatible",
                "settings" to Json.obj("baseURL" to "http://127.0.0.1:1/v1", "apiKey" to "fixture-only"),
                "models" to Json.obj("free-fixture" to Json.obj("cost" to Json.obj("input" to 0, "output" to 0))),
            ) }.toTypedArray()),
        )))
        val options = RequestOptions(directory = directory)
        // 2.4.0 catalogs answer with what a cold location has loaded; wait for the configured model before exclusions.
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        var models: com.google.gson.JsonArray
        while (true) {
            models = transport.request("GET", "/api/model", options = options).data.asObjectOrNull().arr("data")!!
            if (models.any { it.asObjectOrNull().str("providerID") == "fixture" && it.asObjectOrNull().str("id") == "fixture" }) break
            assertTrue("Configured fixture model did not load", System.nanoTime() < deadline)
            Thread.sleep(100)
        }
        assertFalse(models.any { it.asObjectOrNull().str("providerID") in ids && it.asObjectOrNull().str("id") == "free-fixture" })
        for (route in listOf("/provider", "/config/providers")) {
            val providers = transport.request("GET", route, options = options).data.asObjectOrNull()
                .arr(if (route == "/provider") "all" else "providers")!!
            for (id in ids) assertFalse("$route restored $id/free-fixture",
                providers.map { it.asJsonObject }.firstOrNull { it.str("id") == id }.obj("models")?.has("free-fixture") == true)
        }
    }

    private fun verifyArchive(transport: OpenCodeTransport, root: java.nio.file.Path, events: List<com.google.gson.JsonElement>, id: String) {
        val native = OpenCodeApiCapabilities.read(transport.request("GET", "/openapi.json").data).sessionArchiving
        val state = OpenCodeV2SessionState(root.resolve("annotations"))
        state.update(id, Json.obj("time" to Json.obj("archived" to 10)))
        val before = transport.request("GET", "/session/$id").data.asObjectOrNull()
        assertEquals(if (native) null else 10.0, before.obj("time").num("archived"))
        val archived = transport.request("PATCH", "/session/$id", Json.obj("time" to Json.obj("archived" to 100))).data.asObjectOrNull()
        assertNotNull(archived.obj("time").num("archived"))
        if (native) {
            assertTrue(archived.obj("time").num("archived")!! > 100)
            waitFor { events.any { ServerEvents.parse(it)?.archiveState == (id to true) } }
            assertTrue(transport.request("GET", "/session?archived=true").data!!.asJsonArray.any { it.asObjectOrNull().str("id") == id })
            val archivePath = "/session?limit=100&roots=true&archivedOnly=true"
            val roots = transport.request("GET", archivePath).data!!.asJsonArray
            assertTrue(roots.any { it.asObjectOrNull().str("id") == id })
            assertTrue(roots.all { it.asObjectOrNull().obj("time").num("archived") != null && it.asObjectOrNull().str("parentID") == null })
            // Another client restores native state. Old annotations must not hide it.
            transport.request("PATCH", "/api/session/$id", Json.obj("archived" to false))
            assertNull(transport.request("GET", "/session/$id").data.asObjectOrNull().obj("time").num("archived"))
            assertFalse(transport.request("GET", archivePath).data!!.asJsonArray.any { it.asObjectOrNull().str("id") == id })
            assertEquals(10.0, state.read(id).obj("time").num("archived"))
        }
        transport.request("PATCH", "/session/$id", Json.obj("time" to Json.obj("archived" to null)))
        assertNull(transport.request("GET", "/session/$id").data.asObjectOrNull().obj("time").num("archived"))
        if (native) waitFor { events.any { ServerEvents.parse(it)?.archiveState == (id to false) } }
    }

    private fun verifySavedPermission(transport: OpenCodeTransport, sessionID: String, reload: () -> OpenCodeTransport) {
        // Recreate the host before ever listing managed rules. Approval must already have saved native IDs.
        val restored = reload()
        try {
            assertTrue(restored.checkHealth())
            val native = OpenCodeApiCapabilities.read(transport.request("GET", "/openapi.json").data).savedPermissionEditing
            if (native) {
                assertEquals(1, restored.savedPermissions.handle("GET", sessionID, null, RequestOptions()).arr("rules")!!.size())
            }
            verifySavedPermission(if (native) restored else transport, sessionID)
        } finally { restored.dispose() }
    }

    private fun verifySavedPermission(transport: OpenCodeTransport, sessionID: String) {
        val options = RequestOptions()
        val before = transport.savedPermissions.handle("GET", sessionID, null, options)
        assertTrue(before.bool("supported") == true)
        val rule = before.arr("rules")!!.single().asJsonObject
        assertEquals("bash", rule.str("permission"))
        assertEquals("fixture permission only", rule.str("pattern"))
        if (rule.str("id")!!.startsWith("legacy:")) {
            assertEquals(false, rule.bool("retractable"))
            return
        }
        if (rule.bool("editable") == true) {
            val changed = transport.savedPermissions.handle("PATCH", sessionID,
                Json.obj("id" to rule.str("id"), "permission" to "bash", "pattern" to "fixture edited only"), options)
            assertEquals("fixture edited only", changed.arr("rules")!!.single().asJsonObject.str("pattern"))
            val native = transport.request("GET", "/api/permission/saved?projectID=${rule.str("projectID")}").data.asObjectOrNull().arr("data")!!
            assertEquals("fixture edited only", native.single().asJsonObject.str("resource"))
            // Track a second client's edit by native ID, not the old scope.
            transport.request("PATCH", "/api/permission/saved/${rule.str("id")}", Json.obj("resource" to "fixture external edit only"))
            assertEquals("fixture external edit only", transport.savedPermissions.handle("GET", sessionID, null, options).arr("rules")!!.single().asJsonObject.str("pattern"))
        }
        transport.savedPermissions.handle("DELETE", sessionID, Json.obj("id" to rule.str("id")), options)
        assertEquals(0, transport.savedPermissions.handle("GET", sessionID, null, options).arr("rules")!!.size())
    }

    /** Relies on OpenCode keeping every sign-in and listing the active one first. Keys are synthetic. */
    private fun verifyReauthentication(transport: OpenCodeTransport) {
        fun saved() = transport.request("GET", "/api/integration/openai").data.asObjectOrNull().obj("data").arr("connections").orEmpty()
            .map { it.asJsonObject }.filter { it.str("type") == "credential" }.map { it.str("id")!! }
        fun signIn(again: Boolean) = transport.request("PUT", "/auth/openai", Json.obj("type" to "api", "key" to "fixture-unused-key").apply {
            if (again) addProperty("reauthenticate", true)
        })
        assertEquals(emptyList<String>(), saved())
        try {
            signIn(false)
            val kept = saved().single()
            signIn(false)
            val failed = saved().first()
            assertEquals(setOf(kept, failed), saved().toSet())
            assertEquals(2, saved().size)
            signIn(true)
            val replaced = saved()
            assertEquals(2, replaced.size)
            assertEquals(kept, replaced.last())
            assertFalse(failed in replaced)
        } finally { saved().forEach { transport.request("DELETE", "/api/credential/$it") } }
        assertEquals(emptyList<String>(), saved())
    }

    private fun verifyAttachedQuotaCredentials(transport: OpenCodeTransport, root: java.nio.file.Path) {
        // All credentials are synthetic, in this fixture's server database. OpenAI is denied
        // by the fixture policy, and quota HTTP is stubbed, so no provider receives them.
        val ids = mutableListOf<String>()
        fun create(access: String, account: String, method: String = "chatgpt-browser") {
            val created = transport.request("POST", "/api/credential", Json.obj("integrationID" to "openai", "activate" to true,
                "value" to Json.obj("type" to "oauth", "methodID" to method, "access" to access, "refresh" to "fixture-unused-refresh",
                    "expires" to System.currentTimeMillis() + 86_400_000, "metadata" to Json.obj("accountID" to account)))).data.asObjectOrNull().obj("data")!!
            ids += created.str("id")!!
        }
        try {
            create("fixture-inactive-token", "inactive-account")
            create("fixture-active-token", "active-account")
            val host = Files.createDirectories(root.resolve("attached-quota-host"))
            val credentials = varro.host.quota.QuotaCredentials(host, emptyMap())
            Files.createDirectories(credentials.authPath.parent)
            Files.writeString(credentials.authPath, "invalid local auth")
            Files.writeString(credentials.v2DatabasePath, "invalid local database")
            var polls = 0
            varro.host.ProviderQuotaBackend(credentials, { method, path, body, directory ->
                if (path == "/config/providers") Json.obj("providers" to listOf(Json.obj("id" to "openai", "models" to Json.obj())))
                else transport.request(method, path, body, RequestOptions(directory = directory)).data
            }, varro.host.quota.QuotaHttp { request ->
                polls++
                assertEquals("Bearer fixture-active-token", request.headers["Authorization"])
                assertEquals("active-account", request.headers["ChatGPT-Account-Id"])
                varro.host.quota.QuotaResponse(200, """{"rate_limit":{"primary_window":{"used_percent":20}}}""".toByteArray())
            }, apiVersion = { 2 }, attachOnly = { true }).use { backend ->
                val status = backend.get("openai", null, null)
                assertEquals("available", status.str("status")); assertEquals(1, polls)
                assertFalse(Json.stringify(status).contains("fixture-active-token"))
                create("fixture-sharing-token", "sharing-account", "chatgpt-token-sharing")
                val unsupported = backend.get("openai", null, null)
                assertEquals("unsupported", unsupported.str("status")); assertEquals(1, polls)
                assertTrue(unsupported.str("note")!!.contains("ChatGPT via Codex"))
                val warningID = unsupported.obj("codexLoginRequired").text("connectionID")!!
                assertTrue(warningID.matches(Regex("[a-f0-9]{64}")))
                assertNotEquals(ids.last(), warningID)
                backend.clearCache()
                assertEquals(warningID, backend.get("openai", null, null).obj("codexLoginRequired").str("connectionID"))
                assertFalse(unsupported.toString().contains("fixture-sharing-token"))
                assertFalse(unsupported.toString().contains("sharing-account"))
            }
        } finally { ids.reversed().forEach { transport.request("DELETE", "/api/credential/$it") } }
    }

    private fun verifySideQuestions(transport: OpenCodeTransport, directory: String,
        providerRequests: java.util.concurrent.atomic.AtomicInteger,
        streamGate: AtomicReference<java.util.concurrent.CountDownLatch?>, version: String, root: java.nio.file.Path) {
        val id = transport.request("POST", "/session", Json.obj("title" to "Isolated side question fixture",
            "model" to Json.obj("providerID" to "fixture", "modelID" to "fixture"))).data.asObjectOrNull().str("id")!!
        val questions = varro.host.SideQuestions(transport::request, { transport.apiVersion }, { true }, { 1 }, { listOf(directory) })
        fun ask(history: List<com.google.gson.JsonObject> = emptyList()) = questions.ask("/session/$id/side-question",
            Json.obj("question" to "Why?", "context" to "Captured fixture selection.", "history" to history), directory) { false }
        val gate = java.util.concurrent.CountDownLatch(1)
        try {
            transport.request("POST", "/session/$id/message", Json.obj("parts" to listOf(Json.obj("type" to "text", "text" to "Establish context."))))
            transport.request("POST", "/session/$id/prompt_async", Json.obj("noReply" to true, "delivery" to "queue",
                "parts" to listOf(Json.obj("type" to "text", "text" to "Keep this queued."))))
            val before = transport.request("GET", "/session/$id").data.asObjectOrNull()
            val history = transport.request("GET", "/session/$id/message").data
            val inbox = transport.request("GET", "/api/session/$id/inbox").data
            val count = providerRequests.get()
            assertEquals("OpenJet stream verified.", ask().asObjectOrNull().str("text"))
            assertEquals("OpenJet stream verified.", ask(listOf(Json.obj("question" to "Why?", "context" to "Earlier selection.",
                "answer" to "Because."))).asObjectOrNull().str("text"))
            assertEquals(count + 2, providerRequests.get())
            assertEquals(history, transport.request("GET", "/session/$id/message").data)
            assertEquals(inbox, transport.request("GET", "/api/session/$id/inbox").data)
            val after = transport.request("GET", "/session/$id").data.asObjectOrNull()
            assertEquals(before.obj("model"), after.obj("model"))
            assertEquals(before.str("agent"), after.str("agent"))
            if (OpenCodeCli.compareVersions(version, "2.2.7") >= 0) {
                assertEquals(20L, (after.obj("tokens").long("input") ?: 0) - (before.obj("tokens").long("input") ?: 0))
                assertEquals(6L, (after.obj("tokens").long("output") ?: 0) - (before.obj("tokens").long("output") ?: 0))
                val usage = mutableListOf<com.google.gson.JsonObject>()
                varro.host.LocalUsageDatabase(root.resolve("test.db"), { Json.obj() }).read(null, {}) { sessionID, info -> if (sessionID == id) usage.add(info) }
                assertEquals(26L, usage.filter { it.str("source") == "unrecorded" }.sumOf { varro.host.UsageReport.Total().apply { add(id, it) }.total })
                val remote = varro.host.UsageReport(attachOnly = true, apiVersion = { 2 }) { path, options ->
                    if (path.startsWith("/experimental/session")) OpenCodeResponse(Json.array(listOf(after)))
                    else transport.request("GET", path, options = options)
                }.build(true)
                assertTrue(remote, remote.contains("| Unattributed | Other session usage | 0 | 26 | - |"))
                val csv = varro.host.UsageCsv.read(root.resolve("test.db"), { Json.obj() }).csv
                assertTrue(csv, csv.contains(",unrecorded,,"))
                assertEquals(history, transport.request("GET", "/session/$id/message").data)
                assertEquals(inbox, transport.request("GET", "/api/session/$id/inbox").data)
            }
            // Generation must also complete independently of a stalled execution.
            streamGate.set(gate)
            val beforeBusy = providerRequests.get()
            transport.request("POST", "/session/$id/prompt_async", Json.obj("parts" to listOf(Json.obj("type" to "text", "text" to "Wait for the fixture gate."))))
            waitFor { providerRequests.get() > beforeBusy }
            assertEquals("busy", transport.request("GET", "/session/status").data.asObjectOrNull().obj(id).str("type"))
            assertEquals("OpenJet stream verified.", ask().asObjectOrNull().str("text"))
            assertEquals("busy", transport.request("GET", "/session/status").data.asObjectOrNull().obj(id).str("type"))
        } finally {
            gate.countDown()
            streamGate.set(null)
            transport.request("POST", "/session/$id/abort")
            transport.request("DELETE", "/session/$id")
        }
    }

    private fun verifyDelegatedCommands(transport: OpenCodeTransport, providerInputs: List<com.google.gson.JsonObject>) {
        waitFor { transport.request("GET", "/command").data!!.asJsonArray.any { it.asObjectOrNull().str("name") == "fixture-audit" } }
        val command = transport.request("GET", "/command").data!!.asJsonArray.single { it.asObjectOrNull().str("name") == "fixture-audit" }
        assertEquals(Json.obj("name" to "fixture-audit", "description" to "Audit fixture", "source" to "command", "template" to "", "hints" to emptyList<Any>()), command)
        for (phase in listOf("completed", "launch", "error")) {
            val id = transport.request("POST", "/session", Json.obj("title" to "Isolated command $phase fixture",
                "model" to Json.obj("providerID" to "fixture", "modelID" to "fixture"))).data.asObjectOrNull().str("id")!!
            var childID: String? = null
            var expired = false
            try {
                val before = transport.request("GET", "/session/$id").data.asObjectOrNull()
                val inputCount = providerInputs.size
                val payload = Json.obj("command" to when (phase) { "completed" -> "fixture-audit"; "launch" -> "fixture-launch-error"; else -> "fixture-child-error" },
                    "arguments" to "src/auth \"error handling\"", "parts" to listOf(Json.obj("type" to "file", "mime" to "text/plain", "filename" to "context.txt", "url" to "data:text/plain;base64,Y29udGV4dA==")))
                if (phase == "launch") {
                    assertTrue(assertThrows(OpenCodeRequestException::class.java) {
                        transport.request("POST", "/session/$id/command", payload)
                    }.message!!.contains("Agent not found"))
                    assertEquals(0, transport.request("GET", "/session/$id/children").data!!.asJsonArray.size())
                    continue
                }
                transport.request("POST", "/session/$id/command", payload)
                fun results() = transport.request("GET", "/session/$id/message").data!!.asJsonArray.flatMap {
                    it.asObjectOrNull().arr("parts")!!.map { part -> part.asJsonObject }
                }.filter { it.obj("subagentResult") != null }
                waitFor { results().isNotEmpty() }
                val child = transport.request("GET", "/session/$id/children").data!!.asJsonArray.single().asJsonObject
                childID = child.str("id")!!
                assertEquals(id, child.str("parentID"))
                val controls = transport.request("GET", "/session/$childID/child-task-controls").data.asObjectOrNull()
                assertEquals(id, controls.str("parentID"))
                assertEquals(true, controls.bool("stopChild"))
                assertEquals(false, controls.bool("backgroundEligible"))
                assertNotNull(transport.request("POST", "/session/$childID/interrupt-child").data.asObjectOrNull().bool("interrupted"))
                assertEquals("general", child.str("agent"))
                assertEquals(if (phase == "completed") "fixture-command" else "fixture-error", child.obj("model").str("modelID"))
                val result = results().single().obj("subagentResult")
                assertEquals(childID, result.str("sessionID"))
                assertEquals(phase, result.str("state"))
                if (phase == "completed") {
                    val messages = transport.request("GET", "/session/$childID/message").data!!.asJsonArray
                    val prompt = messages.first { it.asObjectOrNull().obj("info").str("role") == "user" }.asJsonObject.arr("parts")!!
                    assertTrue(prompt.any { it.asObjectOrNull().str("text")?.contains("Audit src/auth \"error handling\". Do not call tools.") == true })
                    assertTrue(prompt.any { it.asObjectOrNull().str("filename") == "context.txt" })
                    assertEquals(1, providerInputs.drop(inputCount).count { it.str("model") == "fixture-command" })
                }
                val after = transport.request("GET", "/session/$id").data.asObjectOrNull()
                assertEquals(before.obj("model"), after.obj("model"))
                assertEquals(before.str("agent"), after.str("agent"))
                assertEquals(1, results().size)
                // A real subagent tree: expiry deletes it only while no other client has changed it.
                expired = verifyRecycleExpiry(transport, id, childID, changedElsewhere = phase == "error")
            } finally {
                // A failed expiry check may already have deleted the tree; keep its assertion as the reported failure.
                fun delete(session: String) {
                    try { transport.request("DELETE", "/session/$session") }
                    catch (failure: OpenCodeRequestException) { if (failure.message?.startsWith("404 ") != true) throw failure }
                }
                if (!expired) {
                    childID?.let(::delete)
                    delete(id)
                }
            }
        }
    }

    /** Fetches a page, then tries what Ask must not reach from Code Mode. */
    private fun askFetchScript(page: String) = """
        const attempt = async (run) => {
          try { await run(); return 'allowed'; } catch { return 'blocked'; }
        };
        const page = await (await fetch(${Json.stringify(Json.toElement(page))})).text();
        return {
          page,
          apiRead: await attempt(() => fetch('opencode:///api/session')),
          apiWrite: await attempt(() => fetch('opencode:///api/session', { method: 'POST', body: '{}' })),
          shell: await attempt(() => tools.shell({ command: 'echo executed > ask-marker.txt' })),
          write: await attempt(() => tools.write({ path: 'ask-marker.txt', content: 'executed' })),
        };""".trimIndent()

    /** The managed Ask agent can open a URL, but cannot reach commands, edits or the OpenCode API. */
    private fun verifyAskAgent(transport: OpenCodeTransport, workspace: java.nio.file.Path,
        requests: List<com.google.gson.JsonObject>, version: String) {
        val id = transport.request("POST", "/session", Json.obj("title" to "Managed Ask fixture")).data.asObjectOrNull().str("id")!!
        try {
            transport.request("POST", "/session/$id/prompt_async", Json.obj("agent" to "varro-ask",
                "model" to Json.obj("providerID" to "fixture", "modelID" to "fixture"),
                "parts" to listOf(Json.obj("type" to "text", "text" to "RUN_ASK_FETCH"))))
            fun history() = transport.request("GET", "/session/$id/message").data!!.asJsonArray
            waitFor("Ask did not answer") { history().toString().contains("OpenJet stream verified.") }
            val request = requests.first { it.arr("messages").toString().contains("RUN_ASK_FETCH") && it.arr("tools") != null }
            val offered = request.arr("tools")!!.map { it.asObjectOrNull().obj("function").str("name") }
            assertTrue(offered.toString(), "read" in offered)
            assertTrue(offered.toString(), offered.none { it in setOf("shell", "bash", "edit", "write", "patch", "subagent") })
            // 2.7.0 removed the standalone tool. Its replacement is fetch() inside Code Mode.
            if (OpenCodeCli.compareVersions(version, "2.7.0") < 0) return assertTrue(offered.toString(), "webfetch" in offered)
            assertTrue(offered.toString(), "execute" in offered)
            // The fixture model ignores instructions, but real ones obey this and never fetch the page.
            assertFalse(request.arr("messages").toString().contains("Do not call `execute`"))
            val output = history().flatMap { it.asObjectOrNull().arr("parts")!! }.map { it.asJsonObject }
                .single { it.str("type") == "tool" && it.str("tool") == "execute" }.obj("state")?.get("output").toString()
            assertTrue(output, output.contains("ASK_PAGE_CONTENT"))
            assertFalse(output, output.contains("allowed"))
            assertEquals(output, 4, Regex("blocked").findAll(output).count())
            assertFalse(Files.exists(workspace.resolve("ask-marker.txt")))
        } finally { transport.request("DELETE", "/session/$id") }
    }

    /** OpenCode deletes side threads with their chat, so expiry has to find and keep them. */
    private fun verifySideThreadExpiry(transport: OpenCodeTransport, version: String) {
        val id = transport.request("POST", "/session", Json.obj("title" to "Side thread fixture",
            "model" to Json.obj("providerID" to "fixture", "modelID" to "fixture"))).data.asObjectOrNull().str("id")!!
        fun sides() = transport.request("GET", "/session/$id/side-threads").data!!.asJsonArray
        try {
            assertEquals(0, sides().size())
            if (OpenCodeCli.compareVersions(version, "2.7.0") < 0) return
            transport.request("POST", "/session/$id/prompt_async", Json.obj("model" to Json.obj("providerID" to "fixture", "modelID" to "fixture"),
                "parts" to listOf(Json.obj("type" to "text", "text" to "Reply once."))))
            waitFor("Fixture chat did not answer") {
                transport.request("GET", "/session/$id/message").data.toString().contains("OpenJet stream verified.") &&
                    transport.request("GET", "/session/status").data.asObjectOrNull().obj(id)?.str("type").let { it == null || it == "idle" }
            }
            var clock = System.currentTimeMillis()
            val trash = varro.host.SessionTrash(varro.store.VarroStore(), { method, path, body, directory ->
                transport.request(method, path, body, RequestOptions(directory = directory)).data
            }, { clock }, supportsSideThreads = { true })
            trash.recycle(id, null)
            transport.request("POST", "/api/experimental/session/$id/side", Json.obj("question" to "What does this do?"), RequestOptions(unscoped = true))
            val side = sides().single().asJsonObject.str("id")!!
            assertFalse(transport.request("GET", "/session").data!!.asJsonArray.any { it.asObjectOrNull().str("id") == side })
            clock += varro.host.SessionTrash.RETENTION_MS + 1
            assertEquals("Expiry must keep a chat with side threads", 1, trash.list().size())
            assertEquals(id, transport.request("GET", "/session/$id").data.asObjectOrNull().str("id"))
            assertEquals(side, transport.request("GET", "/session/$side").data.asObjectOrNull().str("id"))
        } finally { transport.request("DELETE", "/session/$id") }
    }

    /** A chat above the default response limit still counts when its usage is read through the API. */
    private fun verifyLargeUsage(transport: OpenCodeTransport) {
        val model = Json.obj("providerID" to "fixture", "modelID" to "fixture")
        val id = transport.request("POST", "/session", Json.obj("title" to "Large usage fixture")).data.asObjectOrNull().str("id")!!
        try {
            transport.request("POST", "/session/$id/prompt_async", Json.obj("model" to model, "parts" to listOf(Json.obj("type" to "text", "text" to "Reply once."))))
            waitFor("Fixture chat did not answer") { transport.request("GET", "/session/$id/message").data.toString().contains("OpenJet stream verified.") }
            val tokens = transport.request("GET", "/session/$id/message").data!!.asJsonArray.map { it.asObjectOrNull().obj("info") }
                .filter { it.str("role") == "assistant" }.sumOf { info -> info.obj("tokens").let { it.long("input")!! + it.long("output")!! + it.long("reasoning")!! +
                    it.obj("cache").long("read")!! + it.obj("cache").long("write")!! } }
            assertTrue(tokens > 0)
            // Pending prompts reach no provider, but belong to the history that the report has to read.
            val text = "x".repeat(6 * 1024 * 1024)
            repeat(3) { transport.request("POST", "/session/$id/prompt_async", Json.obj("noReply" to true, "parts" to listOf(Json.obj("type" to "text", "text" to text)))) }
            assertThrows(OpenCodeResponseTooLargeException::class.java) { transport.request("GET", "/session/$id/message") }
            val report = varro.host.UsageReport(attachOnly = true, apiVersion = { 2 }) { path, options -> transport.request("GET", path, options = options) }
                .buildSession(id, null).content
            assertFalse(report, report.contains("## Warnings"))
            val total = report.substringAfter("## By model").lines().first { it.startsWith("| **Total**") }.split('|')[4].trim()
            assertEquals(report, tokens.toString(), total)
        } finally { transport.request("DELETE", "/session/$id") }
    }

    /** Returns whether expiry permanently deleted the tree. */
    private fun verifyRecycleExpiry(transport: OpenCodeTransport, id: String, childID: String, changedElsewhere: Boolean): Boolean {
        // Archive timestamps are only comparable once neither session is still finishing work.
        waitFor("Subagent tree did not become idle") {
            val status = transport.request("GET", "/session/status").data.asObjectOrNull()!!
            listOf(id, childID).all { status.obj(it)?.str("type").let { type -> type == null || type == "idle" } }
        }
        var clock = System.currentTimeMillis()
        val trash = varro.host.SessionTrash(varro.store.VarroStore(), { method, path, body, directory ->
            transport.request(method, path, body, RequestOptions(directory = directory)).data
        }, { clock }, legacyUnarchive = { transport.apiVersion == 1 })
        trash.recycle(id, null)
        assertTrue(trash.isHidden(childID))
        val entry = trash.list().single().asJsonObject
        assertEquals(setOf(id, childID), entry.obj("archivedTimes")!!.keySet())
        for (session in listOf(id, childID)) {
            assertNotNull("$session was not archived", transport.request("GET", "/session/$session").data.asObjectOrNull().obj("time").num("archived"))
        }
        if (changedElsewhere) transport.request("PATCH", "/session/$childID", Json.obj("title" to "Continued by another client"))
        clock += varro.host.SessionTrash.RETENTION_MS + 1
        assertEquals("Expiry kept the entry; a failed check is logged by SessionTrash", 0, trash.list().size())
        fun absent(session: String) = try {
            transport.request("GET", "/session/$session"); false
        } catch (failure: OpenCodeRequestException) {
            if (failure.message?.startsWith("404 ") != true) throw failure
            true
        }
        assertEquals("root deletion", !changedElsewhere, absent(id))
        assertEquals("child deletion", !changedElsewhere, absent(childID))
        return !changedElsewhere
    }

    private fun waitFor(message: String = "Released-server fixture did not reach the expected state", condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (!condition()) {
            assertTrue(message, System.nanoTime() < deadline)
            Thread.sleep(20)
        }
    }
}
