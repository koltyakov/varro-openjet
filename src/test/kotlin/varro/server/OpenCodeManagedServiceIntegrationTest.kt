package varro.server

import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import varro.protocol.*
import java.net.ServerSocket
import java.nio.file.Files
import java.util.concurrent.TimeUnit

/** Released-binary lifecycle coverage, confined to fixture state/config/data roots and database. */
class OpenCodeManagedServiceIntegrationTest {
    @JvmField @Rule val temporary = TemporaryFolder()

    @Test fun `an idle adopted service with a missing runtime config restores Ask before publishing running`() {
        val binary = System.getenv("VARRO_OPENCODE_TEST_BINARY")
        assumeTrue("Set VARRO_OPENCODE_TEST_BINARY to a released v2 CLI", !binary.isNullOrBlank())
        for (keepOwner in listOf(false, true)) {
            val root = temporary.newFolder().toPath()
            val workspace = Files.createDirectories(root.resolve("workspace"))
            val environment = System.getenv().filterKeys { it.uppercase() in setOf("PATH", "SYSTEMROOT") } + mapOf(
                "HOME" to root.toString(), "USERPROFILE" to root.toString(), "LOCALAPPDATA" to root.resolve("local").toString(),
                "APPDATA" to root.resolve("appdata").toString(), "TMPDIR" to root.toString(), "TEMP" to root.toString(),
                "XDG_CONFIG_HOME" to root.resolve("config").toString(), "XDG_DATA_HOME" to root.resolve("data").toString(),
                "XDG_STATE_HOME" to root.resolve("state").toString(), "XDG_CACHE_HOME" to root.resolve("cache").toString(),
                "OPENCODE_DB" to root.resolve("fixture.db").toString(), "VARRO_TEST_STATE_ROOT" to root.toString(),
            )
            val settings = varro.settings.VarroSettings().apply {
                serverCommand = binary!!; serverPort = ServerSocket(0).use { it.localPort }
                serverAutoUpdate = false; chatEnableAskAgent = true
            }
            val servers = root.resolve("servers")
            fun server() = OpenCodeServer(settings, serverStateDirectory = servers, cliEnvironment = environment) { workspace.toString() }
            val first = server()
            val second = server()
            val listeners = mutableSetOf<ProcessHandle>()
            fun awaitRunning(server: OpenCodeServer) {
                server.ensureStarted()
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(45)
                while (server.currentStatus() !is ServerStatus.Running && System.nanoTime() < deadline) Thread.sleep(50)
                assertTrue(server.currentStatus().toString(), server.currentStatus() is ServerStatus.Running)
            }
            fun registration() = OpenCodeConnection.registration(servers.resolve("opencode-service/opencode/service.json"))!!
                .also { listeners.add(ProcessHandle.of(it.pid).orElseThrow()) }
            try {
                awaitRunning(first)
                val original = registration()
                val lease = ServerOwnership.record(servers.resolve("varro-opencode-server-${settings.serverPort}.json"))!!
                val runtime = java.nio.file.Path.of(lease.str("configPath")!!)
                Files.delete(runtime)
                if (!keepOwner) Files.delete(runtime.parent.resolve("owner.json"))
                first.dispose()
                // Reload through an independent fixture transport, without OpenJet's beforeReload repair.
                val transport = OpenCodeTransport({ original.url }, { workspace.toString() }, { ServerStatus.Stopped }, { false }, {}, {},
                    { OpenCodeConnection.authorization(original.password) }, root.resolve("annotations"))
                try {
                    assertTrue(transport.checkHealth())
                    transport.request("POST", "/global/dispose")
                    assertFalse(transport.request("GET", "/agent").data.asArrayOrNull()!!.any { it.asObjectOrNull().str("name") == "ask" })
                } finally { transport.dispose() }
                awaitRunning(second)
                assertNotEquals(original.pid, registration().pid)
                assertTrue(second.transport.request("GET", "/agent").data.asArrayOrNull()!!.any { it.asObjectOrNull().str("name") == "ask" })
            } finally {
                first.dispose(); second.dispose()
                runCatching { registration() }
                listeners.filter { it.isAlive }.forEach {
                    it.destroy()
                    runCatching { it.onExit().get(10, TimeUnit.SECONDS) }
                    if (it.isAlive) { it.destroyForcibly(); it.onExit().get(5, TimeUnit.SECONDS) }
                }
            }
        }
    }

    @Test fun `an unforced restart waits for running chats and replaces an idle server`() {
        val binary = System.getenv("VARRO_OPENCODE_TEST_BINARY")
        assumeTrue("Set VARRO_OPENCODE_TEST_BINARY to a released v2 CLI", !binary.isNullOrBlank())
        val root = temporary.newFolder().toPath()
        val workspace = Files.createDirectories(root.resolve("workspace"))
        val release = java.util.concurrent.CountDownLatch(1)
        val provider = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
        provider.executor = java.util.concurrent.Executors.newCachedThreadPool { Thread(it, "fixture-provider").apply { isDaemon = true } }
        provider.createContext("/") { exchange ->
            exchange.requestBody.readAllBytes()
            release.await(60, TimeUnit.SECONDS)
            fun chunk(delta: Any, finish: String?) = "data: " + Json.obj("id" to "fixture", "object" to "chat.completion.chunk", "created" to 1, "model" to "fixture",
                "choices" to listOf(Json.obj("index" to 0, "delta" to delta, "finish_reason" to finish))) + "\n\n"
            val bytes = (chunk(Json.obj("content" to "Finished."), null) + chunk(Json.obj(), "stop") + "data: [DONE]\n\n").toByteArray()
            runCatching {
                exchange.responseHeaders.add("Content-Type", "text/event-stream")
                exchange.sendResponseHeaders(200, bytes.size.toLong()); exchange.responseBody.use { it.write(bytes) }
            }
        }
        provider.start()
        val config = Files.createDirectories(root.resolve("config/opencode"))
        Files.writeString(config.resolve("opencode.json"), Json.stringify(Json.obj("model" to "fixture/fixture", "providers" to Json.obj("fixture" to Json.obj(
            "package" to "@opencode/ai/providers/openai-compatible",
            "settings" to Json.obj("baseURL" to "http://127.0.0.1:${provider.address.port}/v1", "apiKey" to "fixture-only"),
            "models" to Json.obj("fixture" to Json.obj("name" to "Fixture", "limit" to Json.obj("context" to 32000, "output" to 1000))))))))
        val environment = System.getenv().filterKeys { it.uppercase() in setOf("PATH", "SYSTEMROOT") } + mapOf(
            "HOME" to root.toString(), "USERPROFILE" to root.toString(), "LOCALAPPDATA" to root.resolve("local").toString(),
            "APPDATA" to root.resolve("appdata").toString(), "TMPDIR" to root.toString(), "TEMP" to root.toString(),
            "XDG_CONFIG_HOME" to root.resolve("config").toString(), "XDG_DATA_HOME" to root.resolve("data").toString(),
            "XDG_STATE_HOME" to root.resolve("state").toString(), "XDG_CACHE_HOME" to root.resolve("cache").toString(),
            "OPENCODE_DB" to root.resolve("fixture.db").toString(), "VARRO_TEST_STATE_ROOT" to root.toString(),
            "OPENCODE_DISABLE_FREE_MODELS" to "true",
        )
        val settings = varro.settings.VarroSettings().apply {
            serverCommand = binary!!; serverPort = ServerSocket(0).use { it.localPort }; serverAutoUpdate = false
        }
        val server = OpenCodeServer(settings, serverStateDirectory = root.resolve("servers"), cliEnvironment = environment) { workspace.toString() }
        val listeners = mutableSetOf<ProcessHandle>()
        fun awaitRunning(): Long {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(45)
            while (server.currentStatus() !is ServerStatus.Running && System.nanoTime() < deadline) Thread.sleep(50)
            assertTrue(server.currentStatus().toString(), server.currentStatus() is ServerStatus.Running)
            return OpenCodeConnection.registration(root.resolve("servers/opencode-service/opencode/service.json"))!!.pid
                .also { listeners.add(ProcessHandle.of(it).orElseThrow()) }
        }
        try {
            server.ensureStarted()
            val original = awaitRunning()
            val options = RequestOptions(directory = workspace.toString())
            val id = server.transport.request("POST", "/session", Json.obj("title" to "Running chat"), options).data.asObjectOrNull().str("id")!!
            server.transport.request("POST", "/session/$id/prompt_async", Json.obj("parts" to listOf(Json.obj("type" to "text", "text" to "Wait"))), options)
            fun running() = server.readRestartBlockers().int("totalSessionCount")
            fun awaitChats(count: Int) {
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
                while (running() != count && System.nanoTime() < deadline) Thread.sleep(50)
                assertEquals(count, running())
            }
            awaitChats(1)

            assertEquals(OpenCodeServer.RestartOutcome.BLOCKED, server.restart(false))
            assertTrue(server.currentStatus() is ServerStatus.Running)
            assertEquals(original, awaitRunning())
            assertEquals("A refused restart must leave the chat running", 1, running())

            release.countDown()
            awaitChats(0)
            assertTrue(server.transport.request("GET", "/session/$id/message", options = options).data.toString().contains("Finished."))
            assertEquals(OpenCodeServer.RestartOutcome.RESTARTED, server.restart(false))
            assertNotEquals(original, awaitRunning())
            assertFalse(ProcessHandle.of(original).map { it.isAlive }.orElse(false))
            assertEquals(id, server.transport.request("GET", "/session/$id", options = options).data.asObjectOrNull().str("id"))
        } finally {
            release.countDown()
            runCatching { awaitRunning() }
            server.dispose()
            provider.stop(0)
            listeners.filter { it.isAlive }.forEach { handle ->
                handle.destroy()
                runCatching { handle.onExit().get(10, TimeUnit.SECONDS) }
                if (handle.isAlive) { handle.destroyForcibly(); handle.onExit().get(5, TimeUnit.SECONDS) }
            }
        }
    }

    @Test fun `offline maintenance reserves ownership and restores service after success and failure`() {
        val binary = System.getenv("VARRO_OPENCODE_TEST_BINARY")
        assumeTrue("Set VARRO_OPENCODE_TEST_BINARY to a released v2 CLI", !binary.isNullOrBlank())
        val root = temporary.newFolder().toPath()
        val workspace = Files.createDirectories(root.resolve("workspace"))
        val environment = System.getenv().filterKeys { it.equals("PATH", true) || it.equals("SystemRoot", true) } + mapOf(
            "HOME" to root.toString(), "USERPROFILE" to root.toString(), "LOCALAPPDATA" to root.resolve("local").toString(),
            "APPDATA" to root.resolve("appdata").toString(), "TMPDIR" to root.toString(), "TEMP" to root.toString(),
            "XDG_CONFIG_HOME" to root.resolve("config").toString(), "XDG_DATA_HOME" to root.resolve("data").toString(),
            "XDG_STATE_HOME" to root.resolve("state").toString(), "XDG_CACHE_HOME" to root.resolve("cache").toString(),
            "OPENCODE_DB" to root.resolve("fixture.db").toString(), "VARRO_TEST_STATE_ROOT" to root.toString(),
        )
        val settings = varro.settings.VarroSettings().apply {
            serverCommand = binary!!; serverPort = ServerSocket(0).use { it.localPort }; serverAutoUpdate = false
            chatEnableAskAgent = true
        }
        val server = OpenCodeServer(settings, serverStateDirectory = root.resolve("servers"), cliEnvironment = environment) { workspace.toString() }
        val listeners = mutableSetOf<ProcessHandle>()
        fun listener(): ProcessHandle {
            val registration = OpenCodeConnection.registration(root.resolve("servers/opencode-service/opencode/service.json"))!!
            System.getenv("VARRO_OPENCODE_TEST_VERSION")?.let { assertEquals(it, registration.version) }
            return ProcessHandle.of(registration.pid).orElseThrow().also { listeners.add(it) }
        }
        try {
            server.ensureStarted()
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
            while (server.currentStatus() !is ServerStatus.Running && System.nanoTime() < deadline) Thread.sleep(50)
            assertTrue(server.currentStatus().toString(), server.currentStatus() is ServerStatus.Running)
            val original = listener()
            assertEquals("random", server.transport.request("GET", "/config").data.asObjectOrNull().obj("websearch").str("provider"))
            val lease = ServerOwnership.record(root.resolve("servers/varro-opencode-server-${settings.serverPort}.json"))!!
            val runtime = java.nio.file.Path.of(lease.str("configPath")!!)
            val owner = Files.readString(runtime.parent.resolve("owner.json"))
            Files.delete(runtime)
            server.transport.request("POST", "/global/dispose")
            assertTrue(Files.isRegularFile(runtime))
            assertEquals(owner, Files.readString(runtime.parent.resolve("owner.json")))
            assertTrue(server.transport.request("GET", "/agent").data.asArrayOrNull()!!.any { it.asObjectOrNull().str("name") == "ask" })
            for (enabled in listOf(false, true)) {
                settings.chatEnableAskAgent = enabled
                val updated = java.util.concurrent.CompletableFuture<Unit>()
                server.updateAskAgentEnabled({ updated.complete(Unit) }, { updated.completeExceptionally(IllegalStateException(it)) })
                updated.get(15, TimeUnit.SECONDS)
                val agents = server.transport.request("GET", "/agent").data.asArrayOrNull()!!
                assertEquals(enabled, agents.any { it.asObjectOrNull().str("name") == "ask" })
            }
            assertEquals(original.pid(), listener().pid())
            val preference = workspace.resolve("opencode.json")
            Files.writeString(preference, "{\"websearch\":false}")
            server.transport.request("POST", "/global/dispose")
            assertEquals(false, server.transport.request("GET", "/config").data.asObjectOrNull().bool("websearch"))
            Files.delete(preference)
            server.transport.request("POST", "/global/dispose")
            assertEquals("random", server.transport.request("GET", "/config").data.asObjectOrNull().obj("websearch").str("provider"))
            assertEquals("preserved", server.withStoppedServer {
                assertFalse(original.isAlive)
                assertEquals(OpenCodeServer.RestartOutcome.BUSY, server.restart(false))
                assertThrows(IllegalStateException::class.java) { server.withStoppedServer { error("Must not enter") } }
                "preserved"
            })
            assertTrue(server.transport.checkHealth())
            val replacement = listener()
            assertNotEquals(original.pid(), replacement.pid())
            val failure = assertThrows(IllegalStateException::class.java) {
                server.withStoppedServer { assertFalse(replacement.isAlive); error("Fixture maintenance failed") }
            }
            assertEquals("Fixture maintenance failed", failure.message)
            assertTrue(server.transport.checkHealth()); listener()
        } finally {
            runCatching { listener() }
            server.dispose()
            listeners.filter { it.isAlive }.forEach { handle ->
                handle.destroy()
                runCatching { handle.onExit().get(10, TimeUnit.SECONDS) }
                if (handle.isAlive) { handle.destroyForcibly(); handle.onExit().get(5, TimeUnit.SECONDS) }
            }
        }
    }

    @Test fun `managed private service survives Desktop registration and a second editor reload`() {
        val binary = System.getenv("VARRO_OPENCODE_TEST_BINARY")
        assumeTrue("Set VARRO_OPENCODE_TEST_BINARY to a released v2 CLI", !binary.isNullOrBlank())
        val root = temporary.newFolder().toPath()
        val workspace = Files.createDirectory(root.resolve("workspace"))
        val environment = System.getenv().filterKeys { it.equals("PATH", true) || it.equals("SystemRoot", true) } + mapOf(
            "HOME" to root.toString(), "USERPROFILE" to root.toString(), "LOCALAPPDATA" to root.resolve("local").toString(),
            "APPDATA" to root.resolve("appdata").toString(), "TMPDIR" to root.toString(), "TEMP" to root.toString(),
            "XDG_CONFIG_HOME" to root.resolve("config").toString(), "XDG_DATA_HOME" to root.resolve("data").toString(),
            "XDG_STATE_HOME" to root.resolve("global-state").toString(), "XDG_CACHE_HOME" to root.resolve("cache").toString(),
            "OPENCODE_DB" to root.resolve("fixture.db").toString(), "VARRO_TEST_STATE_ROOT" to root.toString(),
        )
        val cli = OpenCodeCli({ binary!! }, { workspace.toString() }, environment)
        assumeTrue("The managed service fixture requires v2", cli.readInstalledVersion()?.startsWith("2.") == true)
        val port = ServerSocket(0).use { it.localPort }
        val managed = OpenCodeProcess(cli, { port }, { workspace.toString() }, serverStateDirectory = root.resolve("servers"))
        val url = "http://127.0.0.1:$port"
        val transport = OpenCodeTransport({ url }, { workspace.toString() }, { ServerStatus.Stopped }, { false }, {}, {},
            managed::authorization, root.resolve("annotations"))
        val callbacks = object : ProcessLaunchCallbacks {
            override fun onStdout(text: String) {}
            override fun onStderr(text: String) {}
            override fun onExit(exitCode: Int) {}
        }
        var desktop: Process? = null
        var desktopReader: Thread? = null
        fun startManaged() {
            assertTrue(managed.beginLaunch())
            try {
                managed.launch(callbacks)
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
                var ready = false
                while (!ready && managed.isRunning && System.nanoTime() < deadline) {
                    if (managed.refreshLaunchCredentials()) ready = managed.launchHealthMatches(transport.readHealthInfo(1000) { false })
                    if (!ready) Thread.sleep(50)
                }
                assertTrue(managed.output, ready)
                assertTrue(managed.confirmOwnership())
            } finally { managed.endLaunch() }
        }
        try {
            startManaged()
            val privateFile = root.resolve("servers/opencode-service/opencode/service.json")
            val privateRegistration = OpenCodeConnection.registration(privateFile)!!
            System.getenv("VARRO_OPENCODE_TEST_VERSION")?.let { assertEquals(it, privateRegistration.version) }
            assertEquals(url, privateRegistration.url)
            assertFalse(managed.launchHealthMatches(HealthInfo(true, privateRegistration.version, privateRegistration.pid + 1)))
            assertFalse(managed.launchHealthMatches(HealthInfo(true, "${privateRegistration.version}-mismatch", privateRegistration.pid)))
            assertFalse(Files.exists(OpenCodeConnection.serviceFile(environment)))
            val lease = root.resolve("servers/varro-opencode-server-$port.json")
            val original = Files.readString(lease)
            val desktopPort = ServerSocket(0).use { it.localPort }
            desktop = ProcessBuilder(System.getenv("VARRO_OPENCODE_DESKTOP_TEST_BINARY") ?: binary!!,
                "serve", "--service", "--port", desktopPort.toString()).directory(workspace.toFile()).redirectErrorStream(true).apply {
                environment().clear(); environment().putAll(environment)
            }.start()
            val desktopProcess = desktop
            desktopReader = Thread { desktopProcess.inputStream.use { it.transferTo(java.io.OutputStream.nullOutputStream()) } }.apply { isDaemon = true; start() }
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
            var desktopRegistration: OpenCodeConnection.Registration? = null
            while (desktopRegistration == null && desktopProcess.isAlive && System.nanoTime() < deadline) {
                desktopRegistration = OpenCodeConnection.registration(environment)
                if (desktopRegistration == null) Thread.sleep(50)
            }
            assertNotNull("Desktop fixture did not register", desktopRegistration)
            assertNotEquals(privateRegistration.pid, desktopRegistration!!.pid)
            assertEquals("http://127.0.0.1:$desktopPort", desktopRegistration.url)
            val desktopOriginal = Files.readString(OpenCodeConnection.serviceFile(environment))
            assertTrue(transport.checkHealth())
            assertEquals(original, Files.readString(lease))

            val reloaded = OpenCodeProcess(cli, { port }, { workspace.toString() }, serverStateDirectory = root.resolve("servers"))
            assertTrue(reloaded.restoreConnection())
            assertFalse(reloaded.canProbeUnregisteredService)
            assertEquals(listOf(privateRegistration), reloaded.serviceRegistrations(allowGlobal = true))
            assertEquals(managed.authorization(), reloaded.authorization())
            reloaded.disconnect()

            val savedLease = root.resolve("saved-lease.json")
            Files.move(lease, savedLease)
            try {
                val markerReload = OpenCodeProcess(cli, { port }, { workspace.toString() }, serverStateDirectory = root.resolve("servers"))
                assertTrue(markerReload.restoreConnection())
                assertFalse(markerReload.canProbeUnregisteredService)
                assertEquals(listOf(privateRegistration), markerReload.serviceRegistrations(allowGlobal = true))
                assertEquals(managed.authorization(), markerReload.authorization())
                markerReload.disconnect()
            } finally { Files.move(savedLease, lease) }

            managed.stop()
            startManaged()
            assertTrue(desktopProcess.isAlive)
            assertEquals(desktopOriginal, Files.readString(OpenCodeConnection.serviceFile(environment)))
            assertTrue(transport.checkHealth())

            // A CLI replacement can move ports while retaining the private service password.
            val retiredRegistration = OpenCodeConnection.registration(privateFile)!!
            val retiredListener = ProcessHandle.of(retiredRegistration.pid).orElseThrow()
            retiredListener.destroy()
            retiredListener.onExit().get(10, TimeUnit.SECONDS)
            managed.disconnect()
            val replacementPort = ServerSocket(0).use { it.localPort }
            val replacementUrl = "http://127.0.0.1:$replacementPort"
            val replacement = ProcessBuilder(binary!!, "serve", "--service", "--port", replacementPort.toString())
                .directory(workspace.toFile()).redirectErrorStream(true).apply {
                    environment().clear()
                    environment().putAll(environment + ("XDG_STATE_HOME" to root.resolve("servers/opencode-service").toString()))
                }.start()
            val replacementReader = Thread { replacement.inputStream.use { it.transferTo(java.io.OutputStream.nullOutputStream()) } }
                .apply { isDaemon = true; start() }
            val recovered = OpenCodeProcess(cli, { port }, { workspace.toString() }, serverStateDirectory = root.resolve("servers"))
            try {
                val replacementDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
                var registration: OpenCodeConnection.Registration? = null
                while (registration == null && replacement.isAlive && System.nanoTime() < replacementDeadline) {
                    registration = OpenCodeConnection.registration(privateFile)?.takeIf { it.url == replacementUrl }
                    if (registration == null) Thread.sleep(50)
                }
                assertNotNull("Replacement did not publish private service credentials", registration)
                assertEquals(retiredRegistration.password, registration!!.password)
                recovered.adoptPort(replacementPort)
                recovered.adoptService(registration)
                assertFalse(recovered.isCredentialOnly)
                assertEquals(registration.pid, recovered.registeredPid)
                assertTrue(recovered.refreshOwnership())
                val replacementLease = ServerOwnership.record(lease)!!
                assertEquals(replacementPort, replacementLease.get("port").asInt)
                assertFalse(replacementLease.has("configPath"))
                assertFalse(Files.exists(root.resolve("servers/varro-opencode-server-$replacementPort.json")))
                val follower = OpenCodeProcess(cli, { port }, { workspace.toString() }, serverStateDirectory = root.resolve("servers"))
                assertTrue(follower.restoreConnection())
                assertEquals(replacementPort, follower.port)
                assertEquals(recovered.authorization(), follower.authorization())
                assertFalse(follower.refreshOwnership())
                follower.disconnect()
                recovered.stop()
                assertTrue(replacement.waitFor(10, TimeUnit.SECONDS))
                assertTrue(desktopProcess.isAlive)
                assertEquals(desktopOriginal, Files.readString(OpenCodeConnection.serviceFile(environment)))
                // Inspect and stop only this fixture's separately registered global service.
                // Its HOME/XDG roots and database remain isolated even when the observer exercises
                // the default-database admission branch with OPENCODE_DB omitted from its inputs.
                val observer = OutdatedServiceMonitor(environment - "OPENCODE_DB", { "99.0.0" },
                    { "http://127.0.0.1:$replacementPort" to registration.pid }, { false })
                val observation = observer.refresh()
                assertEquals("outdated", observation.state)
                assertEquals(desktopRegistration.pid, observation.pid)
                assertEquals("stopped", observer.stop(observation))
                assertTrue(desktopProcess.waitFor(10, TimeUnit.SECONDS))
            } finally {
                runCatching { recovered.stop() }
                replacement.destroy()
                if (!replacement.waitFor(5, TimeUnit.SECONDS)) { replacement.destroyForcibly(); replacement.waitFor(5, TimeUnit.SECONDS) }
                replacementReader.join(1000)
                OpenCodeConnection.forget(replacementUrl)
            }
        } finally {
            try { managed.stop() } finally {
                managed.endLaunch()
                desktop?.let { process ->
                    process.destroy()
                    if (!process.waitFor(5, TimeUnit.SECONDS)) { process.destroyForcibly(); process.waitFor(5, TimeUnit.SECONDS) }
                }
                desktopReader?.join(1000)
                transport.dispose()
                OpenCodeConnection.forget(url)
            }
        }
    }
}
