package varro.server

import com.google.gson.JsonObject
import varro.protocol.Json
import varro.protocol.asObjectOrNull
import varro.protocol.str
import varro.protocol.long
import varro.protocol.obj
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.attribute.PosixFilePermissions
import java.util.UUID
import java.util.concurrent.TimeUnit

/** Wire-compatible with the Varro family's version 1 leases and claim files. */
internal class ServerOwnership(
    configuredPort: Int,
    private val directory: Path = sharedDirectory(),
    private val temporaryDirectory: Path = Path.of(System.getenv("TMPDIR") ?: System.getProperty("java.io.tmpdir")),
    private val inspect: ProcessIdentity = ProcessIdentity(),
    private val verifyCredentials: (Connection) -> Boolean = RegisteredConnectionVerifier()::verify,
    private val verifyReplacement: (Connection, Long, () -> Boolean) -> Boolean = RegisteredConnectionVerifier()::verify,
    private val processHandle: (Long) -> ProcessHandle? = { ProcessHandle.of(it).orElse(null) },
    private val runtimeTemporaryDirectory: Path = Path.of(System.getProperty("java.io.tmpdir")),
) {
    internal data class Connection(val port: Int, val password: String?, val username: String = "opencode")
    private val host = UUID.randomUUID().toString()
    private val hostPid = ProcessHandle.current().pid()
    private val name = "varro-opencode-server-$configuredPort.json"
    internal var path: Path = directory.resolve(name).let { shared ->
        val legacy = temporaryDirectory.resolve(name)
        if (System.getenv("VARRO_TEST_STATE_ROOT").isNullOrBlank() && !Files.exists(shared) &&
            (record(legacy) != null || record(Path.of("$legacy.managed"), false) != null || connectionRecord(Path.of("$legacy.credentials")) != null)) legacy else shared
    }
        private set
    private val marker get() = Path.of("$path.managed")
    private val claim get() = Path.of("$path.claim")
    private var launchClaim: JsonObject? = null
    private data class Attachment(val source: Path, val record: JsonObject, val connection: Connection)
    @Volatile private var attachment: Attachment? = null
    @Volatile private var admitted: JsonObject? = null
    private var verifiedAt = 0L
    var replacementRecovered = false
        private set
    val credentialOnly: Boolean get() = attachment != null
    val registeredPid: Long? get() = admitted?.get("pid")?.asLong

    /** The process of a lease that was matched for this port, while it is still running. */
    fun registeredListener(port: Int): Long? = admitted?.takeIf { it.get("port").asInt == port }?.long("pid")?.takeIf(inspect::alive)

    /** Discovery keeps the original coordination key, even when another editor configured it. */
    @Synchronized fun connection(port: Int? = null, password: String? = null, recoverReplacement: Boolean = false,
        scanOtherKeys: Boolean = port != null,
        isCancelled: () -> Boolean = { false }): Connection? {
        fun checkCurrent() {
            if (isCancelled() || Thread.currentThread().isInterrupted) throw java.util.concurrent.CancellationException("OpenCode registration recovery cancelled")
        }
        checkCurrent()
        replacementRecovered = false
        val candidates = linkedSetOf(path)
        if (scanOtherKeys && port != null) {
            val directories = if (System.getenv("VARRO_TEST_STATE_ROOT").isNullOrBlank()) listOf(directory, temporaryDirectory) else listOf(directory)
            directories.distinct().filter { Files.exists(it) }.forEach { root ->
                Files.list(root).use { files -> files.filter {
                    it.fileName.toString().matches(Regex("varro-opencode-server-\\d+\\.json(?:\\.managed|\\.credentials)?"))
                }.sorted().forEach { candidates.add(Path.of(it.toString().removeSuffix(".managed").removeSuffix(".credentials"))) } }
            }
        }
        val records = candidates.mapNotNull { candidate ->
            val lease = record(candidate)
            val value = lease ?: if (!Files.exists(candidate)) record(Path.of("$candidate.managed"), false) else null
            value?.let { candidate to it }
        }
        val matching = records.filter { (_, value) -> (port == null || value.get("port").asInt == port) && runCatching { matches(value) }.getOrDefault(false) }
        check(matching.size <= 1) { "Conflicting Varro server registrations; ownership records were left untouched" }
        matching.singleOrNull()?.let { (candidate, value) ->
            checkCurrent()
            check(launchClaim == null || path == candidate) { "Cannot change the Varro coordination key during a launch" }
            path = candidate
            attachment = null
            admitted = value.deepCopy()
            val companion = connectionRecord(Path.of("$candidate.credentials"))
                ?.takeIf { it.str("owner") == value.str("owner") && it.get("port") == value.get("port") }
            return if (value.str("password") == null && companion != null) credentials(companion) else credentials(value)
        }
        if (recoverReplacement && port != null && password != null) {
            recoverDiscoveredReplacement(records, port, password, isCancelled)?.let { return it }
        }
        // A private credential proves attachment only, never authority over a replacement PID.
        for (candidate in candidates) {
            val values = listOfNotNull(connectionRecord(Path.of("$candidate.credentials")), record(candidate))
            for (value in values) {
                checkCurrent()
                val connection = credentials(value)
                if (port != null && connection.port != port && (password == null || password != connection.password)) continue
                val target = if (port == null) connection else connection.copy(port = port)
                if (target.password == null || !verifyCredentials(target)) continue
                checkCurrent()
                val source = if (value.has("pid")) candidate else Path.of("$candidate.credentials")
                if (read(source) != value) continue
                check(launchClaim == null || path == candidate) { "Cannot change the Varro coordination key during a launch" }
                path = candidate
                attachment = Attachment(source, value.deepCopy(), target)
                admitted = null
                verifiedAt = System.currentTimeMillis()
                return target
            }
        }
        attachment = null
        admitted = null
        return null
    }

    /** Only explicit service discovery can recover lifecycle ownership from a retired private lease. */
    private fun recoverDiscoveredReplacement(records: List<Pair<Path, JsonObject>>, port: Int, password: String,
        isCancelled: () -> Boolean): Connection? {
        fun checkCurrent() {
            if (isCancelled() || Thread.currentThread().isInterrupted) throw java.util.concurrent.CancellationException("OpenCode replacement recovery cancelled")
        }
        checkCurrent()
        val candidates = records.filter { (_, value) -> value.get("version")?.asInt == 1 && value.str("password") == password }
        if (candidates.isEmpty()) return null
        val pid = runCatching { inspect.listeners(port).singleOrNull() }.getOrNull() ?: return null
        val executable = runCatching { inspect.executable(pid) }.getOrNull() ?: return null
        val birth = runCatching { inspect.birth(pid) }.getOrNull() ?: return null
        val account = inspect.account(pid)
        fun accountMatches(value: ProcessIdentity.Account): Boolean = value.sameUser != false &&
            (value.sameUser != true || value.identity != null) &&
            (value.identity == null || value.identity.startsWith("$pid:$birth:"))
        if (!accountMatches(account)) return null
        val compatible = candidates.filter { (_, value) -> inspect.matchesExecutable(value.str("executable")!!, executable) }
        if (compatible.isEmpty() || compatible.any { (_, value) -> !runCatching { retired(value) }.getOrDefault(false) }) return null
        val (selectedPath, previous) = compatible.sortedWith(compareByDescending<Pair<Path, JsonObject>> { it.second.get("createdAt").asDouble }
            .thenBy { it.first.toString() }).first()
        val connection = Connection(port, password, previous.str("username") ?: "opencode")
        if (!verifyReplacement(connection, pid, isCancelled)) return null
        checkCurrent()
        val previousPath = path
        check(launchClaim == null || path == selectedPath) { "Cannot change the Varro coordination key during a launch" }
        path = selectedPath
        var recovered = false
        try {
            val result = coordinated {
                val current = record(path)
                if (current != previous) {
                    if (current != null && current.str("password") == password && current.str("username") == previous.str("username") && matches(current)) {
                        checkCurrent()
                        attachment = null
                        admitted = current.deepCopy()
                        replacementRecovered = true
                        return@coordinated credentials(current)
                    }
                    error("The Varro registration changed during shared-service recovery; retry")
                }
                val lease = Json.obj("version" to 1, "pid" to pid, "port" to port, "executable" to executable,
                    "birthIdentity" to birth, "owner" to UUID.randomUUID().toString(), "createdAt" to System.currentTimeMillis(),
                    "portMode" to "auto", "password" to password)
                if (connection.username != "opencode") lease.addProperty("username", connection.username)
                identifyHost(lease)
                val verifiedAccount = inspect.account(pid)
                check(accountMatches(verifiedAccount) && (account.identity == null || verifiedAccount.identity == account.identity) &&
                    retired(current) && matches(lease)) { "The OpenCode listener changed during shared-service recovery; it was left untouched" }
                checkCurrent()
                // A replacement did not inherit the retired launch's injected config or owner token.
                write(marker, lease.deepCopy().apply {
                    listOf("version", "host", "hostPid", "hostBirthIdentity", "state", "password", "username").forEach(::remove)
                })
                write(path, lease)
                if (isCancelled() || Thread.currentThread().isInterrupted) {
                    write(path, lease.apply { addProperty("state", "relinquished") })
                    checkCurrent()
                }
                attachment = null
                admitted = lease.deepCopy()
                replacementRecovered = true
                credentials(lease)
            }
            check(result != null) { "Another Varro window is recovering the shared OpenCode service; retry shortly" }
            recovered = true
            return result
        } finally {
            if (!recovered) path = previousPath
        }
    }

    /** Every request calls this. A managed server has nothing to verify, so it must not wait for a slow process probe. */
    fun verifyConnection(port: Int, reconnect: Boolean = false) {
        if (attachment != null) verifyAttachment(port, reconnect)
    }

    @Synchronized private fun verifyAttachment(port: Int, reconnect: Boolean) {
        val saved = attachment ?: return
        check(port == saved.connection.port && read(saved.source) == saved.record) { "Registered OpenCode endpoint or credentials changed; reconnect to verify them" }
        if (!reconnect && System.currentTimeMillis() - verifiedAt < 1000) return
        check(verifyCredentials(saved.connection) && read(saved.source) == saved.record) {
            "Registered OpenCode connection changed; reconnect to verify it"
        }
        verifiedAt = System.currentTimeMillis()
    }

    /** One fresh identity check can recover the original lease, never promote credentials alone. */
    @Synchronized fun recheckAttachment(port: Int, isCancelled: () -> Boolean = { false }): Boolean {
        fun checkCurrent() {
            if (isCancelled() || Thread.currentThread().isInterrupted)
                throw java.util.concurrent.CancellationException("OpenCode registration recovery cancelled")
        }
        checkCurrent()
        val saved = attachment ?: return false
        if (port != saved.connection.port || read(saved.source) != saved.record) return false
        val lease = record(path) ?: if (!Files.exists(path)) record(marker, false) else null
        if (lease == null || lease.get("port").asInt != port || lease.str("owner") != saved.record.str("owner") ||
            (saved.source == path && lease != saved.record) ||
            (lease.str("password") != null && credentials(lease) != saved.connection) || !matches(lease)) return false
        checkCurrent()
        if (read(saved.source) != saved.record || (record(path) ?: if (!Files.exists(path)) record(marker, false) else null) != lease) return false
        checkCurrent()
        admitted = lease.deepCopy()
        attachment = null
        return true
    }

    /** Host handoff is harmless; a changed listener or launch registration needs fresh startup. */
    @Synchronized fun registrationChanged(): Boolean {
        val expected = admitted ?: return false
        val recorded = record(path) ?: if (!Files.exists(path)) record(marker, false) else return false
        if (recorded != null && listOf("owner", "pid", "port", "executable", "birthIdentity").any { recorded.get(it) != expected.get(it) }) return true
        val inspection = inspectLease(expected)
        check(!inspection.inconclusive) { "The managed OpenCode listener could not be verified; its registration was retained for recovery. ${inspection.reason}" }
        if (!inspection.matches) com.intellij.openapi.diagnostic.logger<ServerOwnership>().info(
            "OpenCode process identity changed; fresh connection verification is required. ${inspection.reason}")
        return !inspection.matches
    }

    @Synchronized fun refresh(port: Int, takeover: Boolean = false, password: String? = null, username: String = "opencode"): Boolean {
        if (credentialOnly) return false
        return coordinated {
            val lease = record(path) ?: if (!Files.exists(path)) record(marker, false)?.apply {
                addProperty("version", 1)
                addProperty("state", "relinquished")
                password?.let { addProperty("password", it) }
                if (password != null && username != "opencode") addProperty("username", username)
            } else null
            if (lease == null || lease.get("port").asInt != port || !matches(lease)) return@coordinated false
            if (lease.str("host") != host && lease.str("state") == "active" && !takeover && hostAlive(lease)) return@coordinated false
            identifyHost(lease)
            write(path, lease)
            admitted = lease.deepCopy()
            true
        } ?: false
    }

    @Synchronized fun register(port: Int, launchedPid: Long, password: String? = null, username: String = "opencode", configPath: Path? = null): Boolean = coordinated {
        val pid = inspect.listeners(port).singleOrNull() ?: return@coordinated false
        var ancestor = ProcessHandle.of(pid).orElse(null)
        while (ancestor != null && ancestor.pid() != launchedPid) ancestor = ancestor.parent().orElse(null)
        if (ancestor == null) return@coordinated false
        val existing = record(path)
        if (existing != null && !retired(existing)) return@coordinated false
        val lease = Json.obj("version" to 1, "pid" to pid, "port" to port,
            "executable" to inspect.executable(pid), "birthIdentity" to inspect.birth(pid),
            "owner" to (launchClaim.obj("launch").str("owner") ?: UUID.randomUUID().toString()), "createdAt" to System.currentTimeMillis())
        identifyHost(lease)
        configPath?.let {
            check(Files.isRegularFile(it, NOFOLLOW_LINKS) && !Files.isSymbolicLink(it.parent)) { "Unsafe managed runtime configuration" }
            privateWrite(it.parent.resolve("owner.json"), Json.stringify(Json.obj("pid" to pid, "owner" to lease.str("owner"))))
            lease.addProperty("configPath", it.toString())
        }
        password?.let { lease.addProperty("password", it) }
        if (username != "opencode") lease.addProperty("username", username)
        write(marker, lease.deepCopy().apply {
            listOf("version", "host", "hostPid", "hostBirthIdentity", "state", "password", "username").forEach(::remove)
        })
        write(path, lease)
        attachment = null
        admitted = lease.deepCopy()
        password?.let {
            runCatching { writeConnection(port, it, username, lease.str("owner")!!) }
                .onFailure { failure -> com.intellij.openapi.diagnostic.logger<ServerOwnership>().warn("Could not retain independent OpenCode connection credentials", failure) }
        }
        true
    } ?: false

    /** Missing temporary configuration is a repair candidate, never process-ownership evidence. */
    @Synchronized fun needsRuntimeConfigRecovery(): Boolean {
        if (credentialOnly) return false
        val lease = record(path) ?: return false
        if (lease.str("host") != host || lease.str("state") != "active") return false
        val config = lease.str("configPath")?.let(Path::of) ?: return true
        if (config.fileName.toString() != "opencode.json" ||
            config.parent?.fileName?.toString()?.let { it.startsWith("varro-opencode-config-") || it.startsWith("varro-openjet-config-") } != true) return false
        if (!config.isAbsolute || config.normalize() != config || Files.isSymbolicLink(config) || Files.isSymbolicLink(config.parent)) return false
        val temporary = runCatching { runtimeTemporaryDirectory.toRealPath() }.getOrNull() ?: return false
        val parent = config.parent
        if (Files.exists(parent, NOFOLLOW_LINKS)) {
            if (!Files.isDirectory(parent, NOFOLLOW_LINKS) || runCatching { parent.toRealPath().parent }.getOrNull() != temporary) return false
        } else if (runCatching { parent.parent.toRealPath() }.getOrNull() != temporary) return false
        if (!Files.notExists(config, NOFOLLOW_LINKS)) return false
        val ownerPath = config.parent.resolve("owner.json")
        if (Files.notExists(ownerPath, NOFOLLOW_LINKS)) return true
        if (!Files.isRegularFile(ownerPath, NOFOLLOW_LINKS)) return false
        val owner = runCatching { read(ownerPath) }.getOrNull() ?: return false
        return owner.get("pid") == lease.get("pid") && owner.str("owner") == lease.str("owner")
    }

    @Synchronized fun <T> withLaunchClaim(action: () -> T): T {
        if (launchClaim != null) return action()
        check(beginLaunch()) { "Another Varro host is preparing OpenCode" }
        try { return action() } finally { endLaunch() }
    }

    @Synchronized fun retainConnection(port: Int, password: String, username: String): Boolean {
        val connection = Connection(port, password, username)
        if (!verifyCredentials(connection)) return false
        return coordinated {
            val value = writeConnection(port, password, username, launchClaim.obj("launch").str("owner") ?: UUID.randomUUID().toString())
            attachment = Attachment(Path.of("$path.credentials"), value, connection)
            admitted = null
            verifiedAt = System.currentTimeMillis()
            true
        } ?: false
    }

    private fun writeConnection(port: Int, password: String, username: String, owner: String): JsonObject =
        Json.obj("version" to 1, "port" to port, "password" to password, "owner" to owner,
            "createdAt" to System.currentTimeMillis()).apply {
            if (username != "opencode") addProperty("username", username)
            write(Path.of("$path.credentials"), this)
        }

    /** Hold the family claim across spawn, confirmation and publication. */
    @Synchronized fun beginLaunch(): Boolean {
        check(launchClaim == null) { "An OpenCode launch is already in progress" }
        val own = acquireClaim(stopInterrupted = true) ?: return false
        launchClaim = own
        return true
    }

    /** [pid] is null if the host died before it could save it. */
    data class InterruptedLaunch(val pid: Long?)

    /** The launch in a dead host's claim, which it may have started without publishing. */
    fun interruptedLaunch(): InterruptedLaunch? = runCatching {
        val old = read(claim) ?: return null
        val launch = old.obj("launch") ?: return null
        if (old.long("hostPid") == null || hostAlive(old)) null else InterruptedLaunch(launch.long("pid"))
    }.getOrNull()

    @Synchronized fun assertLaunchAllowed() {
        check(launchClaim != null && read(claim) == launchClaim) { "OpenCode launch requires the shared Varro claim" }
        val unresolved = Path.of("$path.unresolved")
        if (Files.exists(unresolved, NOFOLLOW_LINKS)) {
            val value = read(unresolved)
            check(value?.obj("launch") != null && settleLaunch(value, null)) { "Previous OpenCode launch could not be verified" }
            Files.deleteIfExists(unresolved)
        }
        val existing = record(path) ?: if (!Files.exists(path)) record(marker, false) else error("Invalid OpenCode ownership record; it was left untouched")
        check(existing != null || !Files.exists(marker)) { "Invalid OpenCode ownership marker; it was left untouched" }
        check(existing == null || retired(existing)) { "A registered OpenCode process is still alive or cannot be verified; it was left untouched" }
    }

    @Synchronized fun recordSpawn(port: Int): String {
        val own = checkNotNull(launchClaim)
        val token = UUID.randomUUID().toString()
        val next = own.deepCopy().apply { add("launch", Json.obj("port" to port, "owner" to token)) }
        write(claim, next)
        launchClaim = next
        return token
    }

    /** The PID goes first: reading the start identity can take a second on Windows, and this host can die meanwhile. */
    @Synchronized fun recordSpawnPid(pid: Long) {
        fun save(change: JsonObject.() -> Unit) {
            val next = checkNotNull(launchClaim).deepCopy()
            next.obj("launch")!!.change()
            write(claim, next)
            launchClaim = next
        }
        save { addProperty("pid", pid) }
        val birth = runCatching { inspect.birth(pid) }.getOrNull() ?: return
        save { addProperty("birthIdentity", birth) }
    }

    @Synchronized fun recordUnresolved() = write(Path.of("$path.unresolved"), checkNotNull(launchClaim))

    @Synchronized fun settleTerminatedLaunch() {
        val current = checkNotNull(launchClaim)
        if (runCatching { settleLaunch(current, null) }.getOrDefault(false)) return
        recordUnresolved()
        error("Previous OpenCode launch could not be verified")
    }

    data class Failure(val count: Int, val reason: String, val at: Long)
    fun replacementEvidence(): String? {
        val lease = record(path)
        if (lease != null && inspect.alive(lease.long("pid")!!)) return "lease:${lease.str("owner")}"
        return connectionRecord(Path.of("$path.credentials"))?.let { "connection:${it.str("owner")}:${it.long("createdAt")}" }
    }
    fun failure(): Failure? {
        val value = read(Path.of("$path.failure")) ?: return null
        val at = value.long("at") ?: return null
        val now = System.currentTimeMillis()
        val reset = read(Path.of("$path.failure-reset")).long("at") ?: 0
        if (now - at !in 0..600_000L || reset in at..now) return null
        return Failure(value.long("count")?.coerceIn(0, 100)?.toInt() ?: return null, value.str("reason")?.take(1000) ?: return null, at)
    }
    fun recordFailure(value: Failure) {
        if ((failure()?.at ?: 0) <= value.at) write(Path.of("$path.failure"), Json.obj("count" to value.count, "at" to value.at, "reason" to value.reason))
    }
    fun resetFailure() = write(Path.of("$path.failure-reset"), Json.obj("at" to System.currentTimeMillis()))

    /**
     * No signals unless the dead host's private claim still identifies an unpublished process.
     * [recordedAt] is when the claim file was last written, or null when it does not date the launch.
     * Only a new start may stop that process. Without [maySignal] it stays unsettled.
     */
    private fun settleLaunch(value: JsonObject, recordedAt: Long?, maySignal: Boolean = true): Boolean {
        val launch = value.obj("launch") ?: return true
        val token = launch.str("owner")?.takeIf(String::isNotBlank) ?: return false
        val port = launch.long("port")?.takeIf { it in 1..65535 }?.toInt() ?: return false
        val pid = launch.long("pid")
        val created = value.long("createdAt") ?: return false
        val recent = System.currentTimeMillis() - created < 60_000
        var damaged = false
        for (file in listOf(path, marker, Path.of("$path.credentials"))) {
            val publication = when (file) {
                path -> record(path)
                marker -> record(marker, false)
                else -> connectionRecord(file)
            }
            if (publication == null && Files.exists(file, NOFOLLOW_LINKS)) damaged = true
            if (publication != null && (publication.str("owner") == token || pid != null && publication.long("pid") == pid)) return true
        }
        if (damaged) return !recent && inspect.listeners(port).isEmpty()
        fun stop(candidate: Long, identified: () -> Boolean): Boolean {
            val handle = processHandle(candidate) ?: return true
            // A launcher such as cmd.exe can end without its server, which is unreachable through it afterwards.
            val tree = linkedSetOf<ProcessHandle>()
            for (force in listOf(false, true)) {
                if (!handle.isAlive) break
                if (!maySignal || !identified()) return false
                handle.descendants().use { children -> children.forEach(tree::add) }
                if (force) handle.destroyForcibly() else handle.destroy()
                try { handle.onExit().get(2, TimeUnit.SECONDS) } catch (_: java.util.concurrent.TimeoutException) { }
            }
            return !handle.isAlive && stopTree(tree)
        }
        val listener = inspect.listeners(port).singleOrNull()
        if (listener != null && inspect.launchToken(listener) == token && !stop(listener) {
                inspect.listeners(port) == setOf(listener) && inspect.launchToken(listener) == token
            }) return false
        if (pid == null) return !recent && inspect.listeners(port).isEmpty()
        if (inspect.alive(pid)) {
            val birth = launch.str("birthIdentity")
            fun identified() = if (birth != null) inspect.matchesBirth(birth, inspect.birth(pid), created)
                // The host died before it could save the start identity. A process that took over the PID started later.
                else recordedAt != null && inspect.startedAt(pid)?.let { it in created - 1000..recordedAt + 1000 } == true
            if (!maySignal && identified()) return false
            if (!stop(pid, ::identified)) return !recent && inspect.listeners(port).isEmpty()
        }
        return !recent || inspect.listeners(port).isEmpty()
    }

    /** Process handles include the start time, so a reused PID is never signalled. */
    private fun stopTree(processes: Collection<ProcessHandle>): Boolean {
        val tree = LinkedHashSet(processes)
        for (force in listOf(false, true)) {
            val alive = tree.filter { it.isAlive }
            if (alive.isEmpty()) return true
            for (process in alive) {
                process.descendants().use { children -> children.forEach(tree::add) }
                if (force) process.destroyForcibly() else process.destroy()
            }
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            while (tree.any { it.isAlive } && System.nanoTime() < deadline) Thread.sleep(25)
        }
        return tree.none { it.isAlive }
    }

    val holdsLaunchClaim: Boolean @Synchronized get() = launchClaim != null

    @Synchronized fun endLaunch() {
        launchClaim?.let { if (read(claim) == it) Files.deleteIfExists(claim) }
        launchClaim = null
    }

    @Synchronized fun relinquish() = coordinated {
        if (credentialOnly) return@coordinated
        record(path)?.takeIf { it.str("host") == host && matches(it) }?.let {
            it.addProperty("state", "relinquished")
            write(path, it)
        }
    }

    /** Keep the cross-product claim for the entire stop, not just its authorization. */
    @Synchronized fun stop(graceMs: Long): Boolean = coordinated {
        if (credentialOnly) return@coordinated false
        val lease = record(path) ?: return@coordinated false
        if (lease.str("host") != host || lease.str("state") != "active" || !matches(lease)) return@coordinated false
        val process = processHandle(lease.get("pid").asLong) ?: return@coordinated false
        process.destroy()
        try { process.onExit().get(graceMs, TimeUnit.MILLISECONDS) } catch (_: java.util.concurrent.TimeoutException) {
            // Exit can race the timeout and OS identity reads after the graceful signal.
            // A live, unverifiable process still cannot authorize escalation or cleanup.
            val stillOwned = try { process.isAlive && matches(lease) } catch (failure: Exception) {
                if (process.isAlive) throw failure
                false
            }
            if (stillOwned) {
                process.descendants().use { children -> children.forEach { it.destroyForcibly() } }
                process.destroyForcibly()
                process.onExit().get(2, TimeUnit.SECONDS)
            } else if (process.isAlive) return@coordinated false
        }
        Files.deleteIfExists(path)
        if (record(marker, false)?.str("owner") == lease.str("owner")) Files.deleteIfExists(marker)
        val companion = Path.of("$path.credentials")
        if (connectionRecord(companion)?.str("owner") == lease.str("owner")) Files.deleteIfExists(companion)
        admitted = null
        true
    } ?: false

    private fun identifyHost(lease: JsonObject) {
        lease.addProperty("host", host)
        lease.addProperty("hostPid", hostPid)
        lease.addProperty("hostBirthIdentity", inspect.birth(hostPid))
        lease.addProperty("state", "active")
    }

    private fun hostAlive(lease: JsonObject): Boolean {
        val pid = lease.get("hostPid")?.asLong ?: return true
        if (!inspect.alive(pid)) return false
        val birth = lease.str("hostBirthIdentity") ?: return true
        return inspect.matchesBirth(birth, inspect.birth(pid), lease.get("createdAt").asLong)
    }

    private data class Inspection(val matches: Boolean, val reason: String = "", val inconclusive: Boolean = false)

    private fun matches(lease: JsonObject): Boolean = inspectLease(lease).matches

    private fun inspectLease(lease: JsonObject): Inspection {
        val pid = lease.get("pid").asLong
        val port = lease.get("port").asInt
        val listeners = inspect.listeners(port)
        if (listeners != setOf(pid)) return Inspection(false,
            "Expected PID $pid on port $port; observed listening PIDs: ${listeners.sorted().joinToString(", ").ifEmpty { "none" }}.",
            listeners.isEmpty() && inspect.alive(pid))
        val executable = inspect.executable(pid)
        if (!inspect.matchesExecutable(lease.str("executable")!!, executable))
            return Inspection(false, "Executable identity changed for PID $pid.")
        if (!inspect.matchesBirth(lease.str("birthIdentity")!!, inspect.birth(pid), lease.get("createdAt").asLong))
            return Inspection(false, "Birth identity changed for PID $pid.")
        return Inspection(true)
    }

    private fun retired(lease: JsonObject): Boolean {
        val pid = lease.get("pid").asLong
        return !inspect.alive(pid) || !inspect.matchesBirth(lease.str("birthIdentity")!!, inspect.birth(pid), lease.get("createdAt").asLong)
    }

    private fun acquireClaim(stopInterrupted: Boolean = false): JsonObject? {
        if (path.fileSystem.supportedFileAttributeViews().contains("posix")) {
            Files.createDirectories(path.parent, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")))
        } else Files.createDirectories(path.parent)
        check(!Files.isSymbolicLink(path.parent)) { "OpenCode ownership directory must not be a symlink" }
        if (path.parent != temporaryDirectory && path.fileSystem.supportedFileAttributeViews().contains("unix")) {
            val uid = Files.getAttribute(Path.of(System.getProperty("user.home")), "unix:uid")
            val mode = Files.getAttribute(path.parent, "unix:mode", NOFOLLOW_LINKS) as Int
            check(Files.getAttribute(path.parent, "unix:uid", NOFOLLOW_LINKS) == uid && mode and 63 == 0) {
                "OpenCode ownership directory is not private to this OS user; it was left untouched"
            }
        }
        val own = Json.obj("version" to 1, "host" to host, "hostPid" to hostPid,
            "hostBirthIdentity" to inspect.birth(hostPid), "createdAt" to System.currentTimeMillis())
        try {
            privateWrite(claim, Json.stringify(own))
        } catch (_: java.nio.file.FileAlreadyExistsException) {
            val old = read(claim) ?: return null
            val pid = old.get("hostPid")?.asLong ?: return null
            if (inspect.alive(pid) && (old.str("hostBirthIdentity") == null || hostAlive(old))) return null
            if (!reclaim(old, own, stopInterrupted)) return null
            try { privateWrite(claim, Json.stringify(own)) }
            catch (_: java.nio.file.FileAlreadyExistsException) { return null }
        }
        return own
    }

    /** Lock names include the exact on-disk bytes, matching other Varro hosts. */
    private fun reclaim(old: JsonObject, own: JsonObject, stopInterrupted: Boolean): Boolean {
        val observed = try { Files.readString(claim) } catch (_: java.nio.file.NoSuchFileException) { return false }
        if (Json.parseOrNull(observed) != old) return false
        val hash = java.security.MessageDigest.getInstance("SHA-256").digest(observed.toByteArray())
        val prefix = "$claim.reclaim-${java.util.HexFormat.of().formatHex(hash).take(16)}"
        val locks = mutableListOf<Path>()
        for (index in 0 until 16) {
            val lock = Path.of("$prefix-$index")
            locks.add(lock)
            try { privateWrite(lock, Json.stringify(own)) }
            catch (_: java.nio.file.FileAlreadyExistsException) {
                val holder = read(lock)
                if (holder == null) {
                    if (!Files.exists(lock) || System.currentTimeMillis() - Files.getLastModifiedTime(lock).toMillis() < 10_000) return false
                } else if (hostAlive(holder)) return false
                continue
            }
            var retired = false
            try {
                val recordedAt = Files.getLastModifiedTime(claim).toMillis()
                if (read(claim) != old || !settleLaunch(old, recordedAt, stopInterrupted) || read(claim) != old) return false
                retired = Files.deleteIfExists(claim)
                return retired
            } finally { (if (retired) locks.asReversed() else listOf(lock)).forEach { Files.deleteIfExists(it) } }
        }
        return false
    }

    private fun <T> coordinated(action: () -> T): T? {
        launchClaim?.let { check(read(claim) == it) { "OpenCode launch claim changed" }; return action() }
        val own = acquireClaim() ?: return null
        try { return action() } finally {
            if (read(claim) == own) Files.deleteIfExists(claim)
        }
    }

    private fun write(target: Path, value: JsonObject) {
        val temporary = Path.of("$target.$host.${UUID.randomUUID()}.tmp")
        try {
            privateWrite(temporary, Json.stringify(value) + "\n")
            for (attempt in 0..3) {
                try {
                    Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                    return
                } catch (failure: java.nio.file.FileSystemException) {
                    if (attempt == 3) throw failure
                    Thread.sleep(25L * (attempt + 1))
                }
            }
        } finally { Files.deleteIfExists(temporary) }
    }

    companion object {
        internal fun sharedDirectory(): Path {
            System.getenv("VARRO_TEST_STATE_ROOT")?.takeIf { it.isNotBlank() }?.let {
                val root = Path.of(it)
                require(root.isAbsolute) { "VARRO_TEST_STATE_ROOT must be absolute" }
                return root.resolve("servers")
            }
            val home = Path.of(System.getProperty("user.home"))
            val os = System.getProperty("os.name").lowercase()
            return when {
                os.contains("mac") -> home.resolve("Library/Application Support/Varro/servers")
                os.contains("windows") -> (System.getenv("LOCALAPPDATA")?.let(Path::of) ?: home.resolve("AppData/Local")).resolve("Varro/servers")
                else -> (System.getenv("XDG_STATE_HOME")?.let(Path::of) ?: home.resolve(".local/state")).resolve("varro/servers")
            }
        }

        private fun privateWrite(path: Path, text: String) {
            val attributes = if (path.fileSystem.supportedFileAttributeViews().contains("posix"))
                arrayOf(PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"))) else emptyArray()
            Files.newByteChannel(path, setOf(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE), *attributes).use {
                val bytes = java.nio.ByteBuffer.wrap(text.toByteArray(Charsets.UTF_8))
                while (bytes.hasRemaining()) it.write(bytes)
            }
        }

        private fun read(path: Path): JsonObject? = try {
            validatePrivateRecord(path)
            check(Files.size(path) <= 65536) { "OpenCode ownership record is too large" }
            Json.parseOrNull(Files.readString(path)).asObjectOrNull()
        } catch (_: java.nio.file.NoSuchFileException) { null }

        internal fun record(path: Path, lease: Boolean = true): JsonObject? = runCatching {
            read(path)?.takeIf { value ->
                fun integer(name: String, maximum: Long = 9007199254740991): Boolean {
                    val number = value.get(name)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }?.asDouble ?: return false
                    return number.isFinite() && number >= 1 && number <= maximum && number == kotlin.math.floor(number)
                }
                integer("pid") && integer("port", 65535) &&
                    listOf("executable", "birthIdentity", "owner").all { nonemptyString(value, it) } &&
                    value.get("createdAt").asJsonPrimitive.isNumber && value.get("createdAt").asDouble.isFinite() &&
                    validPassword(value) &&
                    validUsername(value) &&
                    (!value.has("portMode") || value.str("portMode") in listOf("auto", "fixed")) &&
                    (!value.has("configPath") || value.get("configPath").asJsonPrimitive.isString) &&
                    (!lease || (integer("version", 1) && nonemptyString(value, "host") &&
                        value.str("state") in listOf("active", "relinquished") &&
                        value.has("hostPid") == value.has("hostBirthIdentity") &&
                        (!value.has("hostPid") || (integer("hostPid") && nonemptyString(value, "hostBirthIdentity")))))
            }
        }.getOrNull()

        private fun credentials(value: JsonObject) = Connection(value.get("port").asInt, value.str("password"), value.str("username") ?: "opencode")

        private fun nonemptyString(value: JsonObject, name: String): Boolean = value.get(name)?.let {
            it.isJsonPrimitive && it.asJsonPrimitive.isString && it.asString.isNotBlank()
        } == true

        private fun validPassword(value: JsonObject): Boolean = !value.has("password") || value.get("password").let {
            it.isJsonPrimitive && it.asJsonPrimitive.isString && it.asString.length in 1..4096
        }

        private fun validUsername(value: JsonObject): Boolean = !value.has("username") ||
            (value.get("username").asJsonPrimitive.isString && !value.str("username").isNullOrBlank() && ':' !in value.str("username")!!)

        internal fun connectionRecord(path: Path): JsonObject? = runCatching {
            read(path)?.takeIf { value ->
                value.get("version")?.let { it.isJsonPrimitive && it.asJsonPrimitive.isNumber && it.asDouble == 1.0 } == true && value.get("port")?.let {
                    it.isJsonPrimitive && it.asJsonPrimitive.isNumber && it.asDouble == it.asInt.toDouble() && it.asInt in 1..65535
                } == true && nonemptyString(value, "owner") && value.get("createdAt")?.let {
                    it.isJsonPrimitive && it.asJsonPrimitive.isNumber && it.asDouble.isFinite()
                } == true && value.has("password") && validPassword(value) && validUsername(value)
            }
        }.getOrNull()

        private fun validatePrivateRecord(path: Path) {
            // A competing owner can remove its claim between filesystem reads. Unlike
            // isRegularFile, readAttributes distinguishes disappearance from an unsafe file.
            val attributes = Files.readAttributes(path, java.nio.file.attribute.BasicFileAttributes::class.java, NOFOLLOW_LINKS)
            check(attributes.isRegularFile) { "OpenCode ownership record is not a regular private file" }
            if (path.fileSystem.supportedFileAttributeViews().contains("unix")) {
                val uid = Files.getAttribute(Path.of(System.getProperty("user.home")), "unix:uid")
                val mode = Files.getAttribute(path, "unix:mode", NOFOLLOW_LINKS) as Int
                check(Files.getAttribute(path, "unix:uid", NOFOLLOW_LINKS) == uid && mode and 63 == 0) {
                    "OpenCode ownership record is not private to this OS user; it was left untouched"
                }
            }
        }
    }
}

/** A slow inspection is not evidence that the listener or its account changed. */
internal class ProcessInspectionTimeoutException : IllegalStateException("Process inspection timed out")

internal open class ProcessIdentity(osName: String = System.getProperty("os.name")) {
    data class Account(val sameUser: Boolean?, val identity: String? = null, val timedOut: Boolean = false)
    private val os = osName.lowercase()
    private val windows = os.contains("windows")
    private val mac = os.contains("mac")
    // GUI launches can omit /usr/sbin from PATH even when the system tool is available.
    private val macLsof = "/usr/sbin/lsof"
    open fun alive(pid: Long): Boolean = ProcessHandle.of(pid).map { it.isAlive }.orElse(false)
    open fun startedAt(pid: Long): Long? = ProcessHandle.of(pid).flatMap { it.info().startInstant() }.map { it.toEpochMilli() }.orElse(null)
    open fun launchToken(pid: Long): String? = runCatching {
        when {
            windows -> null
            mac -> Regex("""(?:^|\s)VARRO_SERVER_OWNER=([a-zA-Z0-9-]+)(?=\s|$)""")
                .find(command("ps", "eww", "-p", "$pid", "-o", "command="))?.groupValues?.get(1)
            else -> Files.newInputStream(Path.of("/proc/$pid/environ")).use { input ->
                input.readNBytes(1024 * 1024).toString(Charsets.UTF_8).split('\u0000')
                    .firstOrNull { it.startsWith("VARRO_SERVER_OWNER=") }?.substringAfter('=')
            }
        }
    }.getOrNull()
    /** Missing OS account evidence is unknown, never same-user proof. */
    open fun account(pid: Long): Account = runCatching {
        check(alive(pid)) { "OpenCode listener exited during account inspection" }
        if (windows) return@runCatching windowsAccount(pid)
        val start = birth(pid)
        val users = listOf(command("ps", "-p", "$pid", "-o", "uid="), command("id", "-u")).map(String::trim)
        check(users.size == 2 && users.all { it.isNotEmpty() } && alive(pid) && birth(pid) == start) { "Incomplete OpenCode account identity" }
        Account(users[0] == users[1], "$pid:$start:${users[0]}")
    }.getOrElse { Account(null, timedOut = it is ProcessInspectionTimeoutException) }
    /** One PowerShell run reads the start time on both sides of the account, since each run can take a second. */
    private fun windowsAccount(pid: Long): Account {
        val process = "Get-CimInstance Win32_Process -Filter 'ProcessId = $pid'"
        val evidence = powershell("\$p = $process; if (\$p) { \$o = Invoke-CimMethod -InputObject \$p -MethodName GetOwnerSid; \$q = $process; " +
            "if (\$q -and \$o.ReturnValue -eq 0) { \$p.CreationDate.ToUniversalTime().Ticks; \$q.CreationDate.ToUniversalTime().Ticks; " +
            "\$o.Sid; [System.Security.Principal.WindowsIdentity]::GetCurrent().User.Value } }").lines().map(String::trim).filter(String::isNotEmpty)
        check(evidence.size == 4 && evidence[0] == evidence[1] && alive(pid)) { "Incomplete OpenCode account identity" }
        return Account(evidence[2] == evidence[3], "$pid:win32:${evidence[0]}:${evidence[2]}")
    }
    /**
     * Java wraps an argument containing spaces in double quotes on Windows but leaves inner ones unescaped,
     * so they never reach PowerShell. Scripts must use single quotes.
     */
    private fun powershell(script: String): String {
        require('"' !in script) { "PowerShell scripts cannot contain double quotes" }
        return command("powershell.exe", "-NoProfile", "-Command", script)
    }
    protected open fun command(vararg arguments: String): String {
        val process = ProcessBuilder(*arguments).start()
        val output = java.util.concurrent.CompletableFuture.supplyAsync { process.inputStream.bufferedReader().use { it.readText() } }
        // Drain everything so the child cannot block, but retain only enough to explain a failure.
        val errors = java.util.concurrent.CompletableFuture.supplyAsync { process.errorStream.bufferedReader().use { reader ->
            val text = StringBuilder()
            val buffer = CharArray(1024)
            while (true) {
                val count = reader.read(buffer)
                if (count < 0) break
                if (text.length < 500) text.append(buffer, 0, minOf(count, 500 - text.length))
            }
            text.toString().replace(Regex("\\s+"), " ").trim()
        } }
        if (!process.waitFor(10, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            throw ProcessInspectionTimeoutException()
        }
        val result = output.get(2, TimeUnit.SECONDS).trim()
        val exit = process.exitValue()
        // Exit 1 without diagnostics is an ordinary "no match" from lsof, ps and Get-NetTCPConnection.
        val detail = if (exit == 0) "" else runCatching { errors.get(2, TimeUnit.SECONDS) }.getOrDefault("")
        check(exit == 0 || exit == 1 && (!windows || detail.isEmpty())) {
            "Process inspection failed: ${arguments[0]} exited with code $exit${if (detail.isEmpty()) "" else ": $detail"}"
        }
        return result
    }
    open fun listeners(port: Int): Set<Long> {
        if (windows) {
            try { return WindowsListeners.read(port) }
            catch (_: Exception) { /* A failed native read supplies no evidence. Inspect afresh below. */ }
            catch (_: LinkageError) { /* Older Windows/JNA installations retain the existing fallback. */ }
        }
        if (!windows && !mac) {
            val inodes = listOf("tcp", "tcp6").flatMap { protocol ->
                val file = Path.of("/proc/net/$protocol")
                if (!Files.exists(file)) emptyList() else Files.readAllLines(file).drop(1).mapNotNull { line ->
                    val fields = line.trim().split(Regex("\\s+"))
                    fields.getOrNull(9)?.takeIf { fields[3] == "0A" && fields[1].substringAfter(':').toInt(16) == port }
                }
            }.toSet()
            if (inodes.isEmpty()) return emptySet()
            return Files.list(Path.of("/proc")).use { processes ->
                processes.toList().mapNotNull { directory ->
                    val pid = directory.fileName.toString().toLongOrNull() ?: return@mapNotNull null
                    val found = runCatching { Files.list(directory.resolve("fd")).use { descriptors ->
                        descriptors.anyMatch { fd -> runCatching { Files.readSymbolicLink(fd).toString() }
                            .getOrNull()?.let { it.startsWith("socket:[") && it.removePrefix("socket:[").removeSuffix("]") in inodes } == true }
                    } }.getOrDefault(false)
                    pid.takeIf { found }
                }.toSet()
            }
        }
        val result = if (windows) powershell(
            "Get-NetTCPConnection -State Listen -LocalPort $port -ErrorAction SilentlyContinue | Select-Object -ExpandProperty OwningProcess")
        else command(macLsof, "-nP", "-iTCP:$port", "-sTCP:LISTEN", "-t")
        return result.lines().mapNotNull { it.trim().toLongOrNull() }.toSet()
    }
    open fun executable(pid: Long): String {
        val value = when {
            windows -> powershell("(Get-CimInstance Win32_Process -Filter 'ProcessId = $pid').ExecutablePath")
            !mac -> Files.readSymbolicLink(Path.of("/proc/$pid/exe")).toString()
            else -> {
                val executable = command(macLsof, "-nP", "-a", "-p", "$pid", "-d", "txt", "-Fn")
                    .lines().firstOrNull { it.startsWith("n") }?.drop(1)
                if (executable != null && Files.exists(Path.of(executable))) executable else {
                    val launch = command("ps", "-p", "$pid", "-o", "comm=")
                    runCatching { Path.of(launch).toRealPath().toString() }.getOrDefault(launch)
                }
            }
        }
        return value.also { check(it.isNotBlank()) { "Missing executable for PID $pid" } }
    }
    private val ownPid = ProcessHandle.current().pid()
    @Volatile private var ownWindowsBirth: String? = null
    open fun birth(pid: Long): String = when {
        // PowerShell costs up to a second per probe and this process cannot be reborn. macOS reports local time, so never cache it there.
        windows -> ownWindowsBirth?.takeIf { pid == ownPid } ?: ("win32:" + powershell(
            "\$p = Get-CimInstance Win32_Process -Filter 'ProcessId = $pid'; if (\$p) { \$p.CreationDate.ToUniversalTime().Ticks }"))
        mac -> "darwin:" + command("ps", "-p", "$pid", "-o", "lstart=").replace(Regex("\\s+"), " ")
        else -> {
            val ticks = Files.readString(Path.of("/proc/$pid/stat")).substringAfterLast(") ").split(Regex("\\s+"))[19]
            "linux:${Files.readString(Path.of("/proc/sys/kernel/random/boot_id")).trim()}:$ticks"
        }
    }.also {
        check(!it.endsWith(":")) { "Missing start identity for PID $pid" }
        if (windows && pid == ownPid) ownWindowsBirth = it
    }
    fun normalizeExecutable(value: String): String = when {
        windows -> value.trim().lowercase()
        mac -> value.trim()
        else -> value.trim().removeSuffix(" (deleted)")
    }
    fun matchesExecutable(recorded: String, observed: String): Boolean {
        val expected = normalizeExecutable(recorded)
        val actual = normalizeExecutable(observed)
        if (expected == actual) return true
        // Read fresh identities: macOS may alternate between hard-link names.
        return runCatching {
            val first = Files.readAttributes(Path.of(expected), java.nio.file.attribute.BasicFileAttributes::class.java)
            val second = Files.readAttributes(Path.of(actual), java.nio.file.attribute.BasicFileAttributes::class.java)
            first.isRegularFile && second.isRegularFile && first.fileKey() != null && first.fileKey() == second.fileKey() &&
                (!Path.of(expected).fileSystem.supportedFileAttributeViews().contains("unix") ||
                    (Files.getAttribute(Path.of(expected), "unix:ino") as Number).toLong() != 0L) &&
                Files.isSameFile(Path.of(expected), Path.of(actual))
        }.getOrDefault(false)
    }
    fun matchesBirth(expected: String, actual: String, createdAt: Long): Boolean {
        if (expected == actual) return true
        if (!expected.matches(Regex("linux:\\d+")) || !actual.startsWith("linux:")) return false
        val uptime = Files.readString(Path.of("/proc/uptime")).substringBefore(' ').toDouble() * 1000
        return expected == "linux:${actual.substringAfterLast(':')}" && createdAt >= System.currentTimeMillis() - uptime
    }
}
