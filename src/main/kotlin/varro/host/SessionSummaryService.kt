package varro.host

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.intellij.openapi.diagnostic.logger
import varro.protocol.Json
import varro.protocol.asArrayOrNull
import varro.protocol.asObjectOrNull
import varro.protocol.obj
import varro.protocol.str
import varro.server.OpenCodeResponseTooLargeException
import varro.server.RequestOptions
import varro.server.WorkspacePaths
import java.net.URLEncoder
import java.util.concurrent.CancellationException
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore

internal class SessionSummaryService(
    private val readLocal: (String) -> SessionSummary.History?,
    private val apiVersion: () -> Int = { 1 },
    now: () -> Long = System::currentTimeMillis,
    private val request: (String, RequestOptions) -> JsonElement?,
) {
    private val limited = SessionSummaryCooldowns(now)
    /** Shared by all summaries, because the session list asks for several at once. */
    private val descendantReads = Semaphore(4, true)

    fun read(sessionId: String, directory: String?): JsonObject {
        val key = historyKey(sessionId, directory, "session")
        limited.get(key)?.summary?.let { return it.deepCopy() }
        val path = "/session/${encoded(sessionId)}"
        val options = RequestOptions(directory = directory)
        fun metadata() = if (apiVersion() == 2) request(path, options).asObjectOrNull().obj("metadata") else null
        readLocal(sessionId)?.let { history ->
            return SessionSummary.summarize(history, metadata = metadata()).also {
                if (history.subagentHistoryLimited) limited.remember(key, it.deepCopy())
            }
        }
        val diffs = try {
            request("$path/diff", options)
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: Exception) {
            // Snapshot objects can disappear while the session's messages remain readable.
            logger<SessionSummaryService>().warn("Could not load diffs while summarizing $sessionId; using message edits: ${failure.message}")
            JsonArray()
        }
        // Neither the descendant tree nor pause metadata can fill in a missing root.
        val messages = messages(sessionId, options, ROOT_MAX_BYTES)
            ?: return SessionSummary.rootLimited(diffs).also { limited.remember(key, it.deepCopy()) }
        val sessions = request("/session?limit=1000000", options).asArrayOrNull()?.mapNotNull { it.asObjectOrNull() }
            ?: error("OpenCode returned an invalid session list")
        val metadata = metadata()
        val children = descendants(sessions, sessionId)
        val histories = readDescendants(children.map { it.str("id")!! }, directory, options)
        return SessionSummary.summarize(SessionSummary.History(messages,
            children.zip(histories) { child, history -> SessionSummary.Descendant(child.obj("tokens"), history.orEmpty()) },
            subagentHistoryLimited = null in histories), diffs, metadata)
    }

    private fun descendants(sessions: List<JsonObject>, root: String): List<JsonObject> {
        val children = sessions.groupBy { it.str("parentID") }
        val seen = mutableSetOf(root)
        val pending = ArrayDeque<String>().apply { add(root) }
        return buildList {
            while (pending.isNotEmpty()) {
                for (child in children[pending.removeFirst()].orEmpty()) {
                    val id = child.str("id") ?: continue
                    if (!seen.add(id)) continue
                    pending.add(id)
                    add(child)
                }
            }
        }
    }

    /** A null entry is a history above the size limit. Any other failure fails the summary. */
    private fun readDescendants(ids: List<String>, directory: String?, options: RequestOptions): List<List<JsonObject>?> {
        if (ids.isEmpty()) return emptyList()
        Executors.newVirtualThreadPerTaskExecutor().use { workers ->
            val reads = ids.map { id ->
                workers.submit<List<JsonObject>?> {
                    val key = historyKey(id, directory, "subagent")
                    if (limited.get(key) != null) return@submit null
                    descendantReads.acquire()
                    try {
                        messages(id, options, HISTORY_MAX_BYTES) ?: null.also { limited.remember(key) }
                    } finally { descendantReads.release() }
                }
            }
            try {
                return reads.map { it.get() }
            } catch (failure: Throwable) {
                workers.shutdownNow()
                throw (failure as? ExecutionException)?.cause ?: failure
            }
        }
    }

    /** Null when the history is too large to read. */
    private fun messages(id: String, options: RequestOptions, maxBytes: Long): List<JsonObject>? {
        val path = "/session/${encoded(id)}/message"
        return try {
            request(path, options.copy(maxResponseBytes = maxBytes, maxProjectedHistoryBytes = HISTORY_MAX_BYTES)).asArrayOrNull()
                ?.mapNotNull { it.asObjectOrNull() } ?: error("OpenCode returned invalid session history: $path")
        } catch (_: OpenCodeResponseTooLargeException) {
            logger<SessionSummaryService>().warn("Skipping oversized message history while summarizing $path")
            null
        }
    }

    private fun historyKey(id: String, directory: String?, kind: String) =
        Json.array(listOf(apiVersion(), WorkspacePaths.normalizeIdentity(directory) ?: directory, kind, id)).toString()

    private fun encoded(id: String) = URLEncoder.encode(id, Charsets.UTF_8).replace("+", "%20")

    private companion object {
        /** Attachments and file bodies are dropped while reading, so the root may be much larger than what is kept. */
        const val ROOT_MAX_BYTES = 256L * 1024 * 1024
        const val HISTORY_MAX_BYTES = 16L * 1024 * 1024
    }
}
