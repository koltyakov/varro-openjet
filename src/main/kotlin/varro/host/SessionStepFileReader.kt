package varro.host

import com.google.gson.JsonObject
import varro.protocol.*
import varro.server.*
import java.nio.file.Path
import java.util.concurrent.CancellationException
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

internal class SessionStepFileReader(
    private val backend: RestProxy.Backend,
    private val authorized: (String, String) -> Boolean,
    private val hidden: (String) -> Boolean,
    private val database: () -> Path,
    private val dataDirectory: () -> Path,
) {
    fun read(id: String, directory: String?, cancelled: () -> Boolean): JsonObject {
        require(!hidden(id)) { "404 Session not found" }
        val generation = backend.requestGeneration()
        val version = backend.apiVersion
        val options = RequestOptions(directory = directory, deadlineNanos = System.nanoTime() + 15_000_000_000L,
            isCancelled = { cancelled() || backend.requestGeneration() != generation || version != backend.apiVersion })
        val session = backend.request("GET", "/session/${OpenCodeV2Adapter.encode(id)}", options = options).data.asObjectOrNull()
        val canonical = session.text("directory")
        require(session != null && session.str("id") == id && canonical != null && authorized(id, canonical) &&
            (directory == null || WorkspacePaths.isSame(directory, canonical))) { "404 Session not found" }
        options.checkCancelled()
        val local = !backend.isAttachOnly()
        val records = if (local) LocalStepFiles.read(database(), id, version, hidden, options::checkCancelled) else null
        val (tree, incomplete) = records?.let { it to false } ?: ApiReader(backend, options, hidden, version == 2).tree(session)
        options.checkCancelled()
        val result = SessionStepFiles.combine(tree.first(), tree.drop(1), if (local) dataDirectory() else null, incomplete)
        if (options.isCancelled()) throw CancellationException()
        return result
    }

    private class ApiReader(val backend: RestProxy.Backend, val options: RequestOptions, val hidden: (String) -> Boolean, val native: Boolean) {
        private class Budget(bytes: Long, var files: Int, val deadline: Long) {
            val bytes = AtomicLong(bytes)
        }

        private fun get(budget: Budget, path: String, limit: Long, directory: String? = null): OpenCodeResponse {
            val allowed = minOf(budget.bytes.get(), limit)
            if (allowed <= 0 || System.nanoTime() >= budget.deadline) throw java.net.http.HttpTimeoutException("Step file scan limit reached")
            return backend.request("GET", path, options = options.copy(captureNextCursor = !native, directory = directory,
                unscoped = directory == null, maxResponseBytes = allowed, deadlineNanos = budget.deadline,
                onResponseBytes = { budget.bytes.addAndGet(-it.toLong()) }))
        }

        fun tree(root: JsonObject): Pair<List<SessionStepFiles.Record>, Boolean> {
            val rootID = root.text("id")!!
            val now = System.nanoTime()
            val budget = Budget(12L * 1024 * 1024, 50_000, now + 10_000_000_000L)
            val discovery = Budget(4L * 1024 * 1024, 0, now + 5_000_000_000L)
            val canonicalRoot = if (native) {
                val info = get(budget, "/api/session/${OpenCodeV2Adapter.encode(rootID)}", 1024 * 1024).data.asObjectOrNull().obj("data")
                require(info != null && info.str("id") == rootID && WorkspacePaths.isSame(root.str("directory"), info.obj("location").str("directory"))) {
                    "Session moved while reading step files"
                }
                info
            } else root
            Executors.newVirtualThreadPerTaskExecutor().use { workers ->
                val descendants = workers.submit<Pair<List<JsonObject>, Boolean>> {
                    discover(canonicalRoot, discovery).also { budget.bytes.addAndGet(discovery.bytes.get().coerceAtLeast(0)) }
                }
                val records = mutableListOf(history(canonicalRoot, budget))
                val (children, incomplete) = descendants.get()
                // Keep the parent-before-child order; allocate disjoint shares to concurrent readers.
                val concurrency = minOf(4, children.size)
                if (concurrency > 0) {
                    val reads = (0 until concurrency).map { index ->
                        val share = Budget(budget.bytes.get() / concurrency, budget.files / concurrency, budget.deadline)
                        workers.submit<List<Pair<Int, SessionStepFiles.Record>>> {
                            (index until children.size step concurrency).map { it to history(children[it], share) }
                        }
                    }
                    records.addAll(reads.flatMap { it.get() }.sortedBy { it.first }.map { it.second })
                }
                return records to incomplete
            }
        }

        private fun discover(root: JsonObject, budget: Budget): Pair<List<JsonObject>, Boolean> {
            val queue = ArrayDeque<JsonObject>().apply { add(root) }
            val seen = mutableSetOf(root.text("id")!!)
            val children = mutableListOf<JsonObject>()
            var remainingRows = 1000
            var incomplete = false
            while (queue.isNotEmpty()) {
                val parent = queue.removeFirst()
                val id = parent.text("id")!!
                val cursors = mutableSetOf<String>()
                var cursor: String? = null
                var pageSize = 100
                try {
                    while (true) {
                        val limit = minOf(pageSize, 500 - children.size, remainingRows)
                        if (limit <= 0) return children to true
                        val path = if (native) "/api/session?parentID=${OpenCodeV2Adapter.encode(id)}&limit=$limit" +
                            (cursor?.let { "&cursor=${OpenCodeV2Adapter.encode(it)}" } ?: "") else "/session/${OpenCodeV2Adapter.encode(id)}/children"
                        val reply = try { get(budget, path, budget.bytes.get() / (if (native && pageSize > 10) 2 else 1),
                            if (native) null else parent.str("directory")) } catch (large: OpenCodeResponseTooLargeException) {
                            if (!native || pageSize == 10) throw large
                            pageSize = 10
                            continue
                        }
                        val page = reply.data.asObjectOrNull()
                        val rows = (if (native) page.arr("data") else reply.data.asArrayOrNull()) ?: error("Invalid child session page")
                        remainingRows -= rows.size()
                        for (value in rows.take(if (native) limit else 500 - children.size)) {
                            val child = value.asObjectOrNull() ?: continue
                            val childID = child.text("id") ?: continue
                            if (child.str("parentID") != id || hidden(childID) || InternalHelperSessions.isHidden(child) || !seen.add(childID)) continue
                            children.add(child)
                            queue.add(child)
                        }
                        if (!native && (remainingRows < 0 || children.size == 500)) incomplete = true
                        cursor = page.obj("cursor").text("next")?.takeIf { rows.size() >= limit } ?: break
                        check(cursors.add(cursor)) { "Repeated child session cursor" }
                    }
                } catch (failure: Exception) {
                    if (options.isCancelled()) throw CancellationException()
                    incomplete = true
                }
            }
            return children to incomplete
        }

        private fun history(session: JsonObject, budget: Budget): SessionStepFiles.Record {
            val path = "/session/${OpenCodeV2Adapter.encode(session.text("id")!!)}"
            val rows = mutableListOf<JsonObject>()
            var cursor: String? = null
            val cursors = mutableSetOf<String>()
            var limit = 100
            var complete = false
            var missing = false
            var source: SessionPlacement? = null
            var uncertain = false
            try {
                for (pageNumber in 0 until 50) {
                    if (budget.files <= 0) break
                    val bytes = budget.bytes.get()
                    val suffix = if (native) cursor?.let { "&cursor=${OpenCodeV2Adapter.encode(it)}" } ?: "&order=desc"
                        else cursor?.let { "&before=${OpenCodeV2Adapter.encode(it)}" }.orEmpty()
                    val reply = try { get(budget, "${if (native) "/api" else ""}$path/message?limit=$limit$suffix", if (limit > 10) bytes / 2 else bytes,
                        if (native) null else session.str("directory")) }
                    catch (large: OpenCodeResponseTooLargeException) { if (limit == 10) break; limit = 10; continue }
                    val page = reply.data.asObjectOrNull()
                    val messages = (if (native) page.arr("data") else reply.data.asArrayOrNull()) ?: error("Invalid step history page")
                    val items = messages.mapNotNull { it.asObjectOrNull() }
                    for (item in if (native) items else items.asReversed()) {
                        val row = if (native) item else SessionStepFiles.legacy(item)
                        val count = row.obj("snapshot").arr("files")?.size() ?: 0
                        if (count > budget.files) { row.obj("snapshot")?.remove("files"); missing = true }
                        else budget.files -= count
                        rows.add(row)
                    }
                    cursor = if (native) page.obj("cursor").text("next") else reply.nextCursor
                    if (cursor == null || messages.size() == 0) { complete = true; break }
                    if (missing || budget.files <= 0) break
                    check(cursors.add(cursor)) { "Repeated step history cursor" }
                }
                val fork = session.obj("fork").text("sessionID")
                val copied = rows.firstOrNull { it.str("type") == "assistant" && SessionPlacement.copied.matches(it.str("id").orEmpty()) }
                if (native && fork != null && copied != null) {
                    uncertain = true
                    val moves = get(budget, "/api/session/${OpenCodeV2Adapter.encode(fork)}/message?type=location-switched&limit=100&order=desc", 1024 * 1024)
                        .data.asObjectOrNull().arr("data") ?: error("Invalid fork moves")
                    source = SessionPlacement.beforeMove(moves.mapNotNull { it.asObjectOrNull() }, copied.obj("time").long("created")!!)
                    uncertain = source == null && moves.size() == 100
                }
            } catch (failure: Exception) {
                if (options.isCancelled()) throw CancellationException()
                missing = true
            }
            return SessionStepFiles.parse(session, rows, native, complete, source, uncertain, missing)
        }
    }
}
