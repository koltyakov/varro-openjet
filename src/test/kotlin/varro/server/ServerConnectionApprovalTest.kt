package varro.server

import com.intellij.credentialStore.Credentials
import com.sun.net.httpserver.HttpServer
import org.junit.After
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import varro.server.OpenCodeServer.ConnectionRequest
import varro.settings.VarroSettings
import varro.store.VarroStore
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

/** Runs the real startup and transport against servers whose owner is another user or unknown. */
class ServerConnectionApprovalTest {
    @JvmField @Rule val temporary = TemporaryFolder()
    private val requests = CopyOnWriteArrayList<String>()
    private val asked = CopyOnWriteArrayList<ConnectionRequest>()
    private val servers = mutableListOf<OpenCodeServer>()
    private val streams = CopyOnWriteArrayList<com.sun.net.httpserver.HttpExchange>()
    private var password: String? = null
    private val store = VarroStore()
    @Volatile private var account = ServerAccount.UNKNOWN
    @Volatile private var answer: (() -> Boolean) -> ConnectionConsent = { ConnectionConsent.CANCEL }
    private val endpoint = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        executor = java.util.concurrent.Executors.newCachedThreadPool { Thread(it).apply { isDaemon = true } }
        createContext("/") { exchange ->
            requests.add(exchange.requestURI.path + if (exchange.requestHeaders.containsKey("Authorization")) " authorized" else "")
            if (password != null && exchange.requestHeaders.getFirst("Authorization") != OpenCodeConnection.authorization(password!!, "user")) {
                exchange.sendResponseHeaders(401, -1)
                exchange.close()
            } else if (exchange.requestURI.path == "/api/event") {
                exchange.responseHeaders.add("Content-Type", "text/event-stream")
                exchange.sendResponseHeaders(200, 0)
                exchange.responseBody.flush()
                streams.add(exchange)
            } else {
                val body = """{"healthy":true,"version":"2.7.0","pid":12345,"data":[]}""".toByteArray()
                exchange.responseHeaders.add("Content-Type", "application/json")
                exchange.sendResponseHeaders(200, body.size.toLong())
                exchange.responseBody.use { it.write(body) }
            }
        }
        start()
    }
    private val port = endpoint.address.port

    @After fun stop() {
        servers.forEach { it.dispose() }
        endpoint.stop(0)
        OpenCodeConnection.forget("http://127.0.0.1:$port")
    }

    /** One IDE session of the project whose workspace file is [store]. */
    private fun open(configure: VarroSettings.() -> Unit = {}, environment: Map<String, String> = System.getenv(), state: Path? = null) =
        OpenCodeServer(VarroSettings().apply { serverAutoStart = false; serverPort = port; serverCommand = "/missing/opencode"; configure() },
            serverStateDirectory = state, cliEnvironment = environment) { null }.also { server ->
            servers.add(server)
            server.accounts = object : ProcessIdentity() {
                override fun listeners(port: Int) = when (account.kind) {
                    ServerAccount.Kind.UNKNOWN -> if (account.timedOut) setOf(7L) else if (port == this@ServerConnectionApprovalTest.port) emptySet() else super.listeners(port)
                    else -> setOf(account.pid!!)
                }
                override fun startedAt(pid: Long) = if (pid == account.pid) account.startedAt else super.startedAt(pid)
                override fun account(pid: Long) = if (pid == account.pid) Account(account.kind == ServerAccount.Kind.SAME_USER, account.identity, account.timedOut) else super.account(pid)
            }.let(::ServerAccountInspector)
            server.trustedServers = TrustedServers({ store.trustedServers }, { store.trustedServers = it })
            server.confirmConnection = { request, obsolete -> asked.add(request); answer(obsolete) }
        }

    private fun <T : Any> await(description: String, read: () -> T?): T {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
        while (System.nanoTime() < deadline) { read()?.let { return it }; Thread.sleep(20) }
        throw AssertionError("Timed out waiting for $description")
    }

    private fun OpenCodeServer.connect(): OpenCodeServer {
        ensureStarted()
        await("a connection") { currentStatus() as? ServerStatus.Running }
        return this
    }
    private fun OpenCodeServer.fail(): ServerStatus.Error { ensureStarted(); return await("an error") { currentStatus() as? ServerStatus.Error } }

    private val otherUser = ServerAccount(ServerAccount.Kind.DIFFERENT_USER, "7:birth:502", 7, "502", 1)

    @Test fun `an approved server connects attach-only and is asked about once per connection`() {
        for (owner in listOf(ServerAccount.UNKNOWN, otherUser)) {
            asked.clear()
            account = owner
            answer = { ConnectionConsent.CONNECT }
            val server = open().connect()
            assertEquals(listOf(ConnectionRequest(owner, server.url(), canRemember = true, canStartOwn = false)), asked.toList())
            server.transport.request("GET", "/agent")
            assertTrue(server.isAttachOnly())
            assertEquals(OpenCodeServer.RestartOutcome.NOT_MANAGED, server.restart(force = true))
            assertEquals(1, asked.size)
            assertTrue(store.trustedServers.isEmpty())
            open().connect()
            assertEquals("The next session asks again", 2, asked.size)
        }
    }

    @Test fun `a rejected server gets no request and a restart asks again`() {
        val server = open()
        assertTrue(server.fail().message.contains("not approved"))
        assertThrows(ConnectionNotApprovedException::class.java) { server.transport.request("GET", "/session") }
        assertEquals("Only the health check may reach it", setOf("/api/info"), requests.toSet())
        Thread.sleep(3_500)
        assertEquals("Recovery must not ask by itself", 1, asked.size)

        answer = { ConnectionConsent.CONNECT }
        server.restart(force = false)
        await("the approved connection") { server.currentStatus() as? ServerStatus.Running }
        assertEquals(2, asked.size)
    }

    @Test fun `a refused server is asked about again only for an action of the user`() {
        val server = open()
        server.fail()
        await("the end of the first attempt") { runCatching { server.awaitStartup {} }.exceptionOrNull() }
        repeat(3) { server.ensureStarted() }
        Thread.sleep(500)
        assertEquals("Implicit starts respect the refusal", 1, asked.size)

        server.ensureStarted(askAgain = true)
        assertThrows(IllegalStateException::class.java) { server.awaitStartup {} }
        assertEquals("One action asks once", 2, asked.size)

        answer = { ConnectionConsent.CONNECT }
        server.ensureStarted(askAgain = true)
        server.awaitStartup {}
        assertTrue(server.currentStatus() is ServerStatus.Running)
        assertEquals(3, asked.size)
        server.ensureStarted(askAgain = true)
        assertEquals(3, asked.size)
    }

    @Test fun `an owner lookup that timed out offers no saved choice`() {
        store.trustedServers = listOf("http://127.0.0.1:$port unknown")
        account = ServerAccount(ServerAccount.Kind.UNKNOWN, pid = 7, startedAt = 1, timedOut = true)
        answer = { ConnectionConsent.CHECK_AGAIN.also { account = otherUser; answer = { ConnectionConsent.CANCEL } } }
        open().fail()
        assertEquals(listOf(true to false, false to true), asked.map { it.account.timedOut to it.canRemember })
    }

    @Test fun `always connect is remembered for this workspace until it is forgotten`() {
        answer = { ConnectionConsent.TRUST }
        open().connect().dispose()
        assertEquals(listOf("http://127.0.0.1:$port unknown"), store.trustedServers)

        // The next IDE session loads the saved workspace file.
        answer = { ConnectionConsent.CANCEL }
        val saved = VarroStore.StoreState().also { it.trustedServers = store.state.trustedServers }
        store.loadState(saved)
        val server = open().connect()
        assertEquals(1, asked.size)
        // A restarted container drops the stream.
        val opened = await("the event stream") { streams.size.takeIf { it > 0 } }
        await("a healthy stream") { (server.currentStatus() as? ServerStatus.Running)?.takeIf { it.eventStream == EventStreamState.HEALTHY } }
        streams.forEach { runCatching { it.close() } }
        await("the reconnected stream") { streams.size.takeIf { it > opened } }
        assertEquals(1, asked.size)

        server.forgetTrustedServers()
        assertTrue(store.trustedServers.isEmpty())
        assertThrows(ConnectionNotApprovedException::class.java) { server.transport.request("GET", "/agent") }
        assertEquals(2, asked.size)
        await("the ended connection") { server.currentStatus() as? ServerStatus.Error }

        // Another project has its own workspace file.
        store.loadState(VarroStore.StoreState())
        open().fail()
        assertEquals(3, asked.size)
    }

    @Test fun `a dropped connection to an unknown owner asks again and a rejection ends it`() {
        answer = { ConnectionConsent.CONNECT }
        val server = open().connect()
        await("a healthy stream") { (server.currentStatus() as? ServerStatus.Running)?.takeIf { it.eventStream == EventStreamState.HEALTHY } }
        answer = { ConnectionConsent.CANCEL }
        streams.forEach { runCatching { it.close() } }
        val error = await("the rejection") { server.currentStatus() as? ServerStatus.Error }
        assertTrue(error.message.contains("not approved"))
        Thread.sleep(1_500)
        assertEquals("A rejection must not start a retry loop", 2, asked.size)
    }

    @Test fun `credentials are not sent or requested before approval`() {
        password = "secret"
        var prompts = 0
        val environment = System.getenv() + ("OPENCODE_SERVER_PASSWORD" to "from-environment")
        fun authentication() = OpenCodeServerAuthentication(read = { Credentials("user", "secret") }, save = { _, _ -> },
            prompt = { _, _ -> prompts++; null })
        val rejected = open(environment = environment).apply { authentication = authentication() }
        assertTrue(rejected.fail().message.contains("not approved"))
        assertTrue(requests.toString(), requests.none { it.endsWith("authorized") })
        assertEquals(0, prompts)

        answer = { ConnectionConsent.CONNECT }
        open(environment = environment).apply { authentication = authentication() }.connect()
        assertTrue(requests.any { it.endsWith("authorized") })
        assertEquals(2, asked.size)
    }

    @Test fun `closing the project ends a pending question`() {
        val obsolete = java.util.concurrent.CompletableFuture<Boolean>()
        answer = { isObsolete ->
            try { while (!isObsolete()) Thread.sleep(20) } catch (_: InterruptedException) { }
            obsolete.complete(isObsolete())
            ConnectionConsent.TRUST
        }
        val server = open()
        server.ensureStarted()
        await("the question") { asked.firstOrNull() }
        server.dispose()
        assertTrue(obsolete.get(5, TimeUnit.SECONDS))
        assertTrue(store.trustedServers.isEmpty())
    }

    @Test fun `an automatic port is never remembered`() {
        answer = { ConnectionConsent.TRUST }
        store.trustedServers = listOf("http://127.0.0.1:$port unknown")
        // Only a fixed port, or attaching without automatic startup, always means the same address.
        val automatic = OpenCodeServer(VarroSettings().apply { serverAutoStart = true; serverPort = 0 }) { null }.also(servers::add)
        automatic.trustedServers = TrustedServers({ store.trustedServers }, { store.trustedServers = it })
        val rememberable = OpenCodeServer::class.java.getDeclaredMethod("rememberableServers").apply { isAccessible = true }
        assertNull(rememberable.invoke(automatic))
        assertNotNull(rememberable.invoke(open()))
        assertNotNull(rememberable.invoke(open({ serverAutoStart = true })))
    }

    @Test fun `with an automatic port the user can start their own server instead`() {
        assumeTrue(Files.isExecutable(Path.of("/bin/sh")))
        val root = temporary.newFolder().toPath()
        val command = FakeOpenCode.command(root)
        val environment = mapOf("PATH" to "/usr/bin:/bin", "HOME" to root.toString(), "TMPDIR" to root.toString(),
            "XDG_STATE_HOME" to root.resolve("state").toString(), "VARRO_TEST_STATE_ROOT" to root.toString())
        // The default port may be in use on this computer, so the fixture's port takes its place.
        val server = open({ serverAutoStart = true; serverPort = 0; serverCommand = command.toString(); serverAutoUpdate = false; chatEnableAskAgent = false },
            environment, root.resolve("servers"))
        val process = OpenCodeServer::class.java.getDeclaredField("process").apply { isAccessible = true }.get(server)
        OpenCodeProcess::class.java.getDeclaredField("configuredPort").apply { isAccessible = true }.set(process, { port })
        answer = { ConnectionConsent.OWN_SERVER }
        try {
            server.connect()
            assertEquals(1, asked.size)
            assertTrue(asked[0].canStartOwn)
            assertFalse(asked[0].canRemember)
            assertNotEquals("http://127.0.0.1:$port", server.url())
            assertTrue(server.isManaged())
            assertFalse(server.isAttachOnly())
            assertEquals(OpenCodeServer.RestartOutcome.RESTARTED, server.restart(force = true))
            await("the restarted server") { server.currentStatus() as? ServerStatus.Running }
            assertEquals("Varro's own server needs no approval", 1, asked.size)
        } finally {
            server.dispose()
            ProcessHandle.allProcesses().filter { it.info().commandLine().orElse("").contains(root.toString()) }.forEach { it.destroyForcibly() }
        }
    }
}
