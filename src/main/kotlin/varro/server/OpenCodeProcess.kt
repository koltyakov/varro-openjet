package varro.server

import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.execution.process.OSProcessHandler
import com.intellij.execution.process.ProcessEvent
import com.intellij.execution.process.ProcessListener
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.util.Key
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/** Callbacks the lifecycle coordinator installs on a launched process. */
interface ProcessLaunchCallbacks {
    fun onStdout(text: String)
    fun onStderr(text: String)
    fun onExit(exitCode: Int)
}

/**
 * Owns the `opencode serve` child process.
 *
 * Coordinates ownership with other Varro products through shared per-user leases.
 */
class OpenCodeProcess(
    private val cli: OpenCodeCli,
    private val configuredPort: () -> Int,
    private val workspaceCwd: () -> String?,
    private val askAgentEnabled: () -> Boolean = { false },
    serverStateDirectory: java.nio.file.Path? = null,
    private val automaticPort: () -> Boolean = { true },
) {
    private val log = logger<OpenCodeProcess>()

    private val currentPort = AtomicInteger(0)
    private val portRetries = AtomicInteger(0)
    private val portInUseDetected = AtomicBoolean(false)
    private val handler = AtomicReference<OSProcessHandler?>(null)
    private val managed = AtomicBoolean(false)
    private val capturedOutput = AtomicReference("")
    private val askAgentConfig = AskAgentConfig(cli.serverEnvironment(), workspaceCwd)
    private val ownership by lazy {
        if (serverStateDirectory == null) ServerOwnership(configuredPort())
        else ServerOwnership(configuredPort(), serverStateDirectory, serverStateDirectory)
    }
    @Volatile private var ownershipRegistered = false
    @Volatile private var serverPassword: String? = null
    @Volatile private var serverUsername = "opencode"
    private var credentialPort = 0
    private val services = OpenCodeServiceRouting(cli.serverEnvironment(), serverStateDirectory ?: ServerOwnership.sharedDirectory())
    private var v2Launch = false
    private var launchRegistration: OpenCodeConnection.Registration? = null

    fun restoreConnection(isCancelled: () -> Boolean = { false }): Boolean {
        val requestedPort = configuredPort().takeUnless { automaticPort() }
        val connection = ownership.connection(port = requestedPort, scanOtherKeys = false, isCancelled = isCancelled) ?: return false
        connection.let { (port, password, username) ->
            adoptPort(port)
            services.rememberVerified(ownership.registeredPid, port)
            val servicePassword = if (password == null) services.registrations("http://127.0.0.1:$port").firstOrNull {
                it.url == "http://127.0.0.1:$port" && it.pid == ownership.registeredPid
            }?.password else null
            val savedPassword = password ?: servicePassword
            if (savedPassword != null) {
                credentialPort = port
                serverPassword = savedPassword
                serverUsername = username
                OpenCodeConnection.register("http://127.0.0.1:$port", savedPassword, username)
            }
        }
        return true
    }

    fun restoreDiscoveredOwnership(password: String, isCancelled: () -> Boolean = { false }) {
        credentialPort = port
        serverPassword = password
        serverUsername = "opencode"
        ownership.connection(port, password, recoverReplacement = true, isCancelled = isCancelled)?.let { connection ->
            if (ownership.replacementRecovered) {
                // The replacement never inherited this host's injected configuration or child handle.
                handler.set(null)
                ownershipRegistered = false
                managed.set(false)
                askAgentConfig.close()
            }
            connection.password?.let {
                serverPassword = it
                serverUsername = connection.username
                OpenCodeConnection.register("http://127.0.0.1:$port", it, connection.username)
            }
        }
    }

    internal val canProbeUnregisteredService: Boolean get() = !services.privateSelected
    internal fun serviceRegistrations(allowGlobal: Boolean) = services.registrations(
        targetUrl = configuredPort().takeUnless { automaticPort() }?.let { "http://127.0.0.1:$it" },
        privateOnly = services.privateSelected || !allowGlobal,
    )

    internal fun adoptService(registration: OpenCodeConnection.Registration, isCancelled: () -> Boolean = { false }) {
        services.rememberVerified(registration)
        restoreDiscoveredOwnership(registration.password, isCancelled)
    }

    fun verifyConnection(reconnect: Boolean = false) = ownership.verifyConnection(port, reconnect)
    val isCredentialOnly: Boolean get() = ownership.credentialOnly
    val registeredPid: Long? get() = ownership.registeredPid
    internal val registeredListener: Long? get() = ownership.registeredListener(port)

    /** Checks the private credentials again. They prove a Varro server whose process cannot be inspected. */
    internal fun verifySavedCredentials(): Boolean = isCredentialOnly && runCatching { verifyConnection(reconnect = true) }.isSuccess
    internal val holdsLaunchClaim: Boolean get() = ownership.holdsLaunchClaim
    fun registrationChanged(): Boolean = ownership.registrationChanged()
    fun beginLaunch(): Boolean = ownership.beginLaunch()
    internal fun interruptedLaunch() = ownership.interruptedLaunch()
    fun endLaunch() = ownership.endLaunch()
    internal fun sharedFailure() = ownership.failure()
    internal fun replacementEvidence() = ownership.replacementEvidence()
    internal fun recordFailure(value: ServerOwnership.Failure) = ownership.recordFailure(value)
    internal fun resetFailure() = ownership.resetFailure()

    fun refreshOwnership(takeover: Boolean = false): Boolean = ownership.refresh(port, takeover,
        serverPassword?.takeIf { credentialPort == port }, serverUsername).also { managed.set(it) }

    internal fun recheckCredentialOwnership(isCancelled: () -> Boolean): Boolean {
        if (!ownership.recheckAttachment(port, isCancelled)) return false
        refreshOwnership()
        return true
    }

    fun confirmOwnership(isCancelled: () -> Boolean = { false }): Boolean {
        val pid = handler.get()?.process?.pid() ?: return false
        val registered = runCatching { ownership.register(port, pid, serverPassword, serverUsername, askAgentConfig.ownedPath) }
        ownershipRegistered = registered.getOrDefault(false)
        managed.set(ownershipRegistered)
        if (ownershipRegistered) return true
        // Closing the project interrupts registration. Saved credentials would keep a server that nobody manages.
        if (isCancelled()) return false
        val password = serverPassword
        if (password != null && ownership.retainConnection(port, password, serverUsername)) {
            handler.set(null)
            log.warn("Connected with verified OpenCode credentials without process ownership; lifecycle operations are disabled")
            return true
        }
        registered.getOrThrow()
        return false
    }

    fun disconnect() {
        ownership.relinquish()
        // An unconfirmed child stays with the thread that is starting it, which stops it.
        if (isRunning && !ownershipRegistered) return
        managed.set(false)
        handler.set(null)
        ownershipRegistered = false
    }

    fun updateAskAgent(): Boolean = isManaged && askAgentConfig.rewrite(askAgentEnabled())
    internal fun needsRuntimeConfigRecovery(): Boolean = isManaged && askAgentEnabled() &&
        askAgentConfig.shouldRestoreAsk() && ownership.needsRuntimeConfigRecovery()
    internal fun <T> withLaunchClaim(action: () -> T): T = ownership.withLaunchClaim(action)

    internal fun reconcileInjectedDefaults() {
        if (isManaged && isRunning) {
            verifyConnection()
            askAgentConfig.rewrite(askAgentEnabled())
        }
    }

    val port: Int get() = currentPort.get().takeIf { it > 0 } ?: configuredPort()

    fun adoptPort(port: Int) { currentPort.set(port) }

    fun authorization(): String? {
        verifyConnection()
        val url = "http://127.0.0.1:$port"
        return OpenCodeConnection.credentials(url, cli.serverEnvironment()) { services.registrations(url).firstOrNull() }
    }

    val isManaged: Boolean get() = managed.get()

    val isRunning: Boolean get() = handler.get()?.isProcessTerminated == false

    /** Server output captured so far, bounded so a chatty CLI cannot grow without limit. */
    val output: String get() = capturedOutput.get()

    fun resetPortState() {
        currentPort.set(configuredPort())
        portRetries.set(0)
        portInUseDetected.set(false)
    }

    fun setPortInUseDetected(value: Boolean) = portInUseDetected.set(value)

    fun hasPortInUseDetected(): Boolean = portInUseDetected.get()

    /**
     * Walks to the next candidate port after an `EADDRINUSE`. Returns `false`
     * once the walk is exhausted, so the caller surfaces a real error instead of
     * retrying forever.
     */
    fun tryAdvancePort(): Boolean {
        if (!automaticPort() || portRetries.get() >= MAX_PORT_RETRIES) return false
        val next = port + 1
        if (next > 65_535) return false
        portRetries.incrementAndGet()
        currentPort.set(next)
        portInUseDetected.set(false)
        log.info("Retrying OpenCode server startup on port $next")
        return true
    }

    /**
     * Spawns `opencode serve`. The caller is responsible for having checked
     * health first - adopting an already-running server is cheaper and avoids
     * fighting another IDE window over the port.
     */
    fun launch(callbacks: ProcessLaunchCallbacks): OSProcessHandler {
        check(!isRunning) { "Cannot launch OpenCode while a managed child is still running" }
        ownership.assertLaunchAllowed()
        ownershipRegistered = false

        if (currentPort.get() <= 0) currentPort.set(configuredPort())
        val info = cli.resolve()
        if (!info.found) throw OpenCodeCliMissingException(info)

        val launchPort = currentPort.get()
        val version = cli.readInstalledVersion()
        v2Launch = version?.startsWith("2.") == true
        launchRegistration = null
        val args = services.launchArguments(version, launchPort)
        val commandLine = cli.launchCommandLine(info.command, args)
        log.info("Starting OpenCode server: ${info.command} ${args.joinToString(" ")}")

        val environment = services.launchEnvironment(version, cli.serverEnvironment(askAgentConfig.prepare(askAgentEnabled(), v2Launch))).toMutableMap()
        serverPassword = environment["OPENCODE_SERVER_PASSWORD"]?.takeIf { it.isNotEmpty() }
            ?: java.util.UUID.randomUUID().toString() + java.util.UUID.randomUUID().toString()
        serverUsername = environment["OPENCODE_SERVER_USERNAME"]?.takeIf { it.isNotEmpty() } ?: "opencode"
        require(':' !in serverUsername) { "OpenCode server username must not contain a colon" }
        environment["OPENCODE_SERVER_PASSWORD"] = serverPassword!!
        environment["VARRO_SERVER_OWNER"] = ownership.recordSpawn(launchPort)
        val general = GeneralCommandLine(commandLine).apply {
            workspaceCwd()?.let { withWorkDirectory(it) }
            withEnvironment(environment)
            // The child must not inherit the IDE's own environment filtering;
            // OpenCode shells out to git, node and the user's tools.
            withParentEnvironmentType(GeneralCommandLine.ParentEnvironmentType.NONE)
            charset = Charsets.UTF_8
        }

        capturedOutput.set("")
        val credentialUrl = "http://127.0.0.1:$launchPort"
        credentialPort = launchPort
        OpenCodeConnection.forget(credentialUrl)
        OpenCodeConnection.register(credentialUrl, serverPassword!!, serverUsername)
        val stdout = OpenCodeStartupOutput { serverPassword = it; OpenCodeConnection.register(credentialUrl, it, serverUsername) }
        val stderr = OpenCodeStartupOutput { serverPassword = it; OpenCodeConnection.register(credentialUrl, it, serverUsername) }
        val processHandler = try {
            OSProcessHandler(general)
        } catch (failure: Exception) {
            askAgentConfig.close()
            throw failure
        }
        processHandler.addProcessListener(object : ProcessListener {
            override fun onTextAvailable(event: ProcessEvent, outputType: Key<*>) {
                if (handler.get() !== event.processHandler) return
                val text = (if (outputType.toString() == "stderr") stderr else stdout).write(event.text ?: return)
                if (text.isEmpty()) return
                capturedOutput.updateAndGet { appendBounded(it, text) }
                if (outputType.toString() == "stderr") callbacks.onStderr(text) else callbacks.onStdout(text)
            }

            override fun processTerminated(event: ProcessEvent) {
                if (handler.get() !== event.processHandler) return
                serverPassword?.let { OpenCodeConnection.forget(credentialUrl, it, serverUsername) }
                managed.set(false)
                callbacks.onExit(event.exitCode)
            }
        })

        handler.set(processHandler)
        runCatching { ownership.recordSpawnPid(processHandler.process.pid()) }
            .onFailure { log.warn("Could not record OpenCode launch PID", it) }
        managed.set(true)
        processHandler.startNotify()
        return processHandler
    }

    /** V2 can retain a service password instead of using the launch environment. */
    fun refreshLaunchCredentials(): Boolean {
        val launched = handler.get() ?: return false
        if (!v2Launch) return true
        val endpoint = "http://127.0.0.1:$port"
        val registration = services.registrations(endpoint, privateOnly = true).firstOrNull() ?: return false
        if (handler.get() !== launched || launched.isProcessTerminated || endpoint != "http://127.0.0.1:$port") return false
        serverPassword = registration.password
        serverUsername = "opencode"
        launchRegistration = registration
        OpenCodeConnection.register(registration.url, registration.password)
        return true
    }

    fun launchHealthMatches(health: HealthInfo): Boolean = health.healthy && (!v2Launch || launchRegistration?.let {
        it.url == "http://127.0.0.1:$port" && health.pid == it.pid && health.version == it.version
    } == true)

    /**
     * Stops a server whose shared lease this host currently owns. Graceful first so OpenCode can flush
     * session state, then forced once the grace window elapses.
     */
    fun stop(gracePeriodMs: Long = if (v2Launch || services.privateSelected) SERVICE_SHUTDOWN_MS else GRACEFUL_SHUTDOWN_MS) {
        check(!isCredentialOnly) { "This OpenCode connection has verified credentials but no process ownership" }
        if (handler.get() == null && !managed.get()) return
        if (ownershipRegistered || handler.get() == null) {
            if (ownership.stop(gracePeriodMs)) {
                handler.set(null)
                managed.set(false)
                ownershipRegistered = false
                askAgentConfig.close()
            } else error("OpenCode ownership changed or could not be verified; retry the restart")
            return
        }
        try {
            stopProcess(gracePeriodMs)
        } finally {
            askAgentConfig.close()
        }
    }

    /** Disposal interrupts the start thread, which must still finish stopping its server. */
    private fun stopProcess(gracePeriodMs: Long) {
        val interrupted = Thread.interrupted()
        try { stopLaunched(gracePeriodMs) } finally { if (interrupted) Thread.currentThread().interrupt() }
    }

    private fun stopLaunched(gracePeriodMs: Long) {
        val processHandler = handler.getAndSet(null) ?: return
        managed.set(false)
        if (processHandler.isProcessTerminated) {
            // A wrapper can exit before its unpublished listener. Keep its launch
            // identity for the next claim holder instead of losing it on endLaunch.
            if (!hasPortInUseDetected()) ownership.settleTerminatedLaunch()
            return
        }

        // Snapshot the tree first. A launcher shim (`cmd /c opencode.cmd`, a Node
        // bin wrapper) exits as soon as it is signalled, after which its children
        // are no longer reachable through it while the real server holds the port.
        val descendants = runCatching { processHandler.process.descendants().toList() }.getOrDefault(emptyList())
        runCatching { processHandler.destroyProcess() }
        if (!processHandler.waitFor(gracePeriodMs)) {
            log.warn("OpenCode server did not exit within ${gracePeriodMs}ms; forcing termination")
            // OpenCode spawns helpers, so the whole tree has to go: killing only the
            // parent leaves a child holding the port and the next start collides.
            runCatching {
                (processHandler.process.descendants().toList() + descendants).forEach { it.destroyForcibly() }
                processHandler.process.destroyForcibly()
            }
            runCatching { processHandler.process.waitFor(2, TimeUnit.SECONDS) }
        }
        stopSurvivors(descendants, gracePeriodMs)
        if (processHandler.process.isAlive || descendants.any { it.isAlive }) {
            ownership.recordUnresolved()
            error("Previous OpenCode launch could not be verified")
        }
    }

    private fun stopSurvivors(descendants: List<ProcessHandle>, gracePeriodMs: Long) {
        val survivors = descendants.filter { it.isAlive }
        if (survivors.isEmpty()) return
        log.info("Stopping ${survivors.size} OpenCode process(es) left by the launcher")
        survivors.forEach { runCatching { it.destroy() } }
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(gracePeriodMs)
        try {
            while (survivors.any { it.isAlive } && System.nanoTime() < deadline) Thread.sleep(50)
        } catch (_: InterruptedException) {
            // Disposal interrupts the start thread; finish the kill rather than leak.
            Thread.currentThread().interrupt()
        }
        survivors.filter { it.isAlive }.forEach { runCatching { it.destroyForcibly(); it.onExit().get(2, TimeUnit.SECONDS) } }
    }

    /** Upgrades the CLI in place. Returns the combined output for diagnostics. */
    fun upgrade(): UpgradeResult {
        val info = cli.resolve()
        val command = cli.upgradeCommand()
            ?: return UpgradeResult(
                succeeded = false,
                output = "No automatic upgrade is available for this install (${info.installMethod.id}).",
            )

        // `opencode upgrade` is preferred when the install method supports it,
        // but an install placed by a package manager has to be upgraded by that
        // manager or the binary and its metadata drift apart.
        val commandLine = GeneralCommandLine(upgradeCommandLine(command, com.intellij.openapi.util.SystemInfo.isWindows)).apply {
            withEnvironment(cli.serverEnvironment())
            withParentEnvironmentType(GeneralCommandLine.ParentEnvironmentType.NONE)
            charset = Charsets.UTF_8
        }

        return runCatching {
            val output = com.intellij.execution.process.CapturingProcessHandler(commandLine)
                .runProcess(UPGRADE_TIMEOUT_MS.toInt())
            if (output.isTimeout) {
                UpgradeResult(false, "`$command` timed out after ${UPGRADE_TIMEOUT_MS / 1000}s.")
            } else {
                cli.clearCache()
                UpgradeResult(output.exitCode == 0, (output.stdout + output.stderr).takeLast(MAX_CAPTURED_OUTPUT)
                    .ifBlank { "`$command` finished." })
            }
        }.getOrElse { failure ->
            UpgradeResult(false, failure.message ?: "`$command` failed.")
        }
    }

    data class UpgradeResult(val succeeded: Boolean, val output: String)

    companion object {
        private const val MAX_PORT_RETRIES = 10
        private const val GRACEFUL_SHUTDOWN_MS = 5_000L
        // Match the V2 client's ten-second service deadline plus the final log flush.
        private const val SERVICE_SHUTDOWN_MS = 11_500L
        private const val UPGRADE_TIMEOUT_MS = 180_000L
        private const val MAX_CAPTURED_OUTPUT = 64 * 1024

        /**
         * Keeps the newest output within a fixed budget. Port of
         * `appendBoundedCliOutput`: diagnostics only ever need the tail, and an
         * unbounded buffer is a slow leak for a long-lived server.
         */
        fun appendBounded(current: String, chunk: String): String {
            val combined = current + chunk
            return if (combined.length <= MAX_CAPTURED_OUTPUT) {
                combined
            } else {
                combined.substring(combined.length - MAX_CAPTURED_OUTPUT)
            }
        }

        private val PORT_IN_USE = Regex(
            """\bEADDRINUSE\b|address already in use|port .* (already )?in use|""" +
                """only one usage of each socket address""",
            RegexOption.IGNORE_CASE,
        )

        fun isPortInUseMessage(text: String): Boolean = PORT_IN_USE.containsMatchIn(text)

        /**
         * Upgrade commands are fixed constants, not user input, but they are shell
         * commands: the curl installer pipes into `bash`, and npm, pnpm and Yarn are
         * `.cmd` shims on Windows that `CreateProcess` cannot launch directly. Run
         * them through the platform shell as upstream's `spawn(..., { shell: true })`.
         */
        internal fun upgradeCommandLine(command: String, windows: Boolean): List<String> =
            if (windows) listOf("cmd.exe", "/d", "/s", "/c", command) else listOf("/bin/sh", "-c", command)
    }
}

/** Raised when the CLI cannot be located; carries what the UI needs to repair it. */
class OpenCodeCliMissingException(val info: OpenCodeCommandInfo) : RuntimeException(
    if (info.configuredCommandMissing) {
        "The configured OpenCode command was not found: ${info.configuredCommand}"
    } else {
        OpenCodeCli.MISSING_CLI_MESSAGE
    },
)
