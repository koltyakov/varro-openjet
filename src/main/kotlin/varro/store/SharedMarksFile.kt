package varro.store

import com.google.gson.JsonObject
import varro.protocol.Json
import varro.protocol.asObjectOrNull
import varro.protocol.long
import varro.protocol.num
import varro.protocol.obj
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * One kind of session mark, shared by every Varro and OpenJet window of this OS user. Port of
 * upstream `shared-marks-store.ts`; both hosts read and write the same files.
 *
 * The file is authoritative. [body] is a snapshot for quick reads, and every change rereads the
 * file under its cross-process lock first. Unknown fields are kept unless [parse] projects them out.
 */
internal class SharedMarksFile(
    private val path: Path,
    private val parse: (JsonObject) -> JsonObject = { it },
    initialRead: Boolean = true,
    /** Runs outside every lock. `external` is true for changes made by another process. */
    private val changed: (previous: JsonObject, current: JsonObject, external: Boolean) -> Unit,
) {
    private val log = com.intellij.openapi.diagnostic.logger<SharedMarksFile>()
    private val journal = JsonJournal(path)
    private val updates = ReentrantLock()
    private var stamp: Any? = null
    @Volatile private var snapshot = parse(Json.obj())

    init { if (initialRead) runCatching { reload() }.onFailure { log.warn("Could not read $path: ${it.message}") } }

    /** Callers must not modify it. */
    val body: JsonObject get() = snapshot

    /** Admission must not skip a refresh because another thread is writing, or use a stale file on error. */
    fun refreshRequired(force: Boolean = false) {
        val previous: JsonObject
        val current = updates.withLock {
            if (!force && stamp(strict = true) == stamp) return
            previous = snapshot
            reload()
            snapshot
        }
        publish(previous, current, external = true)
    }

    /** Picks up another process's change. A file that cannot be read keeps the last known marks. */
    fun refresh() {
        // A running update rereads the file itself, and can take as long as an OpenCode request.
        if (!updates.tryLock()) return
        val previous = snapshot
        try {
            val current = stamp()
            if (current == stamp) return
            try { reload() } catch (failure: Exception) {
                stamp = current
                log.warn("Could not read $path: ${failure.message}")
            }
        } finally { updates.unlock() }
        publish(previous, snapshot, external = true)
    }

    /** Saves [change]'s edits. Nothing is saved when it throws, or when the file is unsupported. */
    fun <T> update(afterSave: () -> Unit = {}, change: (JsonObject) -> T): T {
        val previous: JsonObject
        var saved: JsonObject
        var next: JsonObject
        val result = updates.withLock {
            val release = NativeFileLock.acquire(path.resolveSibling("${path.fileName}.lock"))
            try {
                previous = snapshot
                reload()
                saved = snapshot
                next = saved
                runCatching {
                    val draft = saved.deepCopy()
                    val value = change(draft)
                    if (draft != saved) {
                        draft.addProperty("version", VERSION)
                        journal.write(draft)
                        snapshot = draft
                        stamp = stamp()
                        next = draft
                    }
                    // A migrating project retires its journal before another host can take the entry.
                    afterSave()
                    value
                }
            } finally { release() }
        }
        publish(previous, saved, external = true)
        publish(saved, next, external = false)
        return result.getOrThrow()
    }

    private fun publish(previous: JsonObject, current: JsonObject, external: Boolean) {
        if (previous != current) changed(previous, current, external)
    }

    private fun reload() {
        val current = stamp()
        val contents = try { Files.readString(path) } catch (_: NoSuchFileException) { null }
        snapshot = if (contents == null) parse(Json.obj()) else {
            val body = Json.parseOrNull(contents).asObjectOrNull()
            // Never replace a file this version cannot understand.
            check(body.num("version") == VERSION.toDouble()) { "Unsupported Varro state file: $path" }
            parse(body!!)
        }
        stamp = current
    }

    /** Each atomic replacement changes the file's identity, so an equal time and size is not enough. */
    private fun stamp(strict: Boolean = false): Any? = try {
        Files.readAttributes(path, java.nio.file.attribute.BasicFileAttributes::class.java)
            .let { listOf(it.fileKey(), it.lastModifiedTime(), it.size()) }
    } catch (_: NoSuchFileException) { null }
    catch (failure: java.io.IOException) { if (strict) throw failure else null }

    companion object {
        const val VERSION = 1
        const val MAX_REMOVALS = 10_000

        fun isSessionId(id: String) = id.length in 1..512 && id.none { it.code <= 0x1f || it.code == 0x7f }

        /** Session IDs with the time each was marked or removed. */
        fun times(value: JsonObject?): MutableMap<String, Long> {
            val times = linkedMapOf<String, Long>()
            value?.entrySet()?.forEach { (id, _) ->
                if (isSessionId(id)) value.num(id)?.takeIf { it.isFinite() && it >= 0 }?.let { times[id] = it.toLong() }
            }
            return times
        }

        /**
         * Whether a mark was removed after it was set, so a project that has not migrated yet cannot
         * bring it back. Anything up to `forgottenUntil` counts as removed, because its record is gone.
         */
        fun wasRemovedSince(body: JsonObject, id: String, markedAt: Long): Boolean =
            maxOf(body.obj("removed").long(id) ?: -1, body.long("forgottenUntil") ?: -1) >= markedAt

        fun recordRemovals(body: JsonObject, ids: Collection<String>, at: Long) {
            if (ids.isEmpty()) return
            val removed = times(body.obj("removed"))
            for (id in ids) {
                val latest = maxOf(at, removed.remove(id) ?: 0)
                removed[id] = latest
            }
            var forgotten = body.long("forgottenUntil") ?: -1
            val oldest = removed.entries.iterator()
            while (removed.size > MAX_REMOVALS) {
                forgotten = maxOf(forgotten, oldest.next().value)
                oldest.remove()
            }
            body.add("removed", Json.toElement(removed))
            if (forgotten >= 0) body.addProperty("forgottenUntil", forgotten)
        }

        fun forgetRemoval(body: JsonObject, id: String) { body.obj("removed")?.remove(id) }
    }
}
