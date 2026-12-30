package varro.host

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import varro.protocol.*
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** Consume a durable opt-in before sending. An ambiguous send is never retried. */
internal class QuotaContinuations(
    private val pool: ContinuationPool,
    private val owns: (String) -> Boolean,
    private val connected: () -> Boolean,
    private val prepare: (JsonObject, () -> Boolean) -> (() -> Unit)?,
    private val changed: (JsonArray) -> Unit,
    private val report: (String) -> Unit,
    private val executor: ScheduledExecutorService,
    private val now: () -> Long = System::currentTimeMillis,
) : AutoCloseable {
    private data class Key(val session: String, val message: String)
    private fun key(entry: JsonObject) = Key(entry.str("sessionId")!!, entry.str("messageId")!!)
    private fun local(entry: JsonObject) = owns(entry.str("directory")!!)
    private val checking = mutableMapOf<Key, AtomicBoolean>()
    private val taking = mutableSetOf<Key>()
    private val cancelled = mutableSetOf<Key>()
    private val retryAt = mutableMapOf<Key, Long>()
    private val failedPreparations = mutableMapOf<Key, Int>()
    private var timer: ScheduledFuture<*>? = null
    @Volatile private var closed = false

    fun list() = Json.array(pool.scheduled().filter(::local).map { it.deepCopy() })

    fun poolChanged() {
        val waiting = pool.scheduled().mapTo(mutableSetOf(), ::key)
        synchronized(this) {
            if (closed) return
            checking.forEach { (key, token) -> if (key !in waiting && key !in taking) token.set(true) }
            retryAt.keys.retainAll(waiting)
            failedPreparations.keys.retainAll(waiting)
            cancelled.retainAll(waiting)
        }
        changed(list())
        wake()
    }

    // Never hold the scheduler monitor across file I/O. Stop and disposal must be able to flag
    // preparation immediately even when another application owns the file lock.
    fun update(value: JsonObject) {
        val update = parse(value) ?: error("Invalid scheduled Continue")
        val key = key(update)
        if (update.long("resetAt") == null) {
            synchronized(this) { checking[key]?.set(true) }
            pool.refresh()
            val current = pool.scheduled(key.session) ?: return
            if (key(current) != key || !local(current)) return
            cancel(current)
        } else {
            if (closed || pool.scheduled(key.session) != null) return
            require(local(update)) { "The session directory is not open." }
            require(update.long("resetAt")!! > now()) { "The quota reset time has already passed." }
            synchronized(this) { cancelled.remove(key) }
            pool.schedule(update)
        }
        wake()
    }

    @Synchronized fun suppress(id: String) {
        val entry = pool.scheduled(id)?.takeIf(::local) ?: return
        val key = key(entry)
        cancelled.add(key)
        checking[key]?.set(true)
    }

    /** Unlike ordinary activity, Stop also cancels an admission already taken out of the pool. */
    @Synchronized fun stopSession(id: String) {
        suppress(id)
        checking.forEach { (key, token) -> if (key.session == id) token.set(true) }
    }

    private fun cancel(entry: JsonObject) {
        val key = key(entry)
        synchronized(this) { cancelled.add(key); checking[key]?.set(true) }
        pool.take(key.session, key.message, entry.long("resetAt"))
        // Leave suppression in place only on failure. Another host may schedule this error again.
        synchronized(this) { cancelled.remove(key); retryAt.remove(key); failedPreparations.remove(key) }
    }

    fun cancelSession(id: String) {
        val entry = pool.scheduled(id)?.takeIf(::local) ?: return
        runCatching { cancel(entry) }.onFailure { report(it.message ?: "Could not save cancellation") }
        wake()
    }

    fun selectionChanged(id: String, model: JsonObject? = null, agent: String? = null) {
        val entry = pool.scheduled(id)?.takeIf(::local) ?: return
        if ((model != null && model != entry.obj("model")) || (agent != null && agent != entry.str("agent"))) cancelSession(id)
    }

    private fun dueAt(entry: JsonObject) = maxOf(entry.long("resetAt")!!, retryAt[key(entry)] ?: 0L)
    private fun waiting() = pool.scheduled().filter { key(it) !in checking && key(it) !in cancelled && local(it) }

    @Synchronized fun wake() {
        timer?.cancel(false)
        if (closed || !connected()) return
        val due = waiting().minOfOrNull(::dueAt) ?: return
        timer = executor.schedule({ runDue() }, maxOf(0, due - now()), TimeUnit.MILLISECONDS)
    }

    /** Kept synchronous for deterministic tests; the production scheduler invokes it off the EDT. */
    fun runDue() {
        val work = synchronized(this) {
            if (closed || !connected()) return
            waiting().filter { dueAt(it) <= now() }
                .map { entry -> entry to AtomicBoolean(false).also { checking[key(entry)] = it } }
        }
        for ((entry, token) in work) {
            val key = key(entry)
            try {
                if (closed || token.get() || !connected() || !local(entry)) continue
                val send = try { prepare(entry.deepCopy()) { closed || token.get() || !connected() } }
                catch (failure: Exception) {
                    if (closed || token.get() || !connected()) continue
                    val failures = synchronized(this) {
                        val count = failedPreparations.merge(key, 1, Int::plus)!!
                        if (count < 3) retryAt[key] = now() + 30_000
                        count
                    }
                    if (failures < 3) continue
                    report(failure.message ?: "Could not prepare scheduled Continue")
                    null
                }
                if (closed || token.get() || !connected() || !local(entry)) continue
                synchronized(this) { taking.add(key) }
                val claimed = try { pool.take(key.session, key.message, entry.long("resetAt")) }
                catch (failure: Exception) {
                    synchronized(this) { retryAt[key] = now() + 30_000 }
                    throw failure
                }
                synchronized(this) { retryAt.remove(key); failedPreparations.remove(key) }
                if (claimed && send != null && pool.mayStart(key.session) &&
                    !closed && !token.get() && connected() && local(entry)) send()
            } catch (failure: Exception) {
                if (!token.get() && !closed) report(failure.message ?: "Scheduled Continue failed")
            }
            finally {
                synchronized(this) { taking.remove(key); checking.remove(key, token); wake() }
            }
        }
    }

    @Synchronized override fun close() {
        closed = true
        timer?.cancel(false)
        checking.values.forEach { it.set(true) }
    }

    companion object {
        fun parse(value: JsonObject?): JsonObject? {
            value ?: return null
            fun valid(text: String?) = ContinuationPool.valid(text)
            if (!valid(value.str("sessionId")) || !valid(value.str("messageId"))) return null
            if (value.get("resetAt")?.isJsonNull == true)
                return Json.obj("sessionId" to value.str("sessionId"), "messageId" to value.str("messageId"), "resetAt" to null)
            val reset = value.num("resetAt") ?: return null
            val directory = value.text("directory") ?: return null
            val model = value.obj("model") ?: return null
            if (!reset.isFinite() || reset % 1 != 0.0 || reset !in 1.0..9_007_199_254_740_991.0 ||
                directory.length > 4096 || !valid(value.str("agent")) ||
                !valid(model.str("providerID")) || !valid(model.str("modelID")) ||
                (model.has("variant") && !valid(model.str("variant")))) return null
            return Json.obj("sessionId" to value.str("sessionId"), "messageId" to value.str("messageId"),
                "resetAt" to reset.toLong(), "directory" to directory, "agent" to value.str("agent"),
                "model" to Json.obj("providerID" to model.str("providerID"), "modelID" to model.str("modelID")).apply {
                    model.str("variant")?.let { addProperty("variant", it) }
                })
        }
        fun exhausted(message: String) = Regex(
            """\b(?:\d+[- ]hour|hourly|daily|weekly|monthly|session) (?:usage )?limit\b|\busage (?:limit|exceeded)\b|\b(?:messages?|tokens?|credits?|quota)\b.*\b(?:exhausted|exceeded|limit)\b""",
            RegexOption.IGNORE_CASE).containsMatchIn(message)
    }
}
