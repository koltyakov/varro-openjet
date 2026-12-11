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
    initial: JsonArray,
    private val save: (JsonArray) -> Unit,
    private val connected: () -> Boolean,
    private val prepare: (JsonObject, () -> Boolean) -> (() -> Unit)?,
    private val changed: (JsonArray) -> Unit,
    private val report: (String) -> Unit,
    private val executor: ScheduledExecutorService,
    private val now: () -> Long = System::currentTimeMillis,
) : AutoCloseable {
    private var entries = initial.mapNotNull { parse(it.asObjectOrNull())?.takeIf { row -> row.long("resetAt") != null } }
    private val checking = mutableMapOf<String, AtomicBoolean>()
    private val cancelled = mutableSetOf<String>()
    private val retryAt = mutableMapOf<String, Long>()
    private var timer: ScheduledFuture<*>? = null
    @Volatile private var closed = false

    @Synchronized fun list() = Json.array(entries.map { it.deepCopy() })

    @Synchronized fun update(value: JsonObject) {
        val update = parse(value) ?: error("Invalid scheduled Continue")
        val id = update.str("sessionId")!!
        val current = entries.firstOrNull { it.str("sessionId") == id }
        if (update.long("resetAt") == null) {
            if (current?.str("messageId") != update.str("messageId")) return
            cancelled.add(id)
            checking[id]?.set(true)
        } else {
            if (current != null || closed) return
            require(update.long("resetAt")!! > now()) { "The quota reset time has already passed." }
            cancelled.remove(id)
        }
        persist(entries.filter { it !== current } + if (update.long("resetAt") == null) emptyList() else listOf(update))
        wake()
    }

    @Synchronized fun cancelSession(id: String) {
        if (id !in checking && entries.none { it.str("sessionId") == id }) return
        checking[id]?.set(true)
        cancelled.add(id)
        val entry = entries.firstOrNull { it.str("sessionId") == id } ?: return
        runCatching { persist(entries.filter { it !== entry }) }.onFailure { report(it.message ?: "Could not save cancellation") }
        wake()
    }

    @Synchronized fun selectionChanged(id: String, model: JsonObject? = null, agent: String? = null) {
        val entry = entries.firstOrNull { it.str("sessionId") == id } ?: return
        if ((model != null && model != entry.obj("model")) || (agent != null && agent != entry.str("agent"))) cancelSession(id)
    }

    private fun dueAt(entry: JsonObject) = maxOf(entry.long("resetAt")!!, retryAt[entry.str("sessionId")] ?: 0L)

    @Synchronized fun wake() {
        timer?.cancel(false)
        if (closed || !connected()) return
        val waiting = entries.filter { it.str("sessionId") !in checking && it.str("sessionId") !in cancelled }
        val due = waiting.minOfOrNull(::dueAt) ?: return
        timer = executor.schedule({ runDue() }, maxOf(0, due - now()), TimeUnit.MILLISECONDS)
    }

    /** Kept synchronous for deterministic tests; the production scheduler invokes it off the EDT. */
    fun runDue() {
        val work = synchronized(this) {
            if (closed || !connected()) return
            entries.filter { dueAt(it) <= now() && it.str("sessionId") !in checking && it.str("sessionId") !in cancelled }
                .map { entry -> entry to AtomicBoolean(false).also { checking[entry.str("sessionId")!!] = it } }
        }
        for ((entry, token) in work) {
            val id = entry.str("sessionId")!!
            try {
                val send = try { prepare(entry.deepCopy()) { closed || token.get() || !connected() } }
                catch (failure: Exception) {
                    if (!token.get() && connected()) report(failure.message ?: "Could not prepare scheduled Continue")
                    null
                }
                val claimed = synchronized(this) {
                    if (closed || token.get() || !connected()) return@synchronized false
                    if (entries.none { it === entry } || id in cancelled) return@synchronized false
                    // fsync and atomic publication happen before any prompt admission.
                    try { persist(entries.filter { it !== entry }) }
                    catch (failure: Exception) {
                        if (entries.any { it === entry }) retryAt[id] = now() + 30_000
                        throw failure
                    }
                    true
                }
                if (claimed && !token.get() && connected() && send != null) {
                    synchronized(this) { checking.remove(id, token) }
                    send()
                }
            } catch (failure: Exception) { report(failure.message ?: "Scheduled Continue failed") }
            finally {
                synchronized(this) { checking.remove(id, token); wake() }
            }
        }
    }

    private fun persist(next: List<JsonObject>) {
        val array = Json.array(next)
        save(array)
        entries = next
        retryAt.keys.retainAll(next.map { it.str("sessionId")!! }.toSet())
        changed(array.deepCopy())
    }
    @Synchronized override fun close() {
        closed = true
        timer?.cancel(false)
        checking.values.forEach { it.set(true) }
    }

    companion object {
        fun parse(value: JsonObject?): JsonObject? {
            value ?: return null
            fun valid(text: String?) = text != null && text.length in 1..512 &&
                text.none { it.code <= 0x1f || it.code == 0x7f } && text !in setOf("__proto__", "constructor", "prototype")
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
                "directory" to directory, "resetAt" to reset.toLong(), "agent" to value.str("agent"),
                "model" to Json.obj("providerID" to model.str("providerID"), "modelID" to model.str("modelID")).apply {
                    model.str("variant")?.let { addProperty("variant", it) }
                })
        }
        fun exhausted(message: String) = Regex(
            """\b(?:\d+[- ]hour|hourly|daily|weekly|monthly|session) (?:usage )?limit\b|\busage (?:limit|exceeded)\b|\b(?:messages?|tokens?|credits?|quota)\b.*\b(?:exhausted|exceeded|limit)\b""",
            RegexOption.IGNORE_CASE).containsMatchIn(message)
    }
}
