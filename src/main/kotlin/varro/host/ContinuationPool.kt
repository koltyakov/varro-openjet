package varro.host

import com.google.gson.JsonObject
import varro.protocol.*
import varro.store.JsonJournal
import varro.store.SharedMarksFile
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.pow

/** The version-one file contract in Varro's continuation-pool.ts. Only snapshot reads are UI-safe. */
internal class ContinuationPool(
    directory: Path,
    private val onHeld: (Map<String, Long>) -> Unit = {},
    private val onScheduled: () -> Unit = {},
    private val onStopped: (String) -> Unit = {},
) {
    data class Stop(val at: Long, val hold: Boolean)
    private val stopping = ConcurrentHashMap<String, Stop>()
    private val claimed = linkedSetOf<String>()

    private val file = SharedMarksFile(directory.resolve("continuations.json"), ::parse, initialRead = false) { old, next, _ ->
        val held = mutableMapOf<String, Long>()
        for (id in next.stopped.keySet()) {
            val stop = next.stopped.obj(id)
            val previous = old.stopped.obj(id)
            val changed = previous.long("at") != stop.long("at")
            if (changed) onStopped(id)
            if (stop.bool("hold") == true && (changed || previous.bool("hold") != true)) held[id] = stop.long("at")!!
        }
        if (held.isNotEmpty()) onHeld(held)
        if (old.scheduled != next.scheduled) onScheduled()
    }

    // Keep change notifications ordered with refreshes, including the one before an automatic claim.
    @Synchronized fun refresh() = file.refreshRequired()

    /** Admission reads the document itself, even if its file attributes look unchanged. */
    @Synchronized fun sync(): Boolean = try {
        file.refreshRequired(force = true)
        true
    } catch (failure: Exception) {
        com.intellij.openapi.diagnostic.logger<ContinuationPool>().warn("Could not read shared continuations", failure)
        false
    }

    private var imported = false

    @Synchronized fun migrate(journal: JsonJournal) {
        if (journal.read(Json.obj()).arr("entries")?.isEmpty != false) return
        fun retire() {
            // If clearing the old file fails, retry only cleanup. A different host may already
            // have taken what we published by the time the next poll runs.
            imported = true
            journal.write(Json.obj("entries" to emptyList<String>()))
        }
        if (imported) return retire()
        file.update(afterSave = ::retire) { draft ->
            // Another IDE might have migrated the same project while we waited for the lock.
            for (raw in journal.read(Json.obj()).arr("entries") ?: return@update) {
                val entry = scheduledEntry(raw.asObjectOrNull()) ?: continue
                val id = entry.str("sessionId")!!
                if (!draft.scheduled.has(id) && !draft.stopped.has(id)) put(draft.scheduled, id, entry)
            }
        }
    }

    fun scheduled() = file.body.scheduled.entrySet().map { it.value.asJsonObject }
    fun scheduled(id: String) = file.body.scheduled.obj(id)
    fun held() = file.body.stopped.entrySet().filter { it.value.asJsonObject.bool("hold") == true }
        .associate { it.key to it.value.asJsonObject.long("at")!! }
    fun stopped(id: String) = stopping.containsKey(id) || file.body.stopped.has(id)
    fun isClaimed(messageId: String) = synchronized(claimed) { messageId in claimed }
    fun retryAt(id: String, messageId: String) =
        file.body.retries.obj(id)?.takeIf { it.str("messageId") == messageId }?.long("at")

    fun mayStart(id: String) = !stopping.containsKey(id) && sync() && !stopped(id)
    fun mayContinue(id: String, claim: String) = mayStart(id) && file.body.retries.obj(id).str("claimedAs") == claim

    fun stopSince(id: String, since: Long): Stop? {
        if (!stopping.containsKey(id)) sync()
        val stop = stopping[id] ?: file.body.stopped.obj(id)?.let { Stop(it.long("at")!!, it.bool("hold") == true) }
        return stop?.takeIf { it.at >= since }
    }

    @Synchronized fun schedule(value: JsonObject): Boolean = file.update { draft ->
        val entry = requireNotNull(scheduledEntry(value))
        val id = entry.str("sessionId")!!
        if (draft.scheduled.has(id)) return@update false
        draft.stopped.remove(id)
        put(draft.scheduled, id, entry)
        true
    }

    @Synchronized fun take(id: String, messageId: String, resetAt: Long? = null): Boolean = file.update { draft ->
        val entry = draft.scheduled.obj(id)
        if (entry.str("messageId") != messageId || (resetAt != null && entry.long("resetAt") != resetAt)) return@update false
        draft.scheduled.remove(id)
        true
    }

    @Synchronized fun reserveRetry(id: String, messageId: String, unsent: String? = null,
        now: Long = System.currentTimeMillis()): JsonObject = file.update { draft ->
        require(valid(id) && valid(messageId) && (unsent == null || valid(unsent))) { "Invalid retry request" }
        if (stopping.containsKey(id) || draft.stopped.has(id)) return@update Json.obj("state" to "stopped")
        val previous = draft.retries.obj(id)
        val claimed = previous.str("claimedAs")
        val attempt = previous.long("attempt") ?: 0
        if (previous.str("messageId") == messageId && (unsent == null || claimed != unsent)) {
            if (claimed != null) return@update Json.obj("state" to "claimed")
            return@update reservation(messageId, attempt, previous.long("at")!!)
        }
        val recent = previous != null && now - previous.long("at")!! < 30 * 60_000L
        val used = if (!recent) 0 else if (claimed == null) attempt - 1 else attempt
        if (used >= 3) return@update Json.obj("state" to "exhausted")
        val at = now + delay(used + 1)
        put(draft.retries, id, Json.obj("messageId" to messageId, "attempt" to used + 1, "at" to at))
        reservation(messageId, used + 1, at)
    }

    @Synchronized fun claimRetry(id: String, messageId: String, claim: String, now: Long = System.currentTimeMillis()): Boolean = file.update { draft ->
        require(valid(claim)) { "Invalid retry request" }
        val retry = draft.retries.obj(id) ?: return@update false
        if (stopping.containsKey(id) || draft.stopped.has(id) || retry.str("messageId") != messageId || retry.has("claimedAs")) return@update false
        if (retry.long("at")!! > now + 50) return@update false
        retry.addProperty("claimedAs", claim)
        true
    }.also { won ->
        if (won) synchronized(claimed) {
            claimed.add(claim)
            if (claimed.size > 1000) claimed.remove(claimed.first())
        }
    }

    /** Register immediately. Run the returned write on the same ordered worker as prompted(). */
    fun beginStop(id: String, hold: Boolean, at: Long = System.currentTimeMillis()): () -> Unit {
        require(valid(id))
        val pending = Stop(at, hold)
        stopping[id] = pending
        return {
            try {
                synchronized(this) {
                    file.update { draft ->
                        draft.scheduled.remove(id)
                        val previous = draft.stopped.obj(id)
                        put(draft.stopped, id, Json.obj("at" to maxOf(at, previous.long("at") ?: 0),
                            "hold" to (hold || previous.bool("hold") == true)))
                    }
                }
            } finally { stopping.computeIfPresent(id) { _, current -> current.takeUnless { it === pending } } }
        }
    }

    fun stop(id: String, hold: Boolean, at: Long = System.currentTimeMillis()) = beginStop(id, hold, at)()

    @Synchronized fun prompted(id: String, messageId: String?, sentAt: Long = System.currentTimeMillis()) {
        if (messageId != null && isClaimed(messageId)) return
        refresh()
        if (!file.body.retries.has(id) && !stopped(id)) return
        file.update { draft ->
            val retry = draft.retries.obj(id)
            if (messageId != null && retry.str("claimedAs") == messageId) return@update
            if (sentAt >= (draft.stopped.obj(id).long("at") ?: Long.MAX_VALUE)) draft.stopped.remove(id)
            if (retry != null && sentAt >= failedAt(retry)) draft.retries.remove(id)
        }
    }

    @Synchronized fun forget(id: String) = file.update { draft ->
        draft.scheduled.remove(id)
        draft.retries.remove(id)
        draft.stopped.remove(id)
        Unit
    }

    companion object {
        fun personPrompt(type: String, properties: JsonObject?, admitted: (String, String, Long) -> Unit) {
            val info = properties.obj("info")
            val message = if (type == "message.updated") info.str("id") else properties.str("messageID")
            if (message == null || OpenCodeId.isAutomatic(message)) return
            when {
                type == "session.next.prompt.admitted" && properties.obj("item").str("type") == "user" ->
                    admitted(properties.str("sessionID") ?: return, message, properties.long("timestamp") ?: return)
                type == "message.updated" && info.str("role") == "user" ->
                    admitted(info.str("sessionID") ?: return, message, info.obj("time").long("created") ?: return)
            }
        }

        private val JsonObject.scheduled get() = obj("scheduled")!!
        private val JsonObject.retries get() = obj("retries")!!
        private val JsonObject.stopped get() = obj("stopped")!!
        private fun delay(attempt: Long) = (5000 * 2.0.pow((attempt - 1).toDouble())).toLong()
        private fun failedAt(retry: JsonObject) = retry.long("at")!! - delay(retry.long("attempt")!!)
        private fun reservation(messageId: String, attempt: Long, at: Long) =
            Json.obj("state" to "scheduled", "messageId" to messageId, "attempt" to attempt, "at" to at)
        fun valid(id: String?) = id != null && SharedMarksFile.isSessionId(id) && id !in setOf("__proto__", "constructor", "prototype")

        private fun put(entries: JsonObject, id: String, value: JsonObject) {
            entries.remove(id)
            entries.add(id, value)
            while (entries.size() > 1000) entries.remove(entries.keySet().first())
        }

        private fun scheduledEntry(value: JsonObject?) = QuotaContinuations.parse(value)?.takeIf { it.long("resetAt") != null }
        private fun JsonObject.time(key: String) = num(key)?.takeIf { it in 0.0..9_007_199_254_740_991.0 && it % 1 == 0.0 }?.toLong()

        private fun parse(body: JsonObject): JsonObject {
            fun entries(name: String, read: (String, JsonObject) -> JsonObject?) = JsonObject().apply {
                body.obj(name)?.entrySet()?.forEach { (id, raw) ->
                    if (valid(id) && raw.isJsonObject) read(id, raw.asJsonObject)?.let { add(id, it) }
                }
            }
            return Json.obj("version" to 1,
                "scheduled" to entries("scheduled") { id, row -> scheduledEntry(row)?.takeIf { it.str("sessionId") == id } },
                "retries" to entries("retries") { _, row ->
                    val message = row.str("messageId")?.takeIf(::valid) ?: return@entries null
                    val attempt = row.time("attempt")?.takeIf { it > 0 } ?: return@entries null
                    val at = row.time("at") ?: return@entries null
                    Json.obj("messageId" to message, "attempt" to attempt, "at" to at).apply {
                        row.str("claimedAs")?.takeIf(::valid)?.let { addProperty("claimedAs", it) }
                    }
                },
                "stopped" to entries("stopped") { _, row ->
                    row.time("at")?.let { Json.obj("at" to it, "hold" to (row.bool("hold") == true)) }
                })
        }
    }
}
