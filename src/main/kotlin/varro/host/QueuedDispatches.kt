package varro.host

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import varro.protocol.*
import varro.server.OpenCodeResponse
import java.nio.file.Path

/** Write-ahead admission journal. Ambiguous sends are never retried automatically. */
class QueuedDispatches(private val path: Path, initialMessages: JsonArray) {
    private val journal = varro.store.JsonJournal(path)
    private var state = journal.read(Json.obj("messages" to initialMessages, "dispatches" to JsonObject(), "nextLease" to 0))
    private val claims = mutableMapOf<String, JsonObject>()
    private val mutationIds = mutableMapOf<String, String>()

    @Synchronized fun messages(): JsonArray = state.arr("messages")!!.deepCopy()
    @Synchronized fun snapshot(viewId: String): JsonObject = Json.obj("messages" to messages()).apply {
        mutationIds[viewId]?.let { addProperty("mutationId", it) }
    }
    @Synchronized fun hasPending(): Boolean = claims.isNotEmpty() || dispatches().entrySet().any { it.value.asJsonObject.str("status") == "admitting" }

    @Synchronized fun update(viewId: String, incoming: JsonArray, mutationId: String? = null): JsonArray {
        require(incoming.all { value -> value.asObjectOrNull()?.let {
            !it.has("followupTitle") || Followups.title(it.str("followupTitle")) != null
        } == true }) { "Invalid queued follow-up title" }
        require(incoming.all { value ->
            val item = value.asJsonObject
            !item.has("heldAt") || item.num("heldAt")?.let { it % 1 == 0.0 && kotlin.math.abs(it) <= 9_007_199_254_740_991.0 } == true
        }) { "Invalid queued Stop time" }
        val current = messages()
        val previous = current.map { it.asJsonObject }.associateBy { it.str("id") }
        val next = JsonArray()
        current.filter { owner(it.asJsonObject) != viewId }.forEach(next::add)
        incoming.map { it.asJsonObject }.filter { owner(it) == viewId }.distinctBy { it.str("id") }.forEach { item ->
            val existing = previous[item.str("id")]
            if (existing != null && owner(existing) != viewId) return@forEach
            val admission = dispatches().obj(item.str("id").orEmpty())
            if (admission.str("status") != "sent") next.add(item.deepCopy().apply {
                // A snapshot can change the pause only if the view saw this exact Stop.
                val heldAt = existing.long("heldAt")
                if (heldAt != null && item.long("heldAt") != heldAt) {
                    addProperty("heldAt", heldAt)
                    if (existing.bool("paused") == true) addProperty("paused", true) else remove("paused")
                }
                if (admission != null) addProperty("paused", true)
            })
        }
        // A renderer disappearing or optimistically dropping an item cannot erase an uncertain admission.
        current.map { it.asJsonObject }.filter { dispatches().obj(it.str("id").orEmpty()).str("status") == "admitting" }
            .forEach { item -> if (next.none { it.asJsonObject.str("id") == item.str("id") }) next.add(item.deepCopy().apply { addProperty("paused", true) }) }
        state.add("messages", next)
        save()
        // Pausing revokes automatic dispatch, but a manual steer can target a paused item.
        claims.entries.removeIf { (sessionId, claim) ->
            claim.str("viewId") == viewId && !dispatches().has(claim.str("itemId")) &&
                next.none { value ->
                    val item = value.asJsonObject
                    item.str("sessionId") == sessionId && item.str("id") == claim.str("itemId") &&
                        owner(item) == viewId && (claim.bool("steer") == true || item.bool("paused") != true)
                }
        }
        if (mutationId != null) mutationIds[viewId] = mutationId
        return messages()
    }

    @Synchronized fun pauseSessions(stops: Map<String, Long>): Boolean {
        var changed = false
        for (value in state.arr("messages")!!) {
            val item = value.asJsonObject
            val id = item.str("sessionId") ?: continue
            val at = stops[id] ?: continue
            if (item.long("heldAt") == at) continue
            item.addProperty("heldAt", at)
            item.addProperty("paused", true)
            // Keep the durable admission until its owner reports whether the POST got through.
            if (claims[id].str("itemId") == item.str("id")) claims.remove(id)
            changed = true
        }
        if (changed) save()
        return changed
    }

    @Synchronized fun mayPost(viewId: String, sessionId: String, itemId: String, lease: Long): Boolean {
        val claim = claims[sessionId] ?: return false
        return claim.str("viewId") == viewId && claim.str("itemId") == itemId && claim.long("lease") == lease &&
            dispatches().obj(itemId).long("lease") == lease
    }

    fun claim(viewId: String, sessionId: String, itemId: String, steer: Boolean, refresh: () -> Unit = {}): Long? {
        // The shared Stop may have just made this chat idle. Read outside the queue monitor:
        // adopting a change can pause several queues and persist their new state.
        if (!steer) refresh()
        return claimCurrent(viewId, sessionId, itemId, steer)
    }

    @Synchronized private fun claimCurrent(viewId: String, sessionId: String, itemId: String, steer: Boolean): Long? {
        claims[sessionId]?.let {
            return if (it.str("viewId") == viewId && it.str("itemId") == itemId && it.bool("steer") == steer) it.long("lease") else null
        }
        if (dispatches().has(itemId) || dispatches().entrySet().any {
            it.value.asJsonObject.str("sessionId") == sessionId && it.value.asJsonObject.str("status") == "admitting"
        }) return null
        val item = messages().firstOrNull {
            val record = it.asJsonObject
            record.str("sessionId") == sessionId && if (steer) record.str("id") == itemId else record.bool("paused") != true
        }.asObjectOrNull() ?: return null
        if (item.str("id") != itemId || owner(item) != viewId) return null
        val lease = (state.long("nextLease") ?: 0) + 1
        state.addProperty("nextLease", lease)
        save()
        claims[sessionId] = Json.obj("viewId" to viewId, "itemId" to itemId, "lease" to lease, "steer" to steer)
        return lease
    }

    @Synchronized fun admit(viewId: String, request: JsonObject): Boolean {
        val dispatch = request.obj("queuedMessageDispatch") ?: return false
        val sessionId = Regex("^/session/([A-Za-z0-9_-]+)/(prompt_async|message)$")
            .matchEntire(request.str("path").orEmpty().substringBefore('?'))?.groupValues?.get(1) ?: return false
        val claim = claims[sessionId] ?: return false
        val itemId = dispatch.str("itemId") ?: return false
        if (claim.str("viewId") != viewId ||
            claim.str("itemId") != itemId || claim.long("lease") != dispatch.long("lease") || dispatches().has(itemId)) return false
        val item = messages().firstOrNull { it.asObjectOrNull().str("id") == itemId }.asObjectOrNull() ?: return false
        if (owner(item) != viewId || item.str("sessionId") != sessionId) return false
        val body = request.obj("body") ?: return false
        if (item.text("messageId") != null && item.str("messageId") != body.str("messageID")) return false
        if (request.str("method")?.uppercase() == "GET") return request.str("path")?.substringBefore('?') == "/session/$sessionId/message"
        if (request.str("method")?.uppercase() != "POST") return false
        val messageId = body.text("messageID") ?: (if (claim.bool("steer") == true) OpenCodeId.message() else OpenCodeId.automaticMessage()).also {
            body.addProperty("messageID", it)
        }
        dispatches().add(itemId, Json.obj("sessionId" to sessionId, "messageId" to messageId,
            "status" to "admitting", "lease" to claim.long("lease"), "viewId" to viewId))
        state.add("messages", Json.array(messages().map { it.asJsonObject.apply {
            if (str("id") == itemId) { addProperty("messageId", messageId); addProperty("paused", true) }
        } }))
        save() // Must reach disk before the POST can start.
        return true
    }

    @Synchronized fun complete(request: JsonObject, success: Boolean, rejected: Boolean = false) {
        val itemId = request.obj("queuedMessageDispatch").str("itemId") ?: return
        val admission = dispatches().obj(itemId) ?: return
        if (admission.str("status") != "admitting" || admission.long("lease") != request.obj("queuedMessageDispatch").long("lease")) return
        if (success) markSent(itemId)
        else if (rejected) dispatches().remove(itemId)
        claims.remove(admission.str("sessionId"))
        save()
    }

    @Synchronized fun release(viewId: String, sessionId: String, itemId: String, lease: Long?) {
        val claim = claims[sessionId] ?: return
        if (claim.str("viewId") == viewId && claim.str("itemId") == itemId && claim.long("lease") == lease && !dispatches().has(itemId)) claims.remove(sessionId)
    }

    @Synchronized fun detach(viewId: String) { claims.entries.removeIf { it.value.str("viewId") == viewId } }

    fun recover(readPage: (String, String?) -> OpenCodeResponse) {
        val pending = synchronized(this) { dispatches().entrySet().filter { it.value.asJsonObject.str("status") == "admitting" }
            .map { it.key to it.value.asJsonObject.deepCopy() } }
        pending.forEach { (itemId, admission) ->
            val sessionId = admission.text("sessionId") ?: return@forEach
            val messageId = admission.text("messageId") ?: return@forEach
            val found = try { historyContains(messageId) { readPage(sessionId, it) } }
                catch (_: Exception) { false }
            if (found) synchronized(this) {
                if (dispatches().obj(itemId) == admission) {
                    markSent(itemId)
                    if (claims[sessionId].long("lease") == admission.long("lease")) claims.remove(sessionId)
                    save()
                }
            }
        }
    }

    private fun historyContains(messageId: String, readPage: (String?) -> OpenCodeResponse): Boolean {
        var count = 0L
        var characters = 0L
        var cursor: String? = null
        val seen = mutableSetOf<String>()
        while (count < 10_000 && characters < 64L * 1024 * 1024 && seen.size < 1000) {
            val page = readPage(cursor)
            val items = page.data.asArrayOrNull() ?: return false
            if (items.any { it.asObjectOrNull().obj("info").str("id") == messageId }) return true
            cursor = page.nextCursor ?: return false
            if (!seen.add(cursor)) return false
            count += items.size()
            characters += items.toString().length
        }
        return false
    }

    private fun markSent(itemId: String) {
        dispatches().obj(itemId)?.addProperty("status", "sent")
        state.add("messages", Json.array(messages().filter { it.asObjectOrNull().str("id") != itemId }))
    }
    private fun dispatches() = state.obj("dispatches")!!
    private fun owner(item: JsonObject) = item.str("ownerViewId") ?: "sidebar"
    private fun save() = journal.write(state)
}
