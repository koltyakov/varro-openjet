package varro.host

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import varro.protocol.asArrayOrNull
import varro.server.OpenCodeResponseTooLargeException
import varro.server.OpenCodeRequestException
import varro.server.RequestOptions
import java.net.URLEncoder
import java.net.http.HttpTimeoutException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/** Cursor filters are immutable. Only a numeric continuation is exposed to the webview. */
internal data class HistoryStream(
    val directory: String? = null,
    val projectID: String? = null,
    /** [directory] is another spelling that sessions were saved under, sent as it is. */
    val exactDirectory: Boolean = false,
    var size: Int = 250,
    var recent: List<String> = emptyList(),
    var done: Boolean = false,
    val buffered: ArrayDeque<JsonObject> = ArrayDeque(),
)

/** Project metadata and all pages in one user action share the same deadline and wire byte limit. */
internal class SessionHistoryBatch(
    private val backend: RestProxy.Backend,
    private val maxPages: Int,
    private val cancelled: () -> Boolean,
) {
    private val remaining = AtomicLong(16L * 1024 * 1024)
    private val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
    private var pages = 0

    fun checkCaller() {
        if (cancelled()) throw java.util.concurrent.CancellationException("Session history request cancelled")
    }

    fun request(path: String, options: RequestOptions) = try {
        backend.request("GET", path, options = options)
    } catch (failure: OpenCodeRequestException) {
        // Header timeouts are wrapped by the transport, body timeouts are thrown directly.
        throw (failure.cause as? HttpTimeoutException ?: failure)
    }

    fun options(directory: String?): RequestOptions {
        checkCaller()
        if (remaining.get() <= 0) throw HttpTimeoutException("Session history batch exhausted")
        return RequestOptions(directory = directory, unscoped = directory == null, isCancelled = cancelled,
            deadlineNanos = deadline, maxResponseBytes = minOf(remaining.get(), PAGE_BYTES),
            onResponseBytes = { remaining.addAndGet(-it.toLong()) }).also { it.checkCancelled() }
    }

    /** A pause leaves the cursor at the last fully processed page. */
    fun read(stream: HistoryStream, filter: ((String, String?) -> Boolean)? = null): JsonArray? {
        while (!stream.done && pages < maxPages) {
            checkCaller()
            if (remaining.get() <= 0 || System.nanoTime() >= deadline) return null
            val endpoint = if (stream.directory == null) "/experimental/session" else "/session"
            val cursor = stream.recent.lastOrNull()?.let { "&cursor=${URLEncoder.encode(it, Charsets.UTF_8)}" }.orEmpty()
            val path = "$endpoint?roots=true&archived=true&limit=${stream.size}$cursor"
            val options = options(stream.directory).copy(captureNextCursor = true, sessionProjectID = stream.projectID, exactDirectory = stream.exactDirectory,
                sessionDirectoriesOnly = filter == null, sessionDirectoryFilter = filter)
            pages++
            val response = try {
                request(path, options)
            } catch (failure: OpenCodeResponseTooLargeException) {
                checkCaller()
                if (options.maxResponseBytes < PAGE_BYTES) return null
                if (stream.size == 1) throw failure
                stream.size /= 2
                continue
            } catch (_: HttpTimeoutException) {
                checkCaller()
                return null
            }
            checkCaller()
            val rows = response.data.asArrayOrNull() ?: error("Malformed scope session inventory")
            require(rows.size() <= stream.size) { "Oversized scope session inventory" }
            val next = response.nextCursor
            if (next == null) stream.done = true else {
                require(next.isNotBlank() && next !in stream.recent) { "Invalid scope inventory cursor" }
                stream.recent = stream.recent.takeLast(19) + next
            }
            return rows
        }
        return null
    }

    private companion object {
        const val PAGE_BYTES = 4L * 1024 * 1024
    }
}
