package varro.host

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import varro.protocol.*
import varro.server.ParsedServerEvent

/** Notification-only state. Never changes permissions, sessions or server state. Confined to the EDT. */
internal class AttentionNotifications(
    private val settings: () -> Settings,
    private val isFocused: () -> Boolean,
    private val inScope: (String) -> Boolean?,
    private val now: () -> Long = System::currentTimeMillis,
    private val dismiss: () -> Unit = {},
    /** When the chat was last read in any window, including other projects. */
    private val readAt: (String) -> Long? = { null },
    /** Looks up a missing title or parent, then calls [sessionLoaded] whether or not it was found. */
    private val loadSession: ((String) -> Unit)? = null,
) {
    enum class Kind(val label: String) {
        PERMISSION("Permission approval needed"), QUESTION("Your answer is needed"),
        COMPLETED("Response ready"), PLAN_READY("Plan ready for review"),
        BACKGROUND_STUCK("Background process may be stuck"),
    }
    data class Settings(val native: Boolean = false, val sounds: Set<Kind> = emptySet()) {
        fun enabled(kind: Kind) = native || kind in sounds
    }
    data class Delivery(val sessionId: String, val title: String, val message: String, val native: Boolean, val sound: Boolean)
    private data class Session(var title: String = UNTITLED, var titleKnown: Boolean = false, var titleOrder: Long = 0, var parent: String? = null, var agent: String? = null,
        var subagent: Boolean = false, var ancestryKnown: Boolean = false)
    private data class Request(val sessionId: String, val kind: Kind, var revealAt: Long, var observed: Boolean = false)
    private data class Notice(val sessionId: String, val kind: Kind)
    private data class Run(var serverBusy: Boolean = false, var failed: Boolean = false, var startedAt: Long? = null)

    private val sessions = linkedMapOf<String, Session>()
    private val runs = mutableMapOf<String, Run>()
    private val pending = linkedMapOf<String, Request>()
    private val queued = linkedMapOf<String, Notice>()
    private val seenEvents = linkedSetOf<String>()
    private val seenUserMessages = linkedSetOf<String>()
    private val finished = linkedSetOf<String>()
    private val stuckSessions = linkedSetOf<String>()
    private data class Completion(val messageId: String?, val completedAt: Long?, val observedAt: Long)
    private val completions = linkedMapOf<String, Completion>()
    /** Finished sessions that may be subagents from before a reload, and when to announce them anyway. */
    private val awaitingMetadata = linkedMapOf<String, Long>()
    /** Sessions whose last read failed. */
    private val unreadable = linkedSetOf<String>()
    private val resolved = linkedSetOf<String>()
    private val mutations = linkedMapOf<String, Long>()
    private var revision = 0L
    private var mutationFloor = 0L
    private var batchAt: Long? = null
    private var nextDeliveryAt = 0L
    private var focused = isFocused()
    private val titleReads = mutableSetOf<String>()
    /** Reads started for this batch. Each starts once, so a failed one cannot hold up delivery again. */
    private val attemptedReads = mutableSetOf<String>()

    fun knowsSession(id: String) = sessions[id]?.ancestryKnown == true

    fun observeSession(info: JsonObject, full: Boolean = true, readOrder: Long? = null) {
        val id = info.text("id") ?: return
        val session = sessions.getOrPut(id) { Session() }
        session.ancestryKnown = session.ancestryKnown || full
        info.text("title")?.let {
            // A rename received while a read was in flight is newer than its result.
            if (readOrder != null && readOrder < session.titleOrder) return@let
            session.titleOrder = readOrder ?: varro.server.ReadOrder.next()
            session.title = clean(it)
            session.titleKnown = true
        }
        if (info.has("parentID")) session.parent = info.text("parentID")
        info.obj("metadata").obj("varro").text("agent")?.let { session.agent = it }
        if (session.ancestryKnown) {
            unreadable.remove(id)
            if (awaitingMetadata.remove(id) != null) complete(id)
        }
        while (sessions.size > 2048) {
            val oldest = sessions.keys.firstOrNull { it !in runs && pending.values.none { request -> request.sessionId == it } } ?: break
            sessions.remove(oldest)
        }
        update()
    }

    fun handle(event: ParsedServerEvent) {
        if (event.sequenceOnly) return
        event.id?.let { if (!remember(seenEvents, it)) return }
        val props = event.properties
        val info = props.obj("info") ?: props
        val sessionId = props.text("sessionID") ?: info.text("sessionID")
        if (sessionId != null && event.type in setOf("session.status", "session.idle")) {
            val status = props.obj("status")
            val stuck = status.str("type") == "busy" && status.bool("background") == true && status.text("backgroundStuck") != null
            val key = "stuck:$sessionId"
            if (!stuck) {
                stuckSessions.remove(sessionId)
                queued.remove(key)
            } else if (remember(stuckSessions, sessionId) && shouldNotify(sessionId, Kind.BACKGROUND_STUCK)) {
                queued[key] = Notice(sessionId, Kind.BACKGROUND_STUCK)
            }
        }
        when (event.type) {
            "session.created", "session.updated" -> info?.let {
                observeSession(it, full = event.type == "session.created" || knowsSession(it.text("id").orEmpty()))
            }
            "session.deleted" -> (sessionId ?: info.text("id"))?.let(::removeSession)
            "permission.asked", "permission.updated", "permission.v2.asked" -> ask(info, Kind.PERMISSION)
            "question.asked", "question.v2.asked" -> ask(info, Kind.QUESTION)
            "permission.replied", "permission.v2.replied" -> requestId(info)?.let { resolve(Kind.PERMISSION, it) }
            "question.replied", "question.rejected", "question.v2.replied", "question.v2.rejected" ->
                requestId(info)?.let { resolve(Kind.QUESTION, it) }
            "session.status" -> if (sessionId != null) when (props.obj("status").str("type")) {
                "busy", "retry" -> {
                    // Status-only resumes still count as work. Deduplicate terminal evidence, not busy events.
                    queued.remove("completion:$sessionId")
                    awaitingMetadata.remove(sessionId)
                    runs.getOrPut(sessionId) { Run() }.apply { serverBusy = true; failed = false }
                }
                "idle" -> if (props.bool("interrupted") == true) aborted(sessionId) else {
                    props.long("timestamp")?.takeIf { it > 0 }?.let { idleAt(sessionId, it) }
                    finish(sessionId)
                }
            }
            "session.idle" -> sessionId?.let(::finish)
            "session.error", "session.next.step.failed" -> sessionId?.let(::cancelCompletion)
            "session.next.prompt.admitted", "session.next.prompted", "session.next.step.started" -> if (sessionId != null) {
                val previous = completions[sessionId]
                val promptedAt = props.long("timestamp")
                if (event.type != "session.next.step.started" && (promptedAt == null ||
                    previous?.completedAt == null || promptedAt > previous.completedAt)) {
                    finished.remove(sessionId)
                    completions.remove(sessionId)
                }
                awaitingMetadata.remove(sessionId)
                queued.remove("completion:$sessionId")
                runs.getOrPut(sessionId) { Run() }.apply {
                    failed = false
                    props.long("timestamp")?.let { startedAt = maxOf(startedAt ?: it, it) }
                }
            }
            "session.next.agent.switched" -> if (sessionId != null) {
                sessions.getOrPut(sessionId) { Session() }.agent = props.text("agent")
            }
            "message.updated" -> if (sessionId != null) {
                info.text("agent")?.let { sessions.getOrPut(sessionId) { Session() }.agent = it }
                if (info.str("mode") == "subagent") sessions.getOrPut(sessionId) { Session() }.subagent = true
                if (info.str("role") == "assistant") {
                    val completedAt = info.obj("time").long("completed")
                    val startedAt = runs[sessionId]?.startedAt
                    if (completedAt != null && startedAt != null && completedAt < startedAt) return
                    if (info.obj("error") != null) cancelCompletion(sessionId)
                    else if (completedAt != null && info.str("finish") !in CONTINUATIONS) terminal(sessionId, info.text("id"), completedAt)
                    else if (info.obj("time").long("completed") == null &&
                        pending.values.none { root(it.sessionId) == root(sessionId) }) {
                        // An automatic permission may resume without a fresh busy transition.
                        runs.getOrPut(sessionId) { Run(serverBusy = true) }
                    }
                } else if (info.str("role") == "user") {
                    val messageId = info.text("id")
                    if (messageId != null && remember(seenUserMessages, "$sessionId:$messageId")) {
                        val previous = completions[sessionId]
                        val createdAt = info.obj("time").long("created")
                        if (createdAt == null || previous == null || createdAt > (previous.completedAt ?: previous.observedAt)) {
                            finished.remove(sessionId)
                            completions.remove(sessionId)
                        }
                        awaitingMetadata.remove(sessionId)
                        queued.remove("completion:$sessionId")
                        runs.getOrPut(sessionId) { Run() }.apply {
                            failed = false
                            info.obj("time").long("created")?.let { startedAt = maxOf(startedAt ?: it, it) }
                        }
                    }
                }
            }
            "session.next.step.ended" -> if (sessionId != null && props.bool("executionContinues") != true && props.str("finish") !in CONTINUATIONS) {
                val completedAt = props.long("timestamp")
                val startedAt = runs[sessionId]?.startedAt
                if (completedAt == null || startedAt == null || completedAt >= startedAt) terminal(sessionId, props.text("assistantMessageID"), completedAt)
            }
            "server.connected", "server.instance.disposed", "global.disposed" -> {
                // Reconnect snapshots may restore pending asks, but must not announce historical completions.
                runs.clear()
                stuckSessions.clear()
                awaitingMetadata.clear()
                queued.clear()
                batchAt = null
            }
        }
        update()
    }

    private fun ask(info: JsonObject?, kind: Kind, fromSnapshot: Boolean = false) {
        val id = requestId(info) ?: return
        val sessionId = info.text("sessionID") ?: return
        val key = key(kind, id)
        if (!fromSnapshot) {
            resolved.remove(key)
            mutate(key)
        }
        if (key in pending || key in resolved) return
        invalidateTree(sessionId)
        pending[key] = Request(sessionId, kind, now() + if (kind == Kind.PERMISSION) 20_000 else 0)
    }

    fun revealPermission(id: String) {
        pending[key(Kind.PERMISSION, id)]?.revealAt = now()
        update()
    }

    fun resolve(kind: Kind, id: String) {
        val key = key(kind, id)
        mutate(key)
        remember(resolved, key)
        val request = pending.remove(key)
        queued.remove(key)
        // An answered question is a continuation, not a completed reply.
        if (kind == Kind.QUESTION && request != null) invalidateTree(request.sessionId)
        update()
    }

    /** Captured before the GET so a late snapshot cannot undo a newer ask/reply/deletion. */
    fun snapshotRevision(): Long = revision

    fun reconcile(kind: Kind, values: JsonArray, startedAt: Long, unavailable: Set<String> = emptySet()) {
        if (startedAt < mutationFloor) return
        val ids = values.mapNotNull { requestId(it.asObjectOrNull()) }.toSet()
        pending.filter { (id, request) -> request.kind == kind && request.sessionId !in unavailable &&
            id.substringAfter(':') !in ids && (mutations[id] ?: 0) <= startedAt }
            .keys.toList().forEach { resolve(kind, it.substringAfter(':')) }
        values.forEach { value ->
            val info = value.asObjectOrNull() ?: return@forEach
            val id = requestId(info) ?: return@forEach
            if ((mutations[key(kind, id)] ?: 0) <= startedAt && (mutations["session:${info.text("sessionID")}"] ?: 0) <= startedAt) {
                ask(info, kind, fromSnapshot = true)
            }
        }
        update()
    }

    fun seen(sessionId: String) {
        awaitingMetadata.remove(root(sessionId))
        queued.entries.removeIf { root(it.value.sessionId) == root(sessionId) }
        update()
    }

    /** Reads elsewhere may cover a completion before this window delivers its alert. */
    fun read() = update()

    /** V2 can finish without a message update. Its server idle time is then the completion time. */
    private fun idleAt(sessionId: String, timestamp: Long) {
        if (sessionId !in runs) return
        val previous = completions[sessionId]
        if (previous?.completedAt != null) {
            if (timestamp <= previous.completedAt) return
            // Background work can start another turn without a prompt. Its finish is a new completion.
            finished.remove(sessionId)
        }
        completions[sessionId] = Completion(previous?.messageId, timestamp, previous?.observedAt?.takeIf { previous.completedAt == null } ?: now())
        if (completions.size > 4096) completions.remove(completions.keys.first())
    }

    private fun isRead(sessionId: String): Boolean {
        val completedAt = completions[sessionId]?.completedAt ?: return false
        return completedAt <= (readAt(sessionId) ?: return false)
    }

    private fun terminal(sessionId: String, messageId: String? = null, completedAt: Long? = null) {
        val run = runs[sessionId] ?: return
        val previous = completions[sessionId]
        val distinct = previous != null && ((messageId != null && previous.messageId != null && messageId != previous.messageId &&
                (completedAt == null || previous.completedAt == null || completedAt > previous.completedAt)) ||
                (completedAt != null && previous.completedAt != null && completedAt > previous.completedAt && messageId != previous.messageId))
        if (distinct) finished.remove(sessionId)
        completions[sessionId] = if (previous == null || distinct) Completion(messageId, completedAt, now())
            else Completion(previous.messageId ?: messageId, previous.completedAt ?: completedAt, previous.observedAt)
        if (completions.size > 4096) completions.remove(completions.keys.first())
        if (!run.serverBusy) finish(sessionId)
    }

    private fun finish(sessionId: String) {
        val run = runs.remove(sessionId) ?: return
        if (run.failed) return
        if (!remember(finished, sessionId)) return
        if (knowsSession(sessionId)) return complete(sessionId)
        val settings = settings()
        if (isFocused() || !settings.enabled(Kind.COMPLETED) && !settings.enabled(Kind.PLAN_READY)) return
        awaitingMetadata[sessionId] = now() + READ_TIMEOUT_MS
        if (awaitingMetadata.size > 4096) awaitingMetadata.remove(awaitingMetadata.keys.first())
        attemptedReads.add(sessionId)
        loadSession?.invoke(sessionId)
    }

    private fun complete(sessionId: String) {
        if (!canComplete(sessionId) || isRead(sessionId)) return
        val kind = if (sessions[sessionId]?.agent == "plan") Kind.PLAN_READY else Kind.COMPLETED
        if (shouldNotify(sessionId, kind)) queued["completion:$sessionId"] = Notice(sessionId, kind)
    }

    private fun cancelCompletion(sessionId: String) {
        runs[sessionId]?.failed = true
        awaitingMetadata.remove(sessionId)
        queued.remove("completion:$sessionId")
    }

    fun aborted(sessionId: String) {
        cancelCompletion(sessionId)
        runs.remove(sessionId)
        remember(finished, sessionId)
        update()
    }

    private fun invalidateTree(sessionId: String) {
        val root = root(sessionId)
        runs.remove(root)
        runs.remove(sessionId)
        awaitingMetadata.remove(root)
        awaitingMetadata.remove(sessionId)
        queued.remove("completion:$root")
        queued.remove("completion:$sessionId")
    }

    private fun root(id: String): String {
        var current = id
        val visited = mutableSetOf<String>()
        while (visited.add(current)) current = sessions[current]?.parent ?: return current
        return id
    }

    private fun removeSession(id: String) {
        stuckSessions.remove(id)
        queued.remove("stuck:$id")
        mutate("session:$id")
        pending.filterValues { it.sessionId == id }.keys.toList().forEach { key ->
            pending.remove(key)
            queued.remove(key)
        }
        runs.remove(id)
        awaitingMetadata.remove(id)
        unreadable.remove(id)
        sessions.remove(id)
        completions.remove(id)
        queued.remove("completion:$id")
    }

    private fun canComplete(id: String): Boolean {
        val session = sessions[id]
        return session?.parent == null && session?.subagent != true && pending.values.none {
            inScope(it.sessionId) != false && (!knowsSession(it.sessionId) && it.sessionId !in unreadable || root(it.sessionId) == id)
        }
    }

    private fun shouldNotify(id: String, kind: Kind) = settings().enabled(kind) && inScope(id) == true && !isFocused()

    private fun mutate(key: String) {
        mutations.remove(key)
        mutations[key] = ++revision
        if (mutations.size > 8192) {
            val oldest = mutations.entries.first()
            mutationFloor = oldest.value
            mutations.remove(oldest.key)
        }
    }

    fun update() {
        val currentFocus = isFocused()
        if (currentFocus && !focused) dismiss()
        focused = currentFocus
        // An unnamed or extra notification is better than a missing one.
        awaitingMetadata.filter { it.value <= now() && inScope(it.key) != null }.keys.forEach {
            awaitingMetadata.remove(it)
            complete(it)
        }
        queued.entries.removeIf {
            !shouldNotify(it.value.sessionId, it.value.kind) ||
                it.key.startsWith("completion:") && (!canComplete(it.value.sessionId) || isRead(it.value.sessionId))
        }
        for ((id, request) in pending) {
            if (request.observed || request.revealAt > now()) continue
            // A global pending snapshot may contain another workspace's asks. Wait for metadata.
            if (inScope(request.sessionId) == null && settings().enabled(request.kind) && !isFocused()) continue
            request.observed = true
            if (shouldNotify(request.sessionId, request.kind)) queued[id] = Notice(request.sessionId, request.kind)
        }
        if (queued.isEmpty()) {
            batchAt = null
            titleReads.clear()
            if (awaitingMetadata.isEmpty()) attemptedReads.clear()
        }
        else if (batchAt == null) batchAt = maxOf(now() + 300, nextDeliveryAt)
    }

    fun nextDeadline(): Long? = (pending.values.filter { !it.observed && inScope(it.sessionId) != null }
        .map { it.revealAt } + awaitingMetadata.filterKeys { inScope(it) != null }.values + listOfNotNull(batchAt)).minOrNull()

    /** Only system notifications display a title. Events that arrive during the wait join the batch. */
    private fun waitForTitles(): Boolean {
        val load = loadSession ?: return false
        if (!settings().native || isFocused()) return false
        val missing = queued.values.map { it.sessionId }.filter { sessions[it]?.titleKnown != true && it !in attemptedReads }.toSet()
        if (missing.isEmpty()) return false
        attemptedReads.addAll(missing)
        titleReads.clear()
        titleReads.addAll(missing)
        batchAt = now() + READ_TIMEOUT_MS
        missing.forEach(load)
        return titleReads.isNotEmpty()
    }

    fun sessionLoaded(id: String) {
        if (!knowsSession(id)) {
            remember(unreadable, id)
            awaitingMetadata.computeIfPresent(id) { _, _ -> now() }
        }
        if (titleReads.remove(id) && titleReads.isEmpty() && batchAt != null) batchAt = now()
        update()
    }

    /** The chats of the batch that is due, so their destination windows can be checked first. */
    fun dueSessions(): Set<String> =
        if (batchAt == null || now() < batchAt!!) emptySet() else queued.values.map { it.sessionId }.toSet()

    /**
     * Recheck the originating project window, not app-wide visibility. [include] leaves out chats that
     * another window announces.
     */
    fun deliver(include: (String) -> Boolean = { true }): Delivery? {
        update()
        if (batchAt == null || now() < batchAt!! || waitForTitles()) return null
        val events = queued.values.filter { include(it.sessionId) }
        queued.clear()
        batchAt = null
        titleReads.clear()
        attemptedReads.retainAll(awaitingMetadata.keys)
        if (isFocused() || events.isEmpty()) return null
        val first = events.first()
        val descriptions = events.filter { it.sessionId == first.sessionId }.map { it.kind.label }.distinct()
        val otherChats = events.map { it.sessionId }.distinct().size - 1
        val message = descriptions.joinToString("; ") + if (otherChats > 0) "; Updates in $otherChats other ${if (otherChats == 1) "chat" else "chats"}" else ""
        nextDeliveryAt = now() + 5_000
        val settings = settings()
        return Delivery(first.sessionId, sessions[first.sessionId]?.title ?: UNTITLED, message,
            settings.native, events.any { it.kind in settings.sounds })
    }

    companion object {
        private const val UNTITLED = "Untitled chat"
        private const val READ_TIMEOUT_MS = 2_000
        private val CONTINUATIONS = setOf("tool-calls", "unknown")
        private fun key(kind: Kind, id: String) = "${kind.name}:$id"
        private fun requestId(info: JsonObject?) = info.text("id") ?: info.text("permissionID") ?: info.text("requestID")
        fun clean(value: String) = value.replace(Regex("[\\p{Cc}]"), " ").trim().take(180)
        private fun remember(set: MutableSet<String>, id: String): Boolean {
            if (!set.add(id)) return false
            if (set.size > 4096) set.remove(set.first())
            return true
        }
    }
}
