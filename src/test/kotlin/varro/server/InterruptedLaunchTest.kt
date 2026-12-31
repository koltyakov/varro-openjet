package varro.server

import org.junit.After
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import varro.protocol.*
import varro.settings.VarroSettings
import java.net.ServerSocket
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.TimeUnit

/** A project or IDE that ends while OpenCode is starting must not leave a server that nobody manages. */
class InterruptedLaunchTest {
    @JvmField @Rule val temporary = TemporaryFolder()
    private val port = ServerSocket(0).use { it.localPort }
    private val started = mutableSetOf<ProcessHandle>()
    private lateinit var root: Path
    private val state get() = root.resolve("servers")
    private val lease get() = state.resolve("varro-opencode-server-$port.json")
    private val claim get() = Path.of("$lease.claim")
    private val credentials get() = Path.of("$lease.credentials")
    private val registration get() = OpenCodeConnection.registration(state.resolve("opencode-service/opencode/service.json"))

    @Before fun prepare() {
        assumeTrue(Files.isExecutable(Path.of("/bin/sh")))
        root = temporary.newFolder().toPath()
    }

    @After fun stopServers() {
        started.forEach { it.destroyForcibly() }
        OpenCodeConnection.forget("http://127.0.0.1:$port")
    }

    private val environment get() = mapOf("PATH" to "/usr/bin:/bin", "HOME" to root.toString(), "TMPDIR" to root.toString(),
        "XDG_STATE_HOME" to root.resolve("state").toString(), "VARRO_TEST_STATE_ROOT" to root.toString())

    private fun server(command: Path) = OpenCodeServer(VarroSettings().apply {
        serverCommand = command.toString(); serverPort = port; serverAutoUpdate = false; chatEnableAskAgent = false
    }, serverStateDirectory = state, cliEnvironment = environment) { root.toString() }

    private fun <T : Any> await(description: String, seconds: Long = 20, read: () -> T?): T {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds)
        while (System.nanoTime() < deadline) { read()?.let { return it }; Thread.sleep(20) }
        throw AssertionError("Timed out waiting for $description")
    }

    private fun launchedPid(): ProcessHandle? = runCatching { Json.parse(Files.readString(claim)).asObjectOrNull().obj("launch").long("pid") }
        .getOrNull()?.let { ProcessHandle.of(it).orElse(null) }?.also(started::add)

    @Test fun `closing the project stops a server that is still starting`() {
        val server = server(FakeOpenCode.command(root, healthy = false))
        server.ensureStarted()
        val child = await("the launch") { launchedPid() }
        server.dispose()
        assertFalse("The unconfirmed server must end with the project", child.isAlive)
        assertFalse(Files.exists(claim))
        assertFalse(Files.exists(credentials))
        assertFalse(Files.exists(lease))
    }

    @Test fun `an interrupted confirmation stops the server instead of only saving its credentials`() {
        val command = FakeOpenCode.command(root)
        val cli = OpenCodeCli(configuredCommand = { command.toString() }, workingDirectory = { root.toString() }, environment = environment)
        val process = OpenCodeProcess(cli, { port }, { root.toString() }, serverStateDirectory = state, automaticPort = { false })
        assertTrue(process.beginLaunch())
        val child = process.launch(object : ProcessLaunchCallbacks {
            override fun onStdout(text: String) = Unit
            override fun onStderr(text: String) = Unit
            override fun onExit(exitCode: Int) = Unit
        }).process.toHandle().also(started::add)
        await("the service registration") { registration }
        assertTrue(process.refreshLaunchCredentials())

        Thread.currentThread().interrupt()
        try {
            assertFalse(runCatching { process.confirmOwnership { true } }.getOrDefault(false))
            // Disposal lets go of the connection while the start thread is still unwinding.
            process.disconnect()
            Thread.currentThread().interrupt()
            process.stop(1_000)
            process.endLaunch()
            assertTrue("The interrupt must be passed on", Thread.currentThread().isInterrupted)
        } finally { Thread.interrupted() }
        assertFalse(child.isAlive)
        assertFalse(Files.exists(credentials))
        assertFalse("An interrupted thread must still release its claim", Files.exists(claim))
    }

    /** The dead IDE saved the PID, but neither the start identity nor a lease. */
    private fun orphan(command: Path): ProcessHandle {
        val service = state.resolve("opencode-service")
        val orphan = ProcessBuilder(command.toString(), "serve", "--service", "--port", "$port").apply {
            environment().putAll(mapOf("XDG_STATE_HOME" to service.toString(), "OPENCODE_SERVER_PASSWORD" to "orphan-password"))
        }.start().toHandle().also(started::add)
        assertEquals(orphan.pid(), await("the orphan") { registration }.pid)
        Files.setPosixFilePermissions(state, PosixFilePermissions.fromString("rwx------"))
        val deadHost = ProcessBuilder("/usr/bin/true").start().also { it.waitFor() }.pid()
        Files.writeString(claim, Json.stringify(Json.obj("version" to 1, "host" to "dead-host", "hostPid" to deadHost,
            "hostBirthIdentity" to "dead", "createdAt" to orphan.info().startInstant().get().toEpochMilli(),
            "launch" to Json.obj("port" to port, "owner" to "interrupted-launch", "pid" to orphan.pid()))))
        Files.setPosixFilePermissions(claim, PosixFilePermissions.fromString("rw-------"))
        return orphan
    }

    @Test fun `a server left by a dead IDE is replaced before anything connects to it`() {
        val command = FakeOpenCode.command(root)
        val orphan = orphan(command)
        val server = server(command)
        try {
            server.ensureStarted()
            await("the replacement") { server.currentStatus() as? ServerStatus.Running }
            val replacement = registration!!.pid.also { started.add(ProcessHandle.of(it).orElseThrow()) }
            assertFalse(orphan.isAlive)
            assertNotEquals(orphan.pid(), replacement)
            assertTrue("The replacement must be managed", server.isManaged())
            assertEquals(replacement, ServerOwnership.record(lease)!!.long("pid"))
        } finally { server.dispose() }
    }

    @Test fun `windows opened together share one replacement for a server left by a dead IDE`() {
        val command = FakeOpenCode.command(root)
        val orphan = orphan(command)
        val windows = listOf(server(command), server(command))
        try {
            windows.forEach { it.ensureStarted() }
            for (window in windows) await("both windows") { window.currentStatus() as? ServerStatus.Running }
            val replacement = registration!!.pid.also { started.add(ProcessHandle.of(it).orElseThrow()) }
            assertFalse(orphan.isAlive)
            assertEquals(replacement, ServerOwnership.record(lease)!!.long("pid"))
            windows.forEach { assertEquals("Each window must have connected to the replacement", replacement, it.readVersionInfo()?.processId) }
            assertFalse(Files.exists(claim))
        } finally { windows.forEach { it.dispose() } }
    }
}
