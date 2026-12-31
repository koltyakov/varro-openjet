package varro.server

import com.google.gson.JsonElement
import com.intellij.openapi.Disposable
import com.intellij.openapi.diagnostic.logger
import varro.settings.VarroSettings
import varro.protocol.asObjectOrNull
import varro.protocol.asArrayOrNull
import varro.protocol.str
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Coordinates OpenCode startup, adoption, compatibility and restart.
 *
 * Port of `src/extension/server.ts` + `server-lifecycle.ts`. Startup is lazy the
 * same way it is upstream: constructing this object does nothing, and
 * [ensureStarted] issues the real start the first time the tool window needs it.
 * That keeps IDE startup cheap and lets several project windows share one server.
 *
 * Start sequence, in order:
 *  1. Probe health. A server already listening is adopted, so a second project
 *     window never fights the first one for the port.
 *  2. Verify the CLI exists, reporting *which* of the three missing-CLI failures
 *     it is so the UI can give the right repair instruction.
 *  3. Check the version floor. An older CLI is reported as `update-required`
 *     rather than failing with an opaque API error later.
 *  4. Spawn, then poll health until it answers or the attempt times out. An
 *     `EADDRINUSE` during an automatic-port start walks to the next port.
 *  5. Open the event stream.
 */
class OpenCodeServer(
    private val settings: VarroSettings,
    serverStateDirectory: java.nio.file.Path? = null,
    initialSavedPermissions: com.google.gson.JsonArray = com.google.gson.JsonArray(),
    persistSavedPermissions: (com.google.gson.JsonArray) -> Unit = {},
    cliEnvironment: Map<String, String> = System.getenv(),
    isWorkspaceFolder: (String) -> Boolean = { false },
    /** Session directories saved through a symlink, by their real path, for an API version. */
    readSymlinkedDirectories: ((Int) -> Map<String, String>)? = null,
    private val workspaceCwd: () -> String?,
) : Disposable {

    private val log = logger<OpenCodeServer>()

    /** Requests still work in PREFLIGHT, which a restart needs to ask which chats are running. */
    private enum class Phase { IDLE, STARTING, MAINTENANCE, PREFLIGHT, RESTARTING, DISPOSING }

    val cli: OpenCodeCli = OpenCodeCli(
        configuredCommand = { settings.serverCommand },
        workingDirectory = workspaceCwd,
        environment = cliEnvironment,
    )

    private val fixedPort = settings.fixedServerPort()
    private val process = OpenCodeProcess(
        cli = cli,
        configuredPort = { fixedPort ?: VarroSettings.DEFAULT_SERVER_PORT },
        workspaceCwd = workspaceCwd,
        askAgentEnabled = { settings.chatEnableAskAgent },
        serverStateDirectory = serverStateDirectory,
        automaticPort = { fixedPort == null },
    )

    private val status = AtomicReference<ServerStatus>(ServerStatus.Stopped)
    private val phase = AtomicReference(Phase.IDLE)
    private val disposeGeneration = AtomicInteger(0)
    private val offlineRunning = AtomicBoolean(false)
    private val offlineResult = AtomicReference<java.util.concurrent.CompletableFuture<*>?>(null)
    private val serverVersion = AtomicReference<String?>(null)
    private var versionInfo: OpenCodeVersionInfo? = null
    private val versionInfoEpoch = AtomicInteger(0)
    private var versionInfoGeneration = -1
    private var versionInfoCheckedAt = 0L
    internal var authentication = OpenCodeServerAuthentication()

    /** What the user is asked before Varro uses a server that may belong to someone else. */
    internal data class ConnectionRequest(val account: ServerAccount, val url: String, val canRemember: Boolean, val canStartOwn: Boolean)

    /** Asks the user. The second argument turns true once the question no longer matters. */
    internal var confirmConnection: (ConnectionRequest, () -> Boolean) -> ConnectionConsent = { _, _ -> ConnectionConsent.CANCEL }
    internal var trustedServers: TrustedServers? = null
    internal var accounts = ServerAccountInspector()
    @Volatile var hasHostWork: () -> Boolean = { false }
    private val maintenance = IdleMaintenance(
        enabled = { settings.serverAutoUpdate && process.isManaged && status.get() is ServerStatus.Running && phase.get() == Phase.IDLE },
        idle = ::isIdleForMaintenance,
        upgrade = {
            val result = process.upgrade()
            if (!result.succeeded) log.info("OpenCode background update failed: ${result.output.take(2000)}")
            else log.info("OpenCode background CLI update finished. The updated version will be used on the next server start.")
            result.succeeded
        },
    )
    private val maintenanceStarted = AtomicBoolean(false)
    private val runtimeConfigRecoveryPending = AtomicBoolean(false)
    private var recoveryAttempts = 0
    private class Outage(val generation: Int, val crash: String? = null) {
        val started = System.currentTimeMillis()
        var healthBudget = STARTUP_TIMEOUT_MS
        @Volatile var quiet = false
        var canRelaunch = true
        var attachOnlyAttempt = false
        var evidence: String? = null
        var checkedEvidence = 0L
        var waits = 0
        var nextLaunch = 0L
        var failure: ServerStatus.Error? = null
        /** The server was not approved, or nobody could be asked about it. */
        @Volatile var refused = false
    }
    private val outage = AtomicReference<Outage?>(null)
    private var ignoreFailuresBefore = 0L
    private val explicitLaunch = AtomicBoolean(false)
    private var runningSince = 0L
    @Volatile private var followsManagedRegistration = false

    private val statusListeners = ConcurrentHashMap.newKeySet<(ServerStatus) -> Unit>()
    private val eventListeners = ConcurrentHashMap.newKeySet<(JsonElement) -> Unit>()

    private val scheduler: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "varro-opencode-server").apply { isDaemon = true }
    }
    private val mcpConfigRefresh = McpConfigRefresh(
        idle = { phase.get() == Phase.IDLE && (status.get() !is ServerStatus.Running ||
            !hasHostWork() && transport.isQuiet() && readRestartBlockers().get("totalSessionCount").asInt == 0) },
        refresh = { global ->
            when {
                status.get() !is ServerStatus.Running -> true
                isAttachOnly() -> false
                global && transport.apiVersion == 1 -> restart(false) == RestartOutcome.RESTARTED
                else -> {
                    transport.request("POST", if (global) "/global/dispose" else "/instance/dispose",
                        options = RequestOptions(unscoped = global, directory = if (global) null else workspaceCwd()))
                    true
                }
            }
        },
    )

    fun refreshMcpConfiguration(global: Boolean) {
        mcpConfigRefresh.request(global)
        scheduler.execute {
            runCatching { mcpConfigRefresh.flush() }.onFailure { log.info("Deferring saved MCP configuration reload", it) }
        }
    }

    val transport: OpenCodeTransport = OpenCodeTransport(
        getUrl = { url() },
        getWorkspaceCwd = workspaceCwd,
        getStatus = { status.get() },
        isDisposing = { phase.get() == Phase.DISPOSING || phase.get() == Phase.RESTARTING },
        updateEventStreamState = ::applyEventStreamState,
        emitEvent = { event -> eventListeners.forEach { runCatching { it(event) } } },
        getAuthorization = { authentication.authorization(url()) ?: process.authorization() },
        sessionStateDirectory = serverStateDirectory?.resolveSibling("annotations"),
        verifyConnection = ::verifyConnection,
        initialSavedPermissions = initialSavedPermissions,
        persistSavedPermissions = persistSavedPermissions,
        canAliasWorkspacePaths = { !isAttachOnly() },
        beforeReload = process::reconcileInjectedDefaults,
        isWorkspaceFolder = isWorkspaceFolder,
        readSymlinkedDirectories = readSymlinkedDirectories,
    )

    fun url(): String = "http://127.0.0.1:${process.port}"

    fun currentStatus(): ServerStatus = status.get()

    internal fun requestGeneration(): Int = disposeGeneration.get()

    fun version(): String? = serverVersion.get()

    /** Called off the EDT. Refresh health/process metadata without querying historical session directories. */
    @Synchronized fun readVersionInfo(refresh: Boolean = false): OpenCodeVersionInfo? {
        if (status.get() !is ServerStatus.Running || phase.get() == Phase.DISPOSING) {
            versionInfo = null
            return null
        }
        val generation = versionInfoEpoch.get()
        val connectionGeneration = disposeGeneration.get()
        val endpoint = url()
        val attached = isAttachOnly()
        val now = System.currentTimeMillis()
        val cached = versionInfo
        if (!refresh && cached != null && versionInfoGeneration == generation && cached.url == endpoint &&
            cached.attachOnly == attached && cached.serverVersion == version() && now - versionInfoCheckedAt < 60_000
        ) return cached

        val registeredPid = process.registeredPid
        fun changed() = versionInfoEpoch.get() != generation || disposeGeneration.get() != connectionGeneration ||
            phase.get() == Phase.DISPOSING || status.get() !is ServerStatus.Running ||
            url() != endpoint || isAttachOnly() != attached || process.registeredPid != registeredPid
        val health = runCatching { transport.readHealthInfo(2_000, ::changed) }
            .onFailure { log.debug("Could not read OpenCode server diagnostics", it) }.getOrNull()
        if (changed()) return null
        // HTTP identifies the server behind a CLI wrapper or port forward. A PID is diagnostic only.
        val processId = if (health?.healthy == true) (health.pid ?: registeredPid)?.takeIf { it > 0 } else null
        val installed = if (attached) null else cli.readInstalledVersion(refresh = true)
        val startedAt = if (health?.healthy == true) runCatching {
            val listener = ProcessIdentity().listeners(java.net.URI(endpoint).port).singleOrNull() ?: return@runCatching null
            if (processId != null && processId != listener) return@runCatching null
            ProcessHandle.of(listener).orElse(null)?.info()?.startInstant()?.orElse(null)?.toEpochMilli()
        }.onFailure { log.debug("Could not inspect OpenCode server uptime", it) }.getOrNull() else null
        if (changed()) return null
        return OpenCodeVersionInfo(endpoint, installed, health?.version ?: version(), startedAt, attached, processId).also {
            versionInfo = it
            versionInfoGeneration = generation
            versionInfoCheckedAt = System.currentTimeMillis()
        }
    }

    fun workspaceDirectory(): String? = transport.workspaceDirectory()

    fun isManaged(): Boolean = process.isManaged

    /** A request arriving during recovery waits for that outage, including an explicit restart taking it over. */
    fun awaitStartup(checkCancelled: () -> Unit) {
        while (true) {
            checkCancelled()
            val current = status.get()
            if (current is ServerStatus.Running) return
            if (current is ServerStatus.Error && (outage.get()?.quiet != false)) error(current.message)
            if (phase.get() == Phase.DISPOSING) throw java.util.concurrent.CancellationException("OpenCode was disposed")
            if (outage.get() == null && phase.get() == Phase.IDLE && current !is ServerStatus.Starting) return
            Thread.sleep(75)
        }
    }

    fun isAttachOnly(): Boolean = process.isCredentialOnly || admission.isExternal || (!settings.serverAutoStart && !process.isManaged)

    /** Serialize config changes with startup/restart, then refresh agents after OpenCode reloads. */
    fun updateAskAgentEnabled(onUpdated: () -> Unit, onFailure: (String) -> Unit) {
        if (scheduler.isShutdown) return
        scheduler.execute {
            if (phase.get() == Phase.DISPOSING) return@execute
            try {
                // Every settings broadcast reaches this listener. Attached servers own their agents.
                if (status.get() is ServerStatus.Running && !isAttachOnly() && process.updateAskAgent()) {
                    transport.request("POST", "/global/dispose", options = RequestOptions(unscoped = true))
                }
                onUpdated()
            } catch (failure: Exception) {
                log.warn("Could not apply the Ask agent setting", failure)
                onFailure("Could not apply the Ask agent setting. Restart the Varro server to retry: ${failure.message}")
            }
        }
    }

    fun onStatus(listener: (ServerStatus) -> Unit): () -> Unit {
        statusListeners.add(listener)
        return { statusListeners.remove(listener) }
    }

    fun onEvent(listener: (JsonElement) -> Unit): () -> Unit {
        eventListeners.add(listener)
        return { eventListeners.remove(listener) }
    }

    // --- Connection approval --------------------------------------------------

    private val admission = ServerConnectionAdmission(
        url = ::url,
        inspect = { previous -> accounts.inspect(process.port, previous) },
        isRunning = { accounts.isRunning(it) },
        confirm = ::askToConnect,
        registered = { process.registeredListener?.let(accounts::registered) },
        verifyCredentials = process::verifySavedCredentials,
        isTrusted = { endpoint, account -> rememberableServers()?.has(endpoint, account) == true },
        trust = { endpoint, account -> rememberableServers()?.remember(endpoint, account) },
    )

    /**
     * With an automatic port and automatic startup, the same address can later belong to another server.
     * Without automatic startup, Varro only ever connects to the one configured or default port.
     */
    private fun rememberableServers(): TrustedServers? = trustedServers.takeIf { fixedPort != null || !settings.serverAutoStart }

    private fun askToConnect(account: ServerAccount, endpoint: String, isObsolete: () -> Boolean): ConnectionConsent {
        // Background recovery must not interrupt. Its error stays visible and offers a restart.
        if (outage.get()?.quiet == true) return ConnectionConsent.CANCEL
        val starting = phase.get() == Phase.STARTING
        // Other windows must not wait for this answer.
        if (starting) process.endLaunch()
        val generation = disposeGeneration.get()
        val request = ConnectionRequest(account, endpoint, canRemember = rememberableServers() != null && !account.timedOut,
            canStartOwn = starting && fixedPort == null && settings.serverAutoStart)
        return confirmConnection(request) { isObsolete() || disposeGeneration.get() != generation || phase.get() == Phase.DISPOSING }
    }

    /** Runs before every request and event stream. */
    private fun verifyConnection(reconnect: Boolean) {
        process.verifyConnection(reconnect)
        val generation = disposeGeneration.get()
        try { admission.verify(reconnect) }
        catch (failure: ConnectionNotApprovedException) {
            refuseConnection(generation, failure)
            throw failure
        }
    }

    /** Ends a running connection the user no longer approves. Retrying by itself would only ask again. */
    private fun refuseConnection(generation: Int, failure: ConnectionNotApprovedException) {
        if (scheduler.isShutdown) return
        scheduler.execute {
            if (disposeGeneration.get() != generation || phase.get() != Phase.IDLE || status.get() !is ServerStatus.Running) return@execute
            val error = ServerStatus.Error(failure.message!!, ServerErrorDetail(ServerErrorKind.GENERIC))
            val current = Outage(disposeGeneration.incrementAndGet()).apply {
                quiet = true
                canRelaunch = false
                refused = true
                this.failure = error
            }
            outage.set(current)
            transport.stopEventStream()
            transport.abortRequests()
            transport.clearPendingAttentionRequests()
            process.disconnect()
            admission.reset()
            serverVersion.set(null)
            transport.resetProtocol()
            setStatus(error)
            scheduler.schedule({ supervise(current) }, 3, TimeUnit.SECONDS)
        }
    }

    /** Servers saved with "Always connect in this workspace" need approval again, also the connected one. */
    fun forgetTrustedServers() {
        trustedServers?.clear()
        admission.invalidateConsent()
    }

    // --- Startup --------------------------------------------------------------

    /**
     * Starts (or adopts) the server if it is not already running. Safe to call
     * from any thread and from several callers at once; concurrent calls collapse
     * onto the one in-flight attempt.
     *
     * A refused server stays refused. [askAgain] is for an action the user just took, never for background work.
     */
    fun ensureStarted(askAgain: Boolean = false) {
        if (status.get() is ServerStatus.Running || phase.get() != Phase.IDLE || scheduler.isShutdown) return
        if (askAgain) outage.get()?.takeIf { it.quiet && it.refused }?.let { outage.compareAndSet(it, null) }
        val current = Outage(disposeGeneration.get())
        if (!outage.compareAndSet(null, current)) return
        scheduler.execute { supervise(current) }
    }

    private fun supervise(current: Outage) {
        if (outage.get() !== current || disposeGeneration.get() != current.generation) return
        if (current.quiet) {
            val now = System.currentTimeMillis()
            val evidence = runCatching { process.replacementEvidence() }.getOrNull()
            val attach = evidence != null && (evidence != current.evidence || now - current.checkedEvidence >= 30_000L)
            val relaunch = current.canRelaunch && settings.serverAutoRestart && settings.serverAutoStart && now >= current.nextLaunch
            if (!attach && !relaunch) {
                scheduler.schedule({ supervise(current) }, 3, TimeUnit.SECONDS)
                return
            }
            current.evidence = evidence
            current.checkedEvidence = now
            current.attachOnlyAttempt = !relaunch
        }
        val previous = current.failure
        current.failure = null
        if (!current.attachOnlyAttempt) current.refused = false
        runStart(attempt = current)
        if (outage.get() !== current || current.generation != disposeGeneration.get()) return
        if (current.quiet && current.attachOnlyAttempt && status.get() !is ServerStatus.Running) {
            current.failure = previous
            scheduler.schedule({ supervise(current) }, 3, TimeUnit.SECONDS)
            return
        }
        val failure = current.failure
        if (failure == null || status.get() is ServerStatus.Running) {
            outage.compareAndSet(current, null)
            return
        }
        val kind = failure.detail?.kind
        current.canRelaunch = kind in setOf(ServerErrorKind.CRASHED, ServerErrorKind.NOT_STARTING, ServerErrorKind.UNRESPONSIVE)
        followsManagedRegistration = true
        val now = System.currentTimeMillis()
        val retry = current.canRelaunch && settings.serverAutoStart && settings.serverAutoRestart
        val quick = !current.quiet && retry && current.waits < 3 && recoveryAttempts < 3 && now - current.started < 120_000
        val delay = if (quick) 1000L shl maxOf(current.waits++, recoveryAttempts).coerceIn(0, 2) else 3000L
        if (!quick) {
            if (!current.quiet) {
                current.nextLaunch = now + healingDelay()
                current.quiet = true
                setStatus(if (current.canRelaunch) failure.copy(detail = failure.detail?.copy(retrying = retry)) else failure)
            }
        }
        scheduler.schedule({ supervise(current) }, delay, TimeUnit.MILLISECONDS)
    }

    private fun healingDelay() = listOf(30_000L, 60_000L, 120_000L, 300_000L)[(recoveryAttempts - 3).coerceIn(0, 3)]

    private fun runStart(claimHeld: Boolean = false, attempt: Outage? = null) {
        val generation = disposeGeneration.get()
        if (!claimHeld && !phase.compareAndSet(Phase.IDLE, Phase.STARTING)) return
        fun report(next: ServerStatus) {
            if (disposeGeneration.get() != generation) return
            if (next is ServerStatus.Error && attempt != null) attempt.failure = next
            else if (attempt?.quiet != true || next !is ServerStatus.Starting) setStatus(next)
        }
        report(ServerStatus.Starting())
        admission.reset()

        var recoveryClaimHeld = claimHeld
        // The port of a server the user did not want. They get their own on another port.
        var declinedPort: Int? = null
        fun admit(): Boolean = try { admission.admit(); true } catch (_: OwnServerRequestedException) { declinedPort = process.port; false }
        fun rejectedCredentials() = transport.healthFailure?.contains("authentication") == true
        // [known] servers come from Varro's or OpenCode's own registration. Others are approved before they get a password.
        fun probe(known: Boolean): HealthInfo {
            if (known) return transport.readHealthInfo()
            val open = transport.readAnonymousHealthInfo()
            return if (open.healthy || !rejectedCredentials() || !admit()) open else transport.readHealthInfo()
        }
        // False if the user wants their own server instead.
        fun adopt(server: HealthInfo): Boolean {
            if (!admit()) return false
            log.info("Adopting the OpenCode server already listening on ${url()}")
            if (!isAttachOnly()) process.refreshOwnership()
            serverVersion.set(server.version)
            checkCompatibility(server.version)?.let(::report) ?: finishStart(generation)
            return true
        }
        try {
            // A replacement listener can open before its owner publishes the new credentials.
            // Recovering followers must wait for that publication before registration or HTTP reads.
            if (followsManagedRegistration && settings.serverAutoStart && !recoveryClaimHeld) {
                if (!awaitLaunchClaim(generation, { report(ServerStatus.Starting(true)) })) return
                recoveryClaimHeld = true
            } else if (settings.serverAutoStart && !recoveryClaimHeld && process.interruptedLaunch() != null) {
                recoveryClaimHeld = claimInterruptedLaunch(generation) { report(ServerStatus.Starting(true)) }
                if (disposeGeneration.get() != generation) return
            }
            val restored = settings.serverAutoStart && process.restoreConnection { disposeGeneration.get() != generation }
            var discovered = false
            // Validate the registered service identity before adopting its port.
            if (settings.serverAutoStart && !restored) {
                for (registration in process.serviceRegistrations(allowGlobal = settings.serverCommand.isBlank())) {
                    if (disposeGeneration.get() != generation) return
                    process.adoptPort(java.net.URI(registration.url).port)
                    OpenCodeConnection.register(registration.url, registration.password)
                    val health = transport.readHealthInfo()
                    if (disposeGeneration.get() != generation) return
                    if (!health.healthy || health.pid != registration.pid || health.version != registration.version) {
                        OpenCodeConnection.forget(registration.url, registration.password, "opencode")
                        process.resetPortState()
                        transport.resetProtocol()
                    } else {
                        process.adoptService(registration) { disposeGeneration.get() != generation }
                        discovered = true
                        break
                    }
                }
            }
            // 1. Adopt a healthy server rather than fighting it for the port.
            val probeExisting = restored || discovered || process.canProbeUnregisteredService || !settings.serverAutoStart
            var existing = if (probeExisting) probe(restored || discovered) else HealthInfo(false)
            if (probeExisting && declinedPort == null && !existing.healthy && rejectedCredentials()) {
                // Another editor can publish the credential lease during handoff.
                if (settings.serverAutoStart) process.restoreConnection { disposeGeneration.get() != generation }
                existing = transport.readHealthInfo()
            }
            if (probeExisting && declinedPort == null && !existing.healthy && rejectedCredentials()) {
                if (attempt?.quiet == true) {
                    report(ServerStatus.Error("OpenCode replacement credentials could not be verified.", ServerErrorDetail(ServerErrorKind.UNRESPONSIVE)))
                    return
                }
                // Neither saved nor typed credentials go to a server that was not approved.
                val endpoint = url()
                if (admit()) existing = authentication.recover(endpoint, checkCurrent = {
                    check(disposeGeneration.get() == generation && url() == endpoint) { "OpenCode connection changed during authentication" }
                }, health = transport::readHealthInfo, rejected = ::rejectedCredentials)
                if (!existing.healthy && declinedPort == null) {
                    report(ServerStatus.Error(transport.healthFailure ?: "Could not verify OpenCode server credentials."))
                    return
                }
            }
            if (existing.healthy && adopt(existing)) return
            transport.healthFailure?.takeIf { probeExisting && declinedPort == null }?.let { message ->
                report(ServerStatus.Error(message))
                return
            }
            if (attempt?.attachOnlyAttempt == true) return

            if (!settings.serverAutoStart) {
                report(
                    ServerStatus.Error(
                        message = "No OpenCode server is running on ${url()} and automatic startup is disabled.",
                        detail = ServerErrorDetail(
                            kind = ServerErrorKind.GENERIC,
                            blockedBy = ServerErrorBlockedBy.AUTO_START_DISABLED,
                            settingId = "varro.server.autoStart",
                            suggestedCommand = "opencode serve --port ${process.port}",
                        ),
                    ),
                )
                return
            }

            // 2. Verify the CLI before spawning, so a missing CLI reports as such.
            val info = cli.resolve()
            if (!info.found) {
                report(missingCliStatus(info))
                return
            }

            // 3. Version floor.
            val installed = cli.readInstalledVersion()
            checkCompatibility(installed)?.let {
                report(it)
                return
            }

            // 4. Spawn, retrying across ports while the port is taken.
            if (!process.holdsLaunchClaim) recoveryClaimHeld = false
            if (!recoveryClaimHeld && !awaitLaunchClaim(generation, { report(ServerStatus.Starting(true)) })) return
            try {
                // The editor holding the claim may have just published its server.
                val sharedRestored = process.restoreConnection { disposeGeneration.get() != generation }
                val probeShared = sharedRestored || process.canProbeUnregisteredService && declinedPort == null
                val shared = if (probeShared) probe(sharedRestored) else HealthInfo(false)
                if (shared.healthy && adopt(shared)) return
                // A question about the server released the claim.
                if (declinedPort != null && !process.holdsLaunchClaim &&
                    !awaitLaunchClaim(generation, { report(ServerStatus.Starting(true)) })) return
                transport.healthFailure?.takeIf { probeShared && declinedPort == null }?.let { report(ServerStatus.Error(it)); return }
                if (explicitLaunch.getAndSet(false)) {
                    recoveryAttempts = 0
                    ignoreFailuresBefore = System.currentTimeMillis()
                    process.resetFailure()
                }
                val sharedFailure = process.sharedFailure()?.takeIf { it.at > ignoreFailuresBefore }
                recoveryAttempts = maxOf(recoveryAttempts, sharedFailure?.count ?: 0)
                val recovering = attempt != null && (attempt.crash != null || followsManagedRegistration || recoveryAttempts >= 3)
                process.resetPortState()
                if (declinedPort == process.port) process.tryAdvancePort()
                while (true) {
                    if (disposeGeneration.get() != generation) return
                    val now = System.currentTimeMillis()
                    val tooSoon = attempt?.quiet == true && now < maxOf(attempt.nextLaunch, (sharedFailure?.at ?: 0) + healingDelay())
                    if (!settings.serverAutoStart || recovering && (!attempt.canRelaunch || !settings.serverAutoRestart || tooSoon || recoveryAttempts >= 3 && !attempt.quiet)) {
                        val reason = sharedFailure?.reason ?: attempt?.crash ?: "OpenCode did not start."
                        report(ServerStatus.Error(reason, ServerErrorDetail(if (attempt?.crash != null) ServerErrorKind.CRASHED else ServerErrorKind.NOT_STARTING)))
                        return
                    }
                    if (recovering) {
                        recoveryAttempts++
                        process.recordFailure(ServerOwnership.Failure(recoveryAttempts, sharedFailure?.reason ?: attempt.crash ?: "OpenCode stopped before startup completed.", now))
                        if (attempt.quiet) attempt.nextLaunch = now + healingDelay()
                    }
                    val started = spawnAndAwaitHealth(generation, attempt, ::report)
                    if (started) break
                    if (process.hasPortInUseDetected()) {
                        if (process.tryAdvancePort()) continue
                        val hint = if (fixedPort == null) "Set an available port in Varro settings."
                            else "Clear the port in Varro settings to select one automatically, or set an available port."
                        report(ServerStatus.Error("Port ${process.port} is already in use. $hint"))
                    }
                    return
                }
            } finally {
                if (!recoveryClaimHeld) process.endLaunch()
            }

            serverVersion.set(transport.readHealthInfo().version ?: installed)
            finishStart(generation)
        } catch (failure: OpenCodeCliMissingException) {
            if (disposeGeneration.get() != generation) return
            report(missingCliStatus(failure.info))
        } catch (failure: ConnectionNotApprovedException) {
            if (disposeGeneration.get() != generation) return
            log.info("OpenCode at ${url()} was not approved")
            attempt?.refused = true
            val error = ServerStatus.Error(failure.message!!, ServerErrorDetail(ServerErrorKind.GENERIC))
            report(error)
            // Recovery waited for a relaunch, which this server now blocks. Say so instead of promising a retry.
            if (attempt?.quiet == true && !attempt.attachOnlyAttempt) setStatus(error)
        } catch (failure: Exception) {
            if (failure is InterruptedException) Thread.currentThread().interrupt()
            if (disposeGeneration.get() != generation) return
            log.warn("OpenCode server start failed", failure)
            report(
                ServerStatus.Error(
                    message = failure.message ?: "OpenCode server failed to start.",
                    detail = ServerErrorDetail(kind = if (failure is ServerNotListeningException) ServerErrorKind.NOT_STARTING else if (failure.message?.contains("could not be verified", true) == true ||
                        failure.message?.contains("still alive") == true || failure.message?.contains("timed out") == true) ServerErrorKind.UNRESPONSIVE else ServerErrorKind.GENERIC, cause = failure.message),
                ),
            )
        } finally {
            if (recoveryClaimHeld) process.endLaunch()
            phase.compareAndSet(Phase.STARTING, Phase.IDLE)
        }
    }

    /**
     * An IDE that died while starting OpenCode can leave its server running. Stop that server before
     * anything connects to it. False if it cannot be identified: startup then continues without the claim.
     */
    private fun claimInterruptedLaunch(generation: Int, waiting: () -> Unit): Boolean {
        val start = System.nanoTime()
        while (disposeGeneration.get() == generation) {
            val launch = process.interruptedLaunch() ?: break
            val held = try { process.beginLaunch() } catch (failure: InterruptedException) { throw failure } catch (failure: Exception) {
                log.info("Could not inspect an interrupted OpenCode launch", failure)
                false
            }
            if (held) return true
            // Waiting cannot identify a server whose PID was never saved.
            if (System.nanoTime() - start >= TimeUnit.SECONDS.toNanos(if (launch.pid == null) 2 else 20)) {
                log.warn("An interrupted OpenCode launch could not be identified; its server was left running")
                return false
            }
            Thread.sleep(HEALTH_POLL_INTERVAL_MS)
        }
        // Another window is replacing it. Wait for that server instead of probing the old one.
        return awaitLaunchClaim(generation, waiting)
    }

    private fun awaitLaunchClaim(generation: Int, waiting: () -> Unit = {}): Boolean {
        val start = System.nanoTime()
        val deadline = start + TimeUnit.MINUTES.toNanos(2)
        var announced = false
        while (disposeGeneration.get() == generation) {
            if (process.beginLaunch()) {
                if (disposeGeneration.get() == generation) return true
                process.endLaunch()
                return false
            }
            if (!announced && System.nanoTime() - start >= 1_000_000_000L) { waiting(); announced = true }
            check(System.nanoTime() < deadline) { "Another Varro editor is still preparing the OpenCode server; retry startup" }
            Thread.sleep(HEALTH_POLL_INTERVAL_MS)
        }
        return false
    }

    /** Spawns the process and polls health. Returns `false` when the attempt fails. */
    private fun spawnAndAwaitHealth(generation: Int, attempt: Outage? = null, report: (ServerStatus) -> Unit = ::setStatus): Boolean {
        process.setPortInUseDetected(false)

        val crashOutput = ServerCrashOutput()
        process.launch(object : ProcessLaunchCallbacks {
            override fun onStdout(text: String) {
                if (OpenCodeProcess.isPortInUseMessage(text)) process.setPortInUseDetected(true)
            }

            override fun onStderr(text: String) {
                crashOutput.write(text)
                if (OpenCodeProcess.isPortInUseMessage(text)) process.setPortInUseDetected(true)
                log.debug("opencode: ${text.trimEnd()}")
            }

            override fun onExit(exitCode: Int) {
                // An exit after a successful start is a crash, not a failed
                // attempt, so it is reported rather than retried silently.
                if (disposeGeneration.get() != generation) return
                if (status.get() is ServerStatus.Running) {
                    val reason = "OpenCode stopped unexpectedly (code $exitCode)" + (crashOutput.reason()?.let { ": $it" } ?: ".")
                    if (recoverRegisteredServer(generation, reason, observedExit = true)) return
                    log.warn("OpenCode server exited unexpectedly with code $exitCode")
                    transport.stopEventStream()
                    setStatus(
                        ServerStatus.Error(
                            message = "The OpenCode server exited unexpectedly (code $exitCode).",
                            detail = ServerErrorDetail(
                                kind = ServerErrorKind.GENERIC,
                                cause = process.output.takeLast(2_000).ifBlank { null },
                            ),
                        ),
                    )
                }
            }
        })

        // Until ownership is confirmed nothing else knows this child exists: an
        // interrupted wait (dispose), a failed confirmation or any other escape
        // must stop it, or it outlives the IDE holding a password nobody saved.
        var started = false
        try {
            started = awaitLaunchedHealth(generation, attempt, report)
            if (started) admission.admitLaunched(process.registeredListener?.let(accounts::registered))
            return started
        } finally {
            if (!started) runCatching { stopUnconfirmedLaunch() }.onFailure { log.warn("Could not stop an unconfirmed OpenCode launch", it) }
        }
    }

    /** Closing the project waits for this, and a server without chats has little to save. */
    private fun stopUnconfirmedLaunch() =
        if (phase.get() == Phase.DISPOSING) process.stop(DISPOSE_GRACE_MS) else process.stop()

    private fun awaitLaunchedHealth(generation: Int, attempt: Outage?, report: (ServerStatus) -> Unit): Boolean {
        val healthBudget = attempt?.healthBudget ?: STARTUP_TIMEOUT_MS
        val deadline = System.currentTimeMillis() + healthBudget
        while (System.currentTimeMillis() < deadline) {
            if (disposeGeneration.get() != generation) {
                stopUnconfirmedLaunch()
                return false
            }
            if (process.refreshLaunchCredentials()) {
                val remaining = deadline - System.currentTimeMillis()
                if (remaining <= 0) break
                val health = try {
                    transport.readHealthInfo(remaining) { disposeGeneration.get() != generation }
                } catch (_: java.util.concurrent.CancellationException) {
                    stopUnconfirmedLaunch()
                    return false
                }
                if (disposeGeneration.get() != generation) {
                    stopUnconfirmedLaunch()
                    return false
                }
                if (process.launchHealthMatches(health)) {
                    check(process.confirmOwnership { disposeGeneration.get() != generation }) { "Could not confirm shared OpenCode server ownership" }
                    return true
                }
                if (transport.healthFailure != null) {
                    process.stop()
                    report(ServerStatus.Error(transport.healthFailure!!))
                    return false
                }
            }
            if (process.hasPortInUseDetected()) {
                process.stop()
                return false
            }
            if (!process.isRunning) {
                val output = process.output
                process.stop()
                if (OpenCodeCli.isMissingCliFailure(output)) throw OpenCodeCliMissingException(cli.resolve())
                report(
                    ServerStatus.Error(
                        message = "The OpenCode server exited before it became healthy.",
                        detail = ServerErrorDetail(
                            kind = ServerErrorKind.NOT_STARTING,
                            cause = output.takeLast(2_000).ifBlank { null },
                        ),
                    ),
                )
                return false
            }
            Thread.sleep(HEALTH_POLL_INTERVAL_MS)
        }

        process.stop()
        attempt?.healthBudget = minOf(120_000L, healthBudget * 2)
        report(
            ServerStatus.Error(
                message = transport.healthFailure ?: "The OpenCode server did not become healthy within ${healthBudget / 1000}s.",
                detail = ServerErrorDetail(
                    kind = ServerErrorKind.NOT_STARTING,
                    cause = process.output.takeLast(2_000).ifBlank { null },
                ),
            ),
        )
        return false
    }

    private fun finishStart(generation: Int) {
        if (disposeGeneration.get() != generation) return
        if (!recoverMissingRuntimeConfig(generation)) return
        followsManagedRegistration = false
        // `degraded` until the stream actually connects; the transport promotes it
        // to healthy, so the UI never claims live updates it does not have.
        setStatus(ServerStatus.Running(url(), EventStreamState.DEGRADED, transport.apiVersion))
        runningSince = System.currentTimeMillis()
        transport.startEventStream(OpenCodeRequestScope.normalizeDirectory(workspaceCwd()))
        if (settings.serverAutoStart && process.isCredentialOnly) scheduler.execute {
            fun changed() = disposeGeneration.get() != generation || phase.get() == Phase.DISPOSING || status.get() !is ServerStatus.Running
            if (!changed()) runCatching {
                if (process.recheckCredentialOwnership(::changed) && !changed()) versionInfoEpoch.incrementAndGet()
            }.onFailure { log.info("OpenCode credential-only registration recheck could not complete; lifecycle checks remain required", it) }
        }
        if (maintenanceStarted.compareAndSet(false, true)) scheduler.scheduleWithFixedDelay({
            if (isAttachOnly() || status.get() !is ServerStatus.Running) return@scheduleWithFixedDelay
            val changed = runCatching { process.registrationChanged() }
                .onFailure { log.info("OpenCode registration inspection was inconclusive", it) }.getOrDefault(false)
            if (changed) { recoverRegisteredServer(disposeGeneration.get()); return@scheduleWithFixedDelay }
            runCatching { process.refreshOwnership() }.onFailure { log.info("OpenCode ownership check failed", it) }
            runCatching { mcpConfigRefresh.flush() }.onFailure { log.info("Deferring saved MCP configuration reload", it) }
            if (runtimeConfigRecoveryPending.get() && !hasHostWork() && phase.get() == Phase.IDLE) runCatching {
                if (!settings.chatEnableAskAgent || !process.needsRuntimeConfigRecovery()) runtimeConfigRecoveryPending.set(false)
                else {
                    val agents = transport.request("GET", "/agent", options = RequestOptions(timeoutMs = 2_000,
                        maxResponseBytes = 1024 * 1024, cancellableBody = true)).data.asArrayOrNull()
                    if (agents?.any { it.asObjectOrNull().str("name").equals("ask", true) } == true) runtimeConfigRecoveryPending.set(false)
                    else if (agents != null && restart(false) == RestartOutcome.RESTARTED) return@scheduleWithFixedDelay
                }
            }.onFailure { log.info("Deferring optional OpenCode runtime configuration recovery", it) }
            runCatching { maintenance.tick() }.onFailure { log.info("OpenCode maintenance check failed", it) }
        }, 30, 30, TimeUnit.SECONDS)
    }

    private fun recoverMissingRuntimeConfig(generation: Int): Boolean {
        if (isAttachOnly() || !settings.chatEnableAskAgent) return true
        var stopped = false
        try {
            if (!java.util.concurrent.CompletableFuture.supplyAsync { process.needsRuntimeConfigRecovery() }.get(2, TimeUnit.SECONDS)) {
                runtimeConfigRecoveryPending.set(false)
                return true
            }
            runtimeConfigRecoveryPending.set(true)
            val agents = transport.request("GET", "/agent", options = RequestOptions(timeoutMs = 2_000,
                maxResponseBytes = 1024 * 1024, cancellableBody = true,
                isCancelled = { disposeGeneration.get() != generation })).data.asArrayOrNull() ?: return true
            if (agents.any { it.asObjectOrNull().str("name").equals("ask", true) }) {
                runtimeConfigRecoveryPending.set(false)
                return true
            }
            if (hasHostWork() || readRestartBlockers().get("totalSessionCount").asInt > 0) return true
            return process.withLaunchClaim {
                if (disposeGeneration.get() != generation || !process.refreshOwnership() ||
                    !process.needsRuntimeConfigRecovery() || hasHostWork() ||
                    readRestartBlockers().get("totalSessionCount").asInt > 0) return@withLaunchClaim true
                log.info("Restoring the missing managed OpenCode runtime Ask configuration")
                process.stop()
                stopped = true
                transport.resetProtocol()
                spawnAndAwaitHealth(generation).also { if (it) runtimeConfigRecoveryPending.set(false) }
            }
        } catch (failure: Exception) {
            if (stopped) {
                setStatus(ServerStatus.Error("Could not restore the managed OpenCode runtime configuration: ${failure.message}"))
                return false
            }
            log.info("Deferring optional OpenCode runtime configuration recovery", failure)
            return true
        }
    }

    private fun isIdleForMaintenance(): Boolean {
        if (hasHostWork() || !transport.isQuiet()) return false
        return process.refreshOwnership() && readRestartBlockers().get("totalSessionCount").asInt == 0
    }

    fun readRestartBlockers() = RestartPreflight(
        transport.hasGlobalSessionStatus, transport.observedSessionDirectories(), transport::pendingAttentionSessionIDs,
    ) { path, options -> transport.request("GET", path, options = options) }.read()

    private fun missingCliStatus(info: OpenCodeCommandInfo): ServerStatus.Error =
        if (info.configuredCommandMissing) {
            ServerStatus.Error(
                message = "The configured OpenCode command was not found: ${info.configuredCommand}",
                detail = ServerErrorDetail(
                    kind = ServerErrorKind.CLI_PATH_INVALID,
                    configuredCommand = info.configuredCommand,
                    settingId = "varro.server.command",
                ),
            )
        } else {
            ServerStatus.Error(
                message = OpenCodeCli.MISSING_CLI_MESSAGE,
                detail = ServerErrorDetail(
                    kind = ServerErrorKind.CLI_MISSING,
                    installMethod = info.installMethod,
                    installHost = installHost(info),
                    settingId = "varro.server.command",
                    searchedPaths = info.searchedPaths,
                ),
            )
        }

    private fun installHost(info: OpenCodeCommandInfo): com.google.gson.JsonObject {
        val platform = when {
            com.intellij.openapi.util.SystemInfo.isWindows -> "win32"
            com.intellij.openapi.util.SystemInfo.isMac -> "darwin"
            else -> "linux"
        }
        val native = if (platform == "win32") System.getenv("PROCESSOR_ARCHITEW6432") ?: System.getenv("PROCESSOR_ARCHITECTURE") else null
        val arch = when (val name = (native ?: System.getProperty("os.arch")).lowercase()) {
            "aarch64", "arm64" -> "arm64"
            "amd64", "x86_64" -> "x64"
            else -> name
        }
        return varro.protocol.Json.obj("platform" to platform, "arch" to arch, "attachOnly" to isAttachOnly(),
            "hasNpm" to (platform != "win32" && info.searchedPaths.any { java.io.File(it, "npm").canExecute() })).apply {
            System.getenv("WSL_DISTRO_NAME")?.let { addProperty("distribution", it) }
        }
    }

    private fun checkCompatibility(version: String?): ServerStatus.Error? {
        if (version == null) return null
        val required = OpenCodeCli.minimumSupportedVersion(version)
        if (version.substringBefore('.') !in setOf("1", "2")) return ServerStatus.Error("Unsupported OpenCode API version: $version")
        if (OpenCodeCli.compareVersions(version, required) >= 0) return null
        if (isAttachOnly()) return ServerStatus.Error(
            "OpenCode update required. Varro needs $required or newer, but found $version. " +
                "Update OpenCode on the server host or rebuild the container, then reconnect. Local updates are not supported in attach-only mode.",
        )
        val info = cli.resolve()
        return ServerStatus.Error(
            message = "OpenCode update required. Varro needs $required or newer, " +
                "but found $version.",
            detail = ServerErrorDetail(
                kind = ServerErrorKind.UPDATE_REQUIRED,
                installMethod = info.installMethod,
                suggestedCommand = cli.upgradeCommand() ?: "opencode upgrade",
                observed = version,
                required = required,
            ),
        )
    }

    // --- Restart --------------------------------------------------------------

    /**
     * Restarts a server this project manages. A server started outside the IDE is
     * left alone - stopping someone else's process would take down their sessions
     * too - and the caller is told so it can say that in the UI.
     */
    fun restart(force: Boolean): RestartOutcome {
        // The scheduler owns runStart. Let it unwind the unconfirmed child and release
        // its claim before the replacement attempt probes or launches anything.
        if (status.get() !is ServerStatus.Running && outage.get() != null && phase.compareAndSet(Phase.STARTING, Phase.RESTARTING)) {
            val successor = Outage(disposeGeneration.incrementAndGet())
            admission.reset()
            outage.set(successor)
            explicitLaunch.set(true)
            followsManagedRegistration = false
            cli.clearCache()
            setStatus(ServerStatus.Starting())
            scheduler.execute {
                if (outage.get() === successor && phase.compareAndSet(Phase.RESTARTING, Phase.IDLE)) supervise(successor)
            }
            return RestartOutcome.RESTARTED
        }
        if (isAttachOnly()) {
            if (status.get() is ServerStatus.Running) return RestartOutcome.NOT_MANAGED
            outage.get()?.takeIf { it.quiet }?.let { outage.compareAndSet(it, null) }
            ensureStarted()
            return RestartOutcome.RESTARTED
        }
        if (!phase.compareAndSet(Phase.IDLE, Phase.PREFLIGHT)) return RestartOutcome.BUSY
        var stopFailure: Throwable? = null
        try {
            if (status.get() is ServerStatus.Running) {
                fun isBlocked() = !force && readRestartBlockers().get("totalSessionCount").asInt > 0
                if (isBlocked()) return RestartOutcome.BLOCKED
                if (!process.refreshOwnership(takeover = true)) return RestartOutcome.NOT_MANAGED
                // A chat can start while ownership is being verified.
                if (isBlocked()) return RestartOutcome.BLOCKED
            }
            if (!phase.compareAndSet(Phase.PREFLIGHT, Phase.RESTARTING)) return RestartOutcome.BUSY
            disposeGeneration.incrementAndGet()
            admission.reset()
            outage.set(null)
            explicitLaunch.set(true)
            followsManagedRegistration = false
            transport.stopEventStream()
            transport.abortRequests()
            transport.clearPendingAttentionRequests()
            // The stream and requests are already torn down, so a failed stop must
            // still reset state; otherwise status stays Running with no live events.
            stopFailure = runCatching { process.stop() }.exceptionOrNull()
            cli.clearCache()
            serverVersion.set(null)
            transport.resetProtocol()
            setStatus(ServerStatus.Stopped)
        } finally {
            // Leaves DISPOSING alone.
            phase.compareAndSet(Phase.PREFLIGHT, Phase.IDLE)
            phase.compareAndSet(Phase.RESTARTING, Phase.IDLE)
        }

        // Reconnects to whichever server now holds the port, including one that
        // refused to stop, before the failure is reported.
        ensureStarted()
        stopFailure?.let { throw it }
        return RestartOutcome.RESTARTED
    }

    enum class RestartOutcome { RESTARTED, NOT_MANAGED, BUSY, BLOCKED }

    /** Reserve local and shared restart admission until offline SQLite work has closed. */
    fun <T> withStoppedServer(operation: () -> T): T {
        check(!isAttachOnly() && status.get() is ServerStatus.Running) { "Offline maintenance requires a connected local managed server" }
        check(phase.compareAndSet(Phase.IDLE, Phase.MAINTENANCE)) { "OpenCode is already starting, restarting or updating" }
        val result = java.util.concurrent.CompletableFuture<T>()
        offlineResult.set(result)
        try {
            scheduler.execute {
                offlineRunning.set(true)
                var stopped = false
                var tornDown = false
                var failure: Throwable? = null
                var value: T? = null
                try {
                    check(phase.get() == Phase.MAINTENANCE) { "OpenCode was disposed before maintenance started" }
                    fun requireIdle() {
                        check(!hasHostWork() && transport.isIdleForOfflineMaintenance()) { "Active host work prevents offline maintenance" }
                        if (transport.apiVersion == 2) OfflineMaintenancePreflight.requireIdle { path, options -> transport.request("GET", path, options = options) }
                        else check(readRestartBlockers().get("totalSessionCount").asInt == 0) { "Active work or pending decisions prevent offline maintenance" }
                    }
                    requireIdle()
                    check(process.refreshOwnership(takeover = true)) { "Offline maintenance requires verified process ownership" }
                    check(awaitLaunchClaim(disposeGeneration.get())) { "OpenCode connection changed" }
                    requireIdle()
                    check(phase.compareAndSet(Phase.MAINTENANCE, Phase.RESTARTING)) { "OpenCode was disposed before maintenance started" }
                    disposeGeneration.incrementAndGet()
                    tornDown = true
                    transport.stopEventStream()
                    transport.abortRequests()
                    transport.clearPendingAttentionRequests()
                    process.stop()
                    stopped = true
                    serverVersion.set(null)
                    transport.resetProtocol()
                    setStatus(ServerStatus.Stopped)
                    value = operation()
                } catch (error: Throwable) {
                    failure = error
                } finally {
                    if (stopped && phase.compareAndSet(Phase.RESTARTING, Phase.STARTING)) {
                        // Cancellation must not strand the server offline. All SQLite resources are closed first.
                        Thread.interrupted()
                        cli.clearCache()
                        runStart(claimHeld = true)
                        if (status.get() !is ServerStatus.Running) {
                            val restartFailure = IllegalStateException("OpenCode restart after maintenance failed: ${status.get()}")
                            failure?.let(restartFailure::addSuppressed)
                            failure = restartFailure
                        }
                    }
                    try { process.endLaunch() } catch (error: Throwable) {
                        if (failure == null) failure = error else failure.addSuppressed(error)
                    }
                    phase.compareAndSet(Phase.RESTARTING, Phase.IDLE)
                    phase.compareAndSet(Phase.MAINTENANCE, Phase.IDLE)
                    if (tornDown && !stopped && phase.get() == Phase.IDLE) {
                        // The stop failed after the stream was torn down: reconnect
                        // rather than leave a Running status with no events.
                        serverVersion.set(null)
                        transport.resetProtocol()
                        setStatus(ServerStatus.Stopped)
                        ensureStarted()
                    }
                    if (phase.get() == Phase.DISPOSING) {
                        try { process.disconnect() } catch (error: Throwable) {
                            if (failure == null) failure = error else failure.addSuppressed(error)
                        }
                        if (failure == null) failure = java.util.concurrent.CancellationException("OpenCode was disposed during maintenance")
                    }
                    offlineRunning.set(false)
                    offlineResult.compareAndSet(result, null)
                    failure?.let { result.completeExceptionally(it) } ?: run {
                        @Suppress("UNCHECKED_CAST")
                        result.complete(value as T)
                    }
                }
            }
        } catch (failure: Exception) {
            offlineResult.compareAndSet(result, null)
            phase.compareAndSet(Phase.RESTARTING, Phase.IDLE)
            phase.compareAndSet(Phase.MAINTENANCE, Phase.IDLE)
            throw failure
        }
        var interrupted = false
        try {
            while (true) {
                try { return result.get() }
                catch (_: InterruptedException) { interrupted = true }
                catch (failure: java.util.concurrent.ExecutionException) { throw failure.cause ?: failure }
            }
        } finally { if (interrupted) Thread.currentThread().interrupt() }
    }

    /** Repoints REST scoping and the event stream at another workspace root. */
    fun activateDirectory(directory: String?) {
        val normalized = OpenCodeRequestScope.normalizeDirectory(directory)
        if (!transport.rescope(normalized)) return
        if (status.get() is ServerStatus.Running) {
            admission.expectStream()
            transport.startEventStream(normalized, promoteDirectoryImmediately = false)
        }
    }

    // --- Status ---------------------------------------------------------------

    private fun setStatus(next: ServerStatus) {
        val previous = status.getAndSet(normalizeRunning(next, status.get()))
        val current = status.get()
        if (previous == current) return
        if (current !is ServerStatus.Running) versionInfoEpoch.incrementAndGet()
        statusListeners.forEach { runCatching { it(current) } }
    }

    /**
     * Preserves the event-stream health across status updates that do not mention
     * it. Port of `normalizeRunningStatus`: a plain `running` status must not
     * silently claim a healthy stream.
     */
    private fun normalizeRunning(next: ServerStatus, previous: ServerStatus): ServerStatus {
        if (next !is ServerStatus.Running) return next
        if (previous !is ServerStatus.Running) return next
        return next
    }

    private fun applyEventStreamState(state: EventStreamState) {
        val current = status.get()
        if (current !is ServerStatus.Running) return
        if (state == EventStreamState.DEGRADED && !isAttachOnly()) {
            val pid = process.registeredPid
            if (pid != null && !ProcessHandle.of(pid).map { it.isAlive }.orElse(false) && recoverRegisteredServer(disposeGeneration.get())) return
        }
        if (current.eventStream == state) return
        setStatus(current.copy(eventStream = state))
    }

    /** Followers reconnect through the shared registration, never stop the former owner's process. */
    private fun recoverRegisteredServer(generation: Int, reason: String = "OpenCode stopped unexpectedly.", observedExit: Boolean = false): Boolean {
        if (process.registeredPid == null || isAttachOnly() || scheduler.isShutdown) return false
        scheduler.execute {
            if (disposeGeneration.get() != generation || phase.get() != Phase.IDLE || status.get() !is ServerStatus.Running) return@execute
            if (System.currentTimeMillis() - runningSince >= 30_000) {
                recoveryAttempts = 0
                ignoreFailuresBefore = runningSince + 30_000
            }
            followsManagedRegistration = true
            if (observedExit) runCatching { process.recordFailure(ServerOwnership.Failure(recoveryAttempts, reason, System.currentTimeMillis())) }
            val current = Outage(disposeGeneration.incrementAndGet(), reason)
            outage.set(current)
            transport.stopEventStream()
            transport.abortRequests()
            transport.clearPendingAttentionRequests()
            process.disconnect()
            admission.reset()
            serverVersion.set(null)
            transport.resetProtocol()
            setStatus(ServerStatus.Starting())
            scheduler.schedule({ supervise(current) }, 1000L shl recoveryAttempts.coerceIn(0, 2), TimeUnit.MILLISECONDS)
        }
        return true
    }

    override fun dispose() {
        val starting = phase.getAndSet(Phase.DISPOSING) in setOf(Phase.STARTING, Phase.RESTARTING)
        disposeGeneration.incrementAndGet()
        admission.reset()
        transport.dispose()
        scheduler.shutdownNow()
        // A start in progress stops the server it has not confirmed. Letting go first would leave it running.
        runCatching { scheduler.awaitTermination(if (starting) DISPOSE_START_TIMEOUT_MS else 2_000L, TimeUnit.MILLISECONDS) }
        if (!offlineRunning.get()) {
            offlineResult.getAndSet(null)?.completeExceptionally(java.util.concurrent.CancellationException("OpenCode was disposed before maintenance started"))
            runCatching { process.disconnect() }.onFailure { log.warn("Could not relinquish OpenCode ownership", it) }
        }
        statusListeners.clear()
        eventListeners.clear()
        setStatus(ServerStatus.Stopped)
    }

    companion object {
        private const val STARTUP_TIMEOUT_MS = 30_000L
        private const val DISPOSE_GRACE_MS = 1_000L
        private const val DISPOSE_START_TIMEOUT_MS = 5_000L
        private const val HEALTH_POLL_INTERVAL_MS = 250L
    }
}
