package varro.host

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import varro.protocol.*
import varro.store.VarroStore

/**
 * This project's recycle bin, plus the chats other Varro hosts moved to theirs. OpenJet's own
 * entries archive the session on the server; a Varro entry only hides it, so restoring one just
 * removes the entry, and its retention stays with the host that wrote it.
 */
class SessionTrash(
    private val store: VarroStore,
    private val request: (String, String, JsonElement?, String?) -> JsonElement?,
    private val now: () -> Long = System::currentTimeMillis,
    private val journal: varro.store.JsonJournal? = null,
    private val legacyUnarchive: () -> Boolean = { false },
    private val marks: varro.store.SharedSessionMarks? = null,
    /** Whether this view's history covers a chat that another host moved to its bin. */
    private val inScope: (JsonObject) -> Boolean = { false },
    /** Whether the server can keep side threads, which only `/session/:id/side-threads` lists. */
    private val supportsSideThreads: () -> Boolean = { false },
) {
    init {
        synchronized(store) {
            journal?.read(Json.obj("entries" to store.recycleBin))?.arr("entries")?.let { store.recycleBin = it }
        }
    }

    private val log = com.intellij.openapi.diagnostic.logger<SessionTrash>()

    /**
     * Serializes recycle-bin operations. Network calls run under this lock only;
     * the store monitor, which the EDT and the event thread also take, is held
     * just for in-memory reads and read-modify-writes.
     */
    private val operations: Any = synchronized(LOCKS) { LOCKS.getOrPut(store) { Any() } }

    private fun entries(): JsonArray = synchronized(store) { store.recycleBin }

    private fun update(change: (JsonArray) -> JsonArray) = synchronized(store) {
        val entries = change(store.recycleBin)
        journal?.write(Json.obj("entries" to entries))
        store.recycleBin = entries
    }

    fun isHidden(id: String): Boolean = marks?.isTrashed(id) == true || entries().any { entry ->
        entry.asObjectOrNull().str("rootID") == id ||
            entry.asObjectOrNull().arr("sessions")?.any { it.asObjectOrNull().str("id") == id } == true
    }

    /** Every session a list must leave out, read once. */
    fun hiddenIds(): Set<String> = buildSet {
        for (entry in entries().map { it.asObjectOrNull() } + marks?.trash().orEmpty()) {
            entry.text("rootID")?.let(::add)
            entry.arr("sessions")?.forEach { it.asObjectOrNull().text("id")?.let(::add) }
        }
    }

    fun recycle(id: String, directory: String?) = synchronized(operations) {
        if (marks?.isTrashed(id) == true || entries().any { it.asObjectOrNull().str("rootID") == id }) return@synchronized
        val root = request("GET", "/session/${encode(id)}", null, directory).asObjectOrNull()
            ?: error("Session could not be loaded")
        val tree = readTree(root, directory)
        // A running command is no longer accessible once the chat is in the bin.
        val statuses = mutableMapOf<String?, JsonObject>()
        for ((sessionId, record) in tree) {
            val folder = record.str("directory") ?: directory
            val status = statuses.getOrPut(folder) {
                request("GET", "/session/status", null, folder).asObjectOrNull() ?: error("Malformed session status response")
            }.obj(sessionId)
            if (status.str("type") in setOf("busy", "retry"))
                request("POST", "/session/${encode(sessionId)}/abort", Json.obj("hold" to true), folder)
        }
        // Persist the original records before archiving. Incomplete archives remain restorable.
        update { entries ->
            entries.apply { add(Json.obj("rootID" to id, "root" to root, "sessions" to tree.values,
                "archivedTimes" to Json.obj(),
                "deletedAt" to now(), "expiresAt" to now() + RETENTION_MS, "retained" to true)) }
        }
        store.removeSessionUnreadState(tree.keys)
        val archivedTimes = Json.obj()
        tree.forEach { (sessionId, record) ->
            val archived = request("PATCH", "/session/${encode(sessionId)}",
                Json.obj("time" to Json.obj("archived" to now())), record.str("directory") ?: directory).asObjectOrNull()
            if (archived.str("id") == sessionId) archived.obj("time")?.let { time ->
                archivedTimes.add(sessionId, Json.obj("updated" to time.long("updated"), "archived" to time.long("archived")))
            }
        }
        update { entries ->
            entries.first { it.asJsonObject.str("rootID") == id }.asJsonObject.add("archivedTimes", archivedTimes)
            entries
        }
        unpin(tree.keys)
    }

    private fun readTree(root: JsonObject, directory: String?): Map<String, JsonObject> {
        val tree = linkedMapOf<String, JsonObject>()
        val pending = ArrayDeque<JsonObject>()
        pending.add(root)
        while (pending.isNotEmpty()) {
            val record = pending.removeFirst()
            val id = record.text("id") ?: error("Missing session id")
            check(tree.put(id, record) == null) { "Duplicate session in recycled tree" }
            val children = request("GET", "/session/${encode(id)}/children", null, record.str("directory") ?: directory)
                .asArrayOrNull() ?: error("Could not load session children")
            check(tree.size + pending.size + children.size() <= 10_000) { "Session tree is too large" }
            children.forEach { pending.add(it.asJsonObject) }
        }
        return tree
    }

    /**
     * Lists the bin after purging expired entries. A purge that fails is retried on
     * a later listing rather than making the bin unreadable.
     */
    fun list(): JsonArray = synchronized(operations) {
        entries().forEach {
            val entry = it.asJsonObject
            if ((entry.long("expiresAt") ?: Long.MAX_VALUE) > now()) return@forEach
            val id = entry.str("rootID") ?: return@forEach
            runCatching { expire(id, entry) }.onFailure { failure ->
                log.warn("Could not purge expired recycled session $id: ${failure.message}")
            }
        }
        limit(visible())
    }

    /** Own entries first: the page rejects a session that two entries contain. */
    private fun visible(): List<JsonObject> {
        val own = entries().mapNotNull { it.asObjectOrNull() }
        val ids = own.flatMapTo(hashSetOf(), ::sessionIds)
        return own + shared().filter { entry -> sessionIds(entry).none { it in ids } }
    }

    private fun shared() = marks?.trash().orEmpty().filter { inScope(it.obj("root")!!) }
    private fun sessionIds(entry: JsonObject) = entry.arr("sessions")?.mapNotNull { it.asObjectOrNull().text("id") }.orEmpty()

    private fun unpin(ids: Collection<String>) {
        try { marks?.unpin(ids) } catch (failure: Exception) { log.warn("Could not unpin deleted sessions", failure) }
    }

    /**
     * Permanently deletes an expired tree only while it is still the archived tree
     * this host recycled. Another client on the shared server (VS Code, the TUI,
     * another project) may have restored and continued it since; that work must
     * survive, so the tombstone is dropped without deleting anything.
     */
    private fun expire(id: String, entry: JsonObject) {
        val directory = entry.obj("root").str("directory")
        val current = try {
            request("GET", "/session/${encode(id)}", null, directory).asObjectOrNull() ?: error("Invalid recycled session response")
        } catch (failure: Exception) {
            if (failure.message?.startsWith("404 ") != true) throw failure
            return forget(id)
        }
        check(current.str("id") == id) { "Invalid recycled session response" }
        val rootTime = current.obj("time") ?: return
        val archived = rootTime.long("archived")?.takeIf { it > 0 } ?: return forget(id)
        val saved = entry.obj("archivedTimes")
        if (saved == null) {
            // Older journals lack post-archive times. Preserve the existing root-only
            // expiry policy, but never authorize recursive deletion on that evidence.
            val recycledAt = maxOf(archived, entry.long("deletedAt") ?: archived)
            if ((rootTime.long("updated") ?: return) > recycledAt + ARCHIVE_UPDATE_TOLERANCE_MS) return forget(id)
        }
        val tree = readTree(current, directory)
        val original = entry.arr("sessions")?.map { it.asJsonObject }?.associateBy { it.text("id")!! } ?: return
        if (tree.keys != original.keys + id) return forget(id)
        for ((key, record) in tree) {
            val previous = original[key]
            if (previous != null && (previous.str("parentID") != record.str("parentID") ||
                previous.str("directory") != record.str("directory") || previous.str("title") != record.str("title"))) return forget(id)
            val time = record.obj("time") ?: return
            val archivedAt = time.long("archived")?.takeIf { it > 0 } ?: return forget(id)
            if (saved == null) continue
            val before = saved.obj(key) ?: return
            val expectedArchive = before.long("archived") ?: return
            val expectedUpdate = before.long("updated") ?: return
            val updated = time.long("updated") ?: return
            if (archivedAt != expectedArchive || updated != expectedUpdate) return forget(id)
        }
        if (saved == null && tree.size > 1) return
        if (tree.any { (key, record) -> hasSideThreads(key, record.str("directory") ?: directory) }) {
            // OpenCode would delete them too, and nothing in the bin shows that they exist.
            log.info("Keeping expired recycled session $id because it has side threads")
            return
        }
        remove(id, false, entry.long("deletedAt"))
    }

    /** Throws when the server cannot tell. The entry then stays for a later attempt. */
    private fun hasSideThreads(id: String, directory: String?): Boolean = supportsSideThreads() &&
        !(request("GET", "/session/${encode(id)}/side-threads", null, directory).asArrayOrNull() ?: error("Could not load side threads")).isEmpty

    private fun forget(id: String) = update { entries -> Json.array(entries.filter { it.asObjectOrNull().str("rootID") != id }) }

    /**
     * Deletes the entries the user saw, by the time each was moved to the bin, and returns the
     * deleted roots. One failure does not stop the rest: the view reloads the bin once this ends,
     * and would keep showing chats deleted later.
     */
    fun empty(deletedAt: Map<String, Long>): List<String> {
        val results = visible().filter { deletedAt[it.str("rootID")] == it.long("deletedAt") }
            .map { entry -> entry.str("rootID")!!.let { id -> id to runCatching { remove(id, false, entry.long("deletedAt")) } } }
        results.firstNotNullOfOrNull { it.second.exceptionOrNull() }?.let { throw it }
        return results.filter { it.second.getOrThrow() }.map { it.first }
    }

    /**
     * Restores or permanently deletes one entry. False when it is no longer in the bin, or when
     * [deletedAt] names another entry: a chat restored and moved to the bin again is a new one.
     */
    fun remove(id: String, restore: Boolean, deletedAt: Long? = null): Boolean = synchronized(operations) {
        val entry = entries().firstOrNull { it.asObjectOrNull().str("rootID") == id }.asObjectOrNull()
            ?: return@synchronized removeShared(id, restore, deletedAt)
        if (!restore && deletedAt != entry.long("deletedAt")) return@synchronized false
        val sessions = entry.arr("sessions") ?: error("Missing recycled session tree")
        if (restore) {
            // Old tombstones may refer to sessions already permanently deleted.
            sessions.forEach { session ->
                val record = session.asJsonObject
                request("GET", "/session/${encode(record.str("id")!!)}", null, record.str("directory"))
            }
            sessions.forEach { session ->
                val record = session.asJsonObject
                val archived = record.obj("time").long("archived")?.takeIf { it > 0 }
                // V1 uses a numeric timestamp; V2 explicitly unarchives with null.
                val restoreTime = archived ?: if (legacyUnarchive()) 0L else null
                request("PATCH", "/session/${encode(record.str("id")!!)}",
                    Json.obj("time" to Json.obj("archived" to restoreTime)), record.str("directory"))
            }
        } else {
            // Deleting a root recursively removes its children on OpenCode.
            try {
                val path = "/session/${encode(id)}"
                val directory = entry.obj("root").str("directory")
                // A folder can have several OpenCode databases, so an equal ID is not proof enough.
                verifyRoot(entry.obj("root"), request("GET", path, null, directory).asObjectOrNull())
                val deleted = request("DELETE", path, null, directory)
                if (deleted?.isJsonPrimitive != true || !deleted.asJsonPrimitive.isBoolean || !deleted.asBoolean) {
                    request("GET", path, null, directory)
                    error("OpenCode did not confirm session deletion: $id")
                }
            } catch (failure: Exception) {
                if (failure.message?.startsWith("404 ") != true) throw failure
            }
            unpin(sessionIds(entry) + id)
        }
        forget(id)
        true
    }

    private fun removeShared(id: String, restore: Boolean, deletedAt: Long?): Boolean {
        val shared = shared().firstOrNull { it.str("rootID") == id } ?: return false
        if (!restore && deletedAt != shared.long("deletedAt")) return false
        if (restore) return marks!!.removeTrash(id, null)
        return marks!!.removeTrash(id, deletedAt) { entry ->
            val root = entry.obj("root")!!
            fun missing(failure: Exception) = failure.message?.startsWith("404 ") == true
            val current = try { request("GET", "/session/${encode(id)}", null, root.str("directory")).asObjectOrNull() }
                catch (failure: Exception) { if (missing(failure)) null else throw failure }
            // The chat can belong to another host's server, where dropping the entry would bring it back.
            check(current != null && (current.str("projectID") == root.str("projectID") || isSameRoot(root, current))) { UNVERIFIED }
            verifyRoot(root, current)
            entry.arr("sessions")!!.mapNotNull { it.asObjectOrNull() }.forEach { session ->
                val path = "/session/${encode(session.str("id") ?: return@forEach)}"
                try {
                    val deleted = request("DELETE", path, null, session.str("directory"))
                    if (deleted?.isJsonPrimitive != true || !deleted.asJsonPrimitive.isBoolean || !deleted.asBoolean) {
                        request("GET", path, null, session.str("directory"))
                        error("OpenCode did not confirm session deletion: ${session.str("id")}")
                    }
                } catch (failure: Exception) { if (!missing(failure)) throw failure }
            }
        }.also { deleted -> if (deleted) unpin(sessionIds(shared)) }
    }

    /**
     * OpenCode can give a repository a new project ID, as 2.7.0 does for remotes with capitals in their
     * path. The chat is still the same when its creation time and folder were both recorded and match.
     */
    private fun isSameRoot(saved: JsonObject, current: JsonObject): Boolean {
        val created = saved.obj("time").long("created") ?: return false
        val directory = saved.text("directory") ?: return false
        return created == current.obj("time").long("created") &&
            varro.server.WorkspacePaths.isSame(directory, current.text("directory"))
    }

    /** Older entries lack some of these fields. */
    private fun verifyRoot(saved: JsonObject?, current: JsonObject?) {
        val created = saved.obj("time").long("created")
        val directory = saved.text("directory")
        check((created == null || created == (current.obj("time").long("created") ?: created)) &&
            (directory == null || varro.server.WorkspacePaths.isSame(directory, current.text("directory") ?: directory))) { UNVERIFIED }
    }

    companion object {
        private const val UNVERIFIED = "Cannot verify this chat on the connected OpenCode server. Delete it from the server that owns it."
        private const val MAX_ENTRIES = 1_000
        private const val MAX_SESSIONS = 50_000

        /** The newest entries the page accepts. It drops the whole list when a limit is exceeded. */
        internal fun limit(entries: List<JsonObject>): JsonArray {
            var sessions = 0
            return Json.array(entries.sortedByDescending { it.long("deletedAt") ?: 0 }.take(MAX_ENTRIES)
                .takeWhile { sessions += it.arr("sessions")?.size() ?: 0; sessions <= MAX_SESSIONS })
        }

        const val RETENTION_MS = 7L * 24 * 60 * 60 * 1000

        /** One operation lock per store: every chat view has its own [SessionTrash]. */
        private val LOCKS = java.util.WeakHashMap<VarroStore, Any>()

        /** Archiving itself bumps `time.updated`; later activity means the tree was resumed. */
        private const val ARCHIVE_UPDATE_TOLERANCE_MS = 60_000L
        private fun encode(id: String) = java.net.URLEncoder.encode(id, Charsets.UTF_8)
    }
}
