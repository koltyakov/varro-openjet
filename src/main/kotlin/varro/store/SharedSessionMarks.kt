package varro.store

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.intellij.openapi.Disposable
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.util.concurrency.AppExecutorUtil
import varro.protocol.*
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * Pinned chats, ToDo marks and Varro's recycle bin, shared by every Varro and OpenJet window of
 * this OS user. Ports upstream `pinned-session-manager.ts` and `todo-session-manager.ts`, and the
 * reading, restoring and deleting halves of `session-trash-manager.ts`.
 *
 * Changes block on a file lock, so they must not run on the EDT or the server event thread.
 */
@Service(Service.Level.APP)
class SharedSessionMarks internal constructor(
    directory: Path,
    private val now: () -> Long = System::currentTimeMillis,
    poll: Boolean = false,
) : Disposable {
    @Suppress("unused") // Created by the platform.
    constructor() : this(defaultDirectory(), poll = true)

    enum class Kind { PINS, TODOS, TRASH }
    fun interface Listener { fun changed(kind: Kind, external: Boolean) }

    private val listeners = CopyOnWriteArrayList<Listener>()
    private val pinFile = SharedMarksFile(directory.resolve("pins.json")) { _, _, external -> publish(Kind.PINS, external) }
    private val todoFile = SharedMarksFile(directory.resolve("todos.json")) { _, _, external -> publish(Kind.TODOS, external) }
    private val trashFile = SharedMarksFile(directory.resolve("trash.json")) { _, _, external ->
        hidden = hiddenIds()
        publish(Kind.TRASH, external)
    }
    @Volatile private var hidden: Set<String> = hiddenIds()
    /** When this IDE saw recent prompts and deletions, for marks that are saved or arrive later. */
    private val recentClears = linkedMapOf<String, Long>()
    // Java's file watching on macOS polls too, and only every few seconds.
    private val polling: ScheduledFuture<*>? = if (!poll) null else
        AppExecutorUtil.getAppScheduledExecutorService().scheduleWithFixedDelay({ runCatching { refresh() } }, POLL_MS, POLL_MS, TimeUnit.MILLISECONDS)

    fun addListener(listener: Listener): () -> Unit {
        listeners.add(listener)
        return { listeners.remove(listener) }
    }

    private fun publish(kind: Kind, external: Boolean) = listeners.forEach { it.changed(kind, external) }

    /** Reads files that another window changed since the last look. */
    fun refresh() {
        listOf(pinFile, todoFile, trashFile).forEach { it.refresh() }
        applyRecentClears()
    }

    /**
     * Adds marks a project saved before they were shared, unless they were removed since. The
     * caller drops its copy only when this returns; importing the same marks again is harmless.
     */
    fun import(pins: List<String>, todos: Map<String, Long>) {
        // Old pins have no time, so any recorded removal is newer.
        if (pins.isNotEmpty()) pinFile.update { body ->
            val ids = pinIds(body)
            writePins(body, ids + pins.filter { SharedMarksFile.isSessionId(it) && it !in ids && !SharedMarksFile.wasRemovedSince(body, it, 0) }.distinct())
        }
        if (todos.isNotEmpty()) todoFile.update { body ->
            val marks = SharedMarksFile.times(body.obj("marked"))
            for ((id, at) in todos) {
                if (!SharedMarksFile.isSessionId(id) || at < 0 || SharedMarksFile.wasRemovedSince(body, id, at)) continue
                marks[id] = maxOf(at, marks[id] ?: 0)
            }
            body.add("marked", Json.toElement(marks))
        }
    }

    // --- Pins -----------------------------------------------------------------

    fun pins(): List<String> = pinIds(pinFile.body)

    fun setPinned(id: String, pinned: Boolean): List<String> {
        pinFile.update { body ->
            val ids = pinIds(body)
            if (pinned) {
                writePins(body, listOf(id) + (ids - id))
                SharedMarksFile.forgetRemoval(body, id)
            } else unpin(body, ids, listOf(id))
        }
        return pins()
    }

    /** Takes no lock when none of [ids] is pinned. */
    fun unpin(ids: Collection<String>) {
        if (pins().any { it in ids }) pinFile.update { body -> unpin(body, pinIds(body), ids) }
    }

    /** Puts [source] where [target] is. */
    fun reorderPin(source: String, target: String): List<String> {
        if (source != target) pinFile.update { body ->
            val ids = pinIds(body).toMutableList()
            val from = ids.indexOf(source)
            val to = ids.indexOf(target)
            check(from >= 0 && to >= 0) { "Pinned session not found" }
            ids.removeAt(from)
            ids.add(to, source)
            writePins(body, ids)
        }
        return pins()
    }

    private fun unpin(body: JsonObject, pinned: List<String>, ids: Collection<String>) {
        val removed = pinned.filter { it in ids }
        if (removed.isEmpty()) return
        writePins(body, pinned - removed.toSet())
        SharedMarksFile.recordRemovals(body, removed, now())
    }

    private fun pinIds(body: JsonObject) = body.arr("pinned")?.strings().orEmpty().filter(SharedMarksFile::isSessionId).distinct()
    private fun writePins(body: JsonObject, ids: List<String>) = body.add("pinned", Json.array(ids))

    // --- ToDo marks -----------------------------------------------------------

    fun todos(): List<String> = marks(todoFile.body).keys.toList()

    fun setTodo(id: String, todo: Boolean): List<String> {
        todoFile.update { body ->
            if (todo) {
                body.add("marked", Json.toElement(marks(body).also { it[id] = now() }))
                SharedMarksFile.forgetRemoval(body, id)
            } else unmark(body, listOf(id))
        }
        applyRecentClears()
        return todos()
    }

    /** Clears the mark when a prompt created after it was set reaches the session. */
    fun clearTodoForPrompt(id: String, promptedAt: Long) {
        // A server clock that runs ahead must not clear marks the user sets after this prompt.
        rememberClear(id, minOf(promptedAt, now()))
        applyRecentClears()
    }

    fun removeTodo(id: String) {
        rememberClear(id, now())
        applyRecentClears()
    }

    private fun applyRecentClears() {
        fun cleared(body: JsonObject): List<String> {
            val clears = synchronized(recentClears) { recentClears.toMap() }
            return marks(body).filter { (id, markedAt) -> (clears[id] ?: -1) >= markedAt }.keys.toList()
        }
        // Another window may have set the mark again since this snapshot, so decide again under the lock.
        if (cleared(todoFile.body).isNotEmpty()) todoFile.update { body -> unmark(body, cleared(body)) }
    }

    private fun rememberClear(id: String, at: Long) = synchronized(recentClears) {
        val latest = maxOf(at, recentClears.remove(id) ?: 0)
        recentClears[id] = latest
        if (recentClears.size > MAX_RECENT_CLEARS) recentClears.keys.first().let(recentClears::remove)
    }

    private fun unmark(body: JsonObject, ids: List<String>) {
        val marks = marks(body)
        val removed = ids.mapNotNull { id -> marks.remove(id)?.let { id to it } }
        if (removed.isEmpty()) return
        body.add("marked", Json.toElement(marks))
        removed.forEach { (id, markedAt) -> SharedMarksFile.recordRemovals(body, listOf(id), maxOf(now(), markedAt)) }
    }

    private fun marks(body: JsonObject) = SharedMarksFile.times(body.obj("marked"))

    // --- Varro's recycle bin --------------------------------------------------

    /**
     * Chats another Varro host moved to its bin. OpenJet hides, restores and deletes them on
     * request, but never expires them: that host owns their retention.
     */
    fun trash(): List<JsonObject> = trashEntries(trashFile.body)

    fun isTrashed(id: String): Boolean = id in hidden

    /**
     * Removes the entry the user saw. [work] runs while the bin is locked, so another window's
     * restore either happens first, and keeps the chat, or finds that the entry is gone. Returns
     * whether the entry was still there.
     */
    fun removeTrash(rootID: String, deletedAt: Long?, work: (JsonObject) -> Unit = {}): Boolean = trashFile.update { body ->
        val entry = trashEntries(body).firstOrNull { it.str("rootID") == rootID && (deletedAt == null || it.long("deletedAt") == deletedAt) }
            ?: return@update false
        work(entry)
        body.add("entries", Json.array(body.arr("entries")!!.filter { it != entry }))
        SharedMarksFile.recordRemovals(body, sessionIds(entry), maxOf(now(), entry.long("deletedAt") ?: 0))
        true
    }

    private fun trashEntries(body: JsonObject): List<JsonObject> = (body.arr("entries") ?: JsonArray()).mapNotNull { value ->
        value.asObjectOrNull()?.takeIf { entry ->
            val root = entry.str("rootID")
            root != null && entry.obj("root").str("id") == root && entry.long("deletedAt") != null &&
                entry.obj("root").text("directory") != null && root in sessionIds(entry)
        }
    }

    private fun hiddenIds(): Set<String> = trashEntries(trashFile.body).flatMapTo(hashSetOf(), ::sessionIds)
    private fun sessionIds(entry: JsonObject): List<String> = entry.arr("sessions")?.mapNotNull { it.asObjectOrNull().text("id") }.orEmpty()

    override fun dispose() { polling?.cancel(false) }

    companion object {
        private const val MAX_RECENT_CLEARS = 500
        private const val POLL_MS = 2_000L

        fun getInstance(): SharedSessionMarks = service()
        internal fun defaultDirectory(): Path = VarroStateDirectory.resolve("session-marks")
    }
}
