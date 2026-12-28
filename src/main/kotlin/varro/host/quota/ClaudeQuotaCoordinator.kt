package varro.host.quota

import com.google.gson.JsonObject
import varro.protocol.*
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantLock

/**
 * Paces Claude Agent usage polls and keeps the account's last quotas.
 *
 * Anthropic rate-limits frequent usage polls for hours, so one instance serves every project in the
 * IDE. Polling and retry delays follow the token. The last quotas follow the account, which outlives
 * its tokens. Both are stored as hashes, in memory only.
 */
class ClaudeQuotaCoordinator(private val clock: () -> Long = System::currentTimeMillis) {
    /** [isCurrent] re-reads the login, which can change while its quotas are being polled. */
    class Login(token: String, account: String?, val planName: String?, val isCurrent: () -> Boolean) {
        internal val token = QuotaCredentials.fingerprint("claude-agent", token)
        internal val account = account?.let { QuotaCredentials.fingerprint("claude-agent", "account", it) }
    }

    private class Snapshot(
        val result: Result<JsonObject>, val code: Int?, val delay: Long, val retryAt: Long, val good: JsonObject?,
    )
    private class Entry { val lock = ReentrantLock(); @Volatile var snapshot: Snapshot? = null }

    private val tokens = ConcurrentHashMap<String, Entry>()
    private val accounts = ConcurrentHashMap<String, JsonObject>()

    /** Returns shared quotas until the next poll is due. Without any, the poll's failure is thrown. */
    fun get(login: Login, poll: () -> JsonObject): JsonObject {
        tokens.values.removeIf { entry -> entry.snapshot?.let { clock() - it.retryAt > RETENTION_MS } == true }
        val entry = tokens.computeIfAbsent(login.token) { Entry() }
        fun current() = entry.snapshot?.takeIf { it.retryAt > clock() }
        current()?.let { return render(login, it) }
        entry.lock.lockInterruptibly()
        try {
            // Another project may have polled while this one waited.
            return render(login, current() ?: refresh(entry.snapshot, poll).also { entry.snapshot = it })
        } finally { entry.lock.unlock() }
    }

    /** The last quotas, marked stale, for a lookup that ended before its poll did. */
    fun retained(login: Login, retryAt: Long): JsonObject? =
        stale(lastGood(login, tokens[login.token]?.snapshot), retryAt, "because the latest provider poll failed")

    private fun refresh(previous: Snapshot?, poll: () -> JsonObject): Snapshot {
        val result = try { Result.success(poll()) } catch (failure: Exception) { Result.failure(failure) }
        val now = clock()
        val value = result.getOrNull()
        val good = value?.takeIf { it.str("status") == "available" }
        val code = (result.exceptionOrNull() as? QuotaFailure)?.code
        val firstDelay = when (code) { 429 -> 60_000L; in REJECTED -> 300_000L; else -> null }
        val delay = when {
            good != null -> successDelay(good, now)
            // The same refusal again waits twice as long, up to an hour.
            firstDelay != null -> if (previous?.code == code) minOf(previous!!.delay * 2, 3_600_000L) else firstDelay
            value != null -> 60_000L
            else -> 15_000L
        }
        val kept = previous?.good.takeIf { value == null && code !in REJECTED }
        return Snapshot(result, code, delay, now + delay, good ?: kept)
    }

    private fun lastGood(login: Login, snapshot: Snapshot?): JsonObject? =
        listOfNotNull(snapshot?.good, login.account?.let(accounts::get)).maxByOrNull { it.long("checkedAt") ?: 0 }

    private fun render(login: Login, snapshot: Snapshot): JsonObject {
        snapshot.good?.let { remember(login, it) }
        val good = lastGood(login, snapshot)
        if (snapshot.result.getOrNull().str("status") == "available") return good!!.deepCopy()
        val refused = snapshot.result.isSuccess || snapshot.code in REJECTED
        return stale(good, snapshot.retryAt, if (refused)
            "because the current Claude Code login could not read usage. If this persists, run claude auth login"
            else "because the latest provider poll failed") ?: snapshot.result.getOrThrow().deepCopy()
    }

    /** Keeps the quotas for the account's next token, unless the login changed during the poll. */
    private fun remember(login: Login, good: JsonObject) {
        val account = login.account ?: return
        val checkedAt = good.long("checkedAt") ?: return
        fun outdated(value: JsonObject?) = (value.long("checkedAt") ?: 0) < checkedAt
        if (!outdated(accounts[account]) || !runCatching(login.isCurrent).getOrDefault(false)) return
        accounts.compute(account) { _, value -> if (outdated(value)) good else value }
    }

    private fun stale(good: JsonObject?, retryAt: Long, reason: String): JsonObject? {
        val checkedAt = good.long("checkedAt") ?: return null
        val now = clock()
        if (now - checkedAt >= RETENTION_MS) return null
        // A window's usage means nothing once it resets.
        val windows = good.elements("windows")
        val remaining = windows.filter { (it.asObjectOrNull().long("resetAt") ?: Long.MAX_VALUE) > now }
        if (remaining.isEmpty() && windows.isNotEmpty()) return null
        return good!!.deepCopy().apply {
            add("windows", Json.array(remaining))
            addProperty("stale", true)
            addProperty("retryAt", retryAt)
            addProperty("note", "Showing the last successful quota snapshot $reason")
            obj("usageLimitResets")?.apply { addProperty("checkedAt", checkedAt); addProperty("stale", true) }
        }
    }

    companion object {
        /** Shared by every project window, because they all use the same Claude Code login. */
        val shared = ClaudeQuotaCoordinator()
        const val RETENTION_MS = 86_400_000L
        private val REJECTED = setOf(401, 403)

        /** Five minutes, or less when a window resets sooner, but never below 30 seconds. */
        private fun successDelay(status: JsonObject, now: Long): Long = status.elements("windows")
            .mapNotNull { it.asObjectOrNull().long("resetAt")?.minus(now)?.takeIf { left -> left > 0 } }
            .fold(300_000L, ::minOf).coerceAtLeast(30_000L)
    }
}
