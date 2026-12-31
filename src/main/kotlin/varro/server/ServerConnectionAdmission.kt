package varro.server

import com.intellij.openapi.diagnostic.logger
import java.net.ConnectException
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/** The OS account behind a listening port. Missing evidence is [Kind.UNKNOWN], never the same user. */
internal data class ServerAccount(
    val kind: Kind,
    /** PID, start time and account of one process. A restarted server has another identity. */
    val identity: String? = null,
    val pid: Long? = null,
    /** UID or SID of another user. Unlike [identity], it survives a server restart. */
    val accountId: String? = null,
    val startedAt: Long? = null,
    /** Set on [Kind.UNKNOWN] when the lookup ran out of time, so a later one may succeed. */
    val timedOut: Boolean = false,
) {
    enum class Kind { SAME_USER, DIFFERENT_USER, UNKNOWN }

    companion object {
        val UNKNOWN = ServerAccount(Kind.UNKNOWN)
        val TIMED_OUT = ServerAccount(Kind.UNKNOWN, timedOut = true)
    }
}

/** The port refused connections, so there is no server whose owner needs approval. */
internal class ServerNotListeningException(message: String) : IllegalStateException(message)

/** The user declined the connection, or the approved server was replaced. Requests stay blocked. */
internal class ConnectionNotApprovedException(message: String) : IllegalStateException(message)

/** The user prefers a server of their own over the one that was found. */
internal class OwnServerRequestedException : IllegalStateException("A separate OpenCode server was requested")

/** Port of `inspectLocalServerAccount` in `process-inspection.ts`. */
internal class ServerAccountInspector(
    private val processes: ProcessIdentity = ProcessIdentity(),
    private val refusesConnections: (Int) -> Boolean = ::refusesLoopbackConnections,
) {
    /** [previous] avoids repeating the slow account lookup while the same process holds the port. */
    fun inspect(port: Int, previous: ServerAccount? = null): ServerAccount {
        val listeners = try { processes.listeners(port) }
        catch (failure: InterruptedException) { throw failure }
        catch (failure: ProcessInspectionTimeoutException) { throw failure }
        catch (failure: Exception) {
            log.warn("Cannot verify the account on port $port: ${failure.message}")
            return ServerAccount.UNKNOWN
        }
        // Inspection cannot see another user's listener on macOS and Linux. Only a refused connection proves a closed port.
        if (listeners.isEmpty() && refusesConnections(port)) throw ServerNotListeningException("No OpenCode server is listening on port $port")
        // Separate IPv4 and IPv6 listeners can be unrelated programs. Do not guess.
        val pid = listeners.singleOrNull() ?: return ServerAccount.UNKNOWN
        val startedAt = processes.startedAt(pid)
        if (previous?.pid == pid && startedAt != null && startedAt == previous.startedAt) return previous
        val account = processes.account(pid)
        if (account.timedOut) {
            log.warn("Cannot verify the account on port $port: the lookup timed out")
            return ServerAccount.TIMED_OUT
        }
        val identity = account.identity ?: return ServerAccount.UNKNOWN
        return when (account.sameUser) {
            true -> ServerAccount(ServerAccount.Kind.SAME_USER, identity, pid, startedAt = startedAt)
            false -> ServerAccount(ServerAccount.Kind.DIFFERENT_USER, identity, pid, identity.substringAfterLast(':'), startedAt)
            null -> ServerAccount.UNKNOWN
        }
    }

    /** A process of Varro's own registration, which was just matched against its lease. */
    fun registered(pid: Long) = ServerAccount(ServerAccount.Kind.SAME_USER, pid = pid, startedAt = processes.startedAt(pid))

    /** Cheap enough for every request. */
    fun isRunning(account: ServerAccount): Boolean {
        val pid = account.pid ?: return false
        return processes.alive(pid) && processes.startedAt(pid) == account.startedAt
    }

    companion object {
        private val log = logger<ServerAccountInspector>()

        /** An accepted, slow or otherwise failed probe keeps the listener's account unknown. */
        private fun refusesLoopbackConnections(port: Int): Boolean = try {
            Socket().use { it.connect(InetSocketAddress("127.0.0.1", port), 500) }
            false
        } catch (_: ConnectException) { true } catch (_: java.io.IOException) { false }
    }
}

internal enum class ConnectionConsent { CANCEL, CONNECT, TRUST, OWN_SERVER, CHECK_AGAIN }

/**
 * Asks before OpenJet uses a server of another OS user, or one whose owner cannot be verified.
 * Port of `server-connection-admission.ts`. Consent never grants the right to stop or adopt a server.
 */
internal class ServerConnectionAdmission(
    private val url: () -> String,
    private val inspect: (previous: ServerAccount?) -> ServerAccount,
    private val isRunning: (ServerAccount) -> Boolean,
    /** The last argument turns true once the answer no longer matters. */
    private val confirm: (ServerAccount, String, () -> Boolean) -> ConnectionConsent,
    /** The process of a verified Varro lease. */
    private val registered: () -> ServerAccount? = { null },
    /** Whether private Varro credentials prove a server whose process cannot be inspected. */
    private val verifyCredentials: () -> Boolean = { false },
    private val isTrusted: (String, ServerAccount) -> Boolean = { _, _ -> false },
    private val trust: (String, ServerAccount) -> Unit = { _, _ -> },
    private val now: () -> Long = System::currentTimeMillis,
) {
    private data class Admitted(val url: String, val account: ServerAccount, val managed: Boolean)

    private var generation = 0
    private var consentVersion = 0
    private var requiresConsent = false
    private var streamOpened = false
    private var checkedAt = 0L
    private var operation: CompletableFuture<Unit>? = null
    @Volatile private var admitted: Admitted? = null
    @Volatile private var refused = false

    /** An approved server that belongs to someone else, or possibly does. */
    val isExternal: Boolean get() = admitted?.let { it.account.kind != ServerAccount.Kind.SAME_USER && !it.managed } == true

    @Synchronized fun reset() {
        generation++
        consentVersion++
        admitted = null
        refused = false
        checkedAt = 0
        streamOpened = false
        requiresConsent = false
        operation = null
    }

    /** The next check asks again. An answer that is already on its way approves that one check and is not saved. */
    @Synchronized fun invalidateConsent() {
        consentVersion++
        requiresConsent = true
        checkedAt = 0
    }

    /** The host is about to reopen the stream itself, which is not a lost connection. */
    @Synchronized fun expectStream() { streamOpened = false }

    /** This host started the server and confirmed its credentials. */
    @Synchronized fun admitLaunched(account: ServerAccount?) {
        reset()
        admitted = Admitted(url(), account ?: ServerAccount.UNKNOWN, managed = true)
        checkedAt = now()
    }

    /** Inspects the server and asks if needed. Concurrent callers share one inspection and one answer. */
    fun admit() {
        val pending = CompletableFuture<Unit>()
        var started = 0
        val running = synchronized(this) {
            started = generation
            operation.also { if (it == null) operation = pending }
        }
        if (running != null) return await(running)
        try {
            evaluate(started)
            pending.complete(Unit)
        } catch (failure: Throwable) {
            synchronized(this) {
                // A closed port or a slow inspection says nothing about the earlier decision.
                if (generation == started) {
                    checkedAt = 0
                    if (failure !is ServerNotListeningException && failure !is ProcessInspectionTimeoutException) admitted = null
                    refused = failure is ConnectionNotApprovedException
                }
            }
            pending.completeExceptionally(failure)
            throw failure
        } finally {
            synchronized(this) { if (operation === pending) operation = null }
        }
    }

    /** Call before every request, and with [reconnect] before the event stream opens. */
    fun verify(reconnect: Boolean) {
        synchronized(this) { operation }?.let(::await)
        val current = admitted?.takeIf { it.url == url() } ?: throw if (refused) ConnectionNotApprovedException(NOT_APPROVED) else IllegalStateException("OpenCode is not connected")
        val lost = synchronized(this) { (reconnect && streamOpened).also { if (reconnect) streamOpened = true } }
        val account = current.account
        if (current.managed && account.pid != null || account.kind == ServerAccount.Kind.SAME_USER && !lost) {
            // The PID settles it without an inspection, which can take seconds on Windows.
            if (isRunning(account)) return
        } else if (!lost) {
            // The caller rechecks private credentials itself.
            if (current.managed) return
            if (synchronized(this) { now() - checkedAt in 0 until RECHECK_MS }) return
        }
        // Approval of a server that cannot be identified covers one connection only.
        if (lost && account.kind == ServerAccount.Kind.UNKNOWN && !current.managed) synchronized(this) { requiresConsent = true }
        admit()
    }

    private fun evaluate(started: Int) {
        val endpoint = url()
        fun isObsolete() = synchronized(this) { generation } != started || url() != endpoint
        fun checkCurrent() = check(!isObsolete()) { "OpenCode connection changed during verification" }

        registered()?.let { account ->
            finish(Admitted(endpoint, account, managed = true), synchronized(this) { consentVersion }, ::checkCurrent)
            return
        }
        var version: Int
        val approved: ServerAccount?
        val previous: ServerAccount?
        synchronized(this) {
            version = consentVersion
            previous = admitted?.takeIf { it.url == endpoint }?.account
            approved = admitted?.takeIf { it.url == endpoint && !it.managed && !requiresConsent }?.account
        }
        var managed = false
        var account = try {
            inspect(approved).let { first ->
                checkCurrent()
                // One failed inspection should not turn into a question.
                if (first.kind == ServerAccount.Kind.UNKNOWN && approved?.kind != ServerAccount.Kind.UNKNOWN) inspect(null) else first
            }
        } catch (failure: ProcessInspectionTimeoutException) {
            managed = verifyCredentials()
            if (!managed) throw failure
            ServerAccount.UNKNOWN
        }
        checkCurrent()
        if (account.kind == ServerAccount.Kind.UNKNOWN && !managed) managed = verifyCredentials()
        checkCurrent()
        val known = account.kind == approved?.kind && account.identity == approved.identity
        if (account.kind != ServerAccount.Kind.SAME_USER && !managed && !known && !isTrusted(endpoint, account)) {
            // A slow lookup must not interrupt a connection that was verified before. Requests wait for one that succeeds.
            if (account.timedOut && previous?.timedOut == false) throw ProcessInspectionTimeoutException()
            // An answer given after an earlier invalidation is a new decision.
            version = synchronized(this) { consentVersion }
            val consent = confirm(account, endpoint, ::isObsolete)
            checkCurrent()
            when (consent) {
                ConnectionConsent.CANCEL -> throw ConnectionNotApprovedException(NOT_APPROVED)
                ConnectionConsent.OWN_SERVER -> throw OwnServerRequestedException()
                ConnectionConsent.CHECK_AGAIN -> return evaluate(started)
                ConnectionConsent.CONNECT, ConnectionConsent.TRUST -> Unit
            }
            val verified = inspect(account)
            checkCurrent()
            val recovered = account.kind == ServerAccount.Kind.UNKNOWN && verified.kind == ServerAccount.Kind.SAME_USER
            if (!recovered && (verified.kind != account.kind || verified.identity != account.identity)) {
                if (verified.timedOut) throw ProcessInspectionTimeoutException()
                // The owner is known now, so the user can answer the real question.
                if (account.timedOut) return evaluate(started)
                throw ConnectionNotApprovedException("The OpenCode server changed while Varro was asking about it, so Varro did not connect. Choose Restart OpenCode to check it again.")
            }
            // A second lookup that timed out adds nothing to what the user answered.
            if (!verified.timedOut) account = verified
            if (consent == ConnectionConsent.TRUST && synchronized(this) { version == consentVersion }) trust(endpoint, account)
        }
        finish(Admitted(endpoint, account, managed), version, ::checkCurrent)
    }

    @Synchronized private fun finish(next: Admitted, version: Int, checkCurrent: () -> Unit) {
        checkCurrent()
        // A new approval covers the first event stream of its connection.
        if (admitted == null) streamOpened = false
        admitted = next
        val answered = version == consentVersion
        checkedAt = if (answered) now() else 0
        requiresConsent = !answered
    }

    private fun await(future: CompletableFuture<Unit>) {
        while (true) {
            try { future.get(100, TimeUnit.MILLISECONDS); return }
            catch (_: TimeoutException) { /* The user is still deciding. */ }
            catch (failure: ExecutionException) { throw failure.cause ?: failure }
        }
    }

    companion object {
        private const val RECHECK_MS = 1000L
        const val NOT_APPROVED = "Varro did not connect to this OpenCode server because you have not approved it. It is still running. Choose Restart OpenCode to be asked again; that does not restart this server."
    }
}
