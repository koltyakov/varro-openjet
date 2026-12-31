package varro.server

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.intellij.openapi.diagnostic.logger
import varro.protocol.Json
import varro.protocol.arr
import varro.protocol.asArrayOrNull
import varro.protocol.asObjectOrNull
import varro.protocol.bool
import varro.protocol.num
import varro.protocol.obj
import varro.protocol.str
import java.io.InputStream
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.net.http.HttpTimeoutException
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ThreadLocalRandom
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/** Health probe result. */
data class HealthInfo(val healthy: Boolean, val version: String? = null, val pid: Long? = null)

/** A REST response plus the pagination cursor OpenCode returns out of band. */
data class OpenCodeResponse(val data: JsonElement?, val nextCursor: String? = null)

class OpenCodeResponseTooLargeException(maxBytes: Long) :
    RuntimeException("OpenCode response exceeded the $maxBytes-byte safety limit")

/** Options mirroring upstream's `OpenCodeRequestOptions`. */
data class RequestOptions(
    val captureNextCursor: Boolean = false,
    val maxResponseBytes: Long = OpenCodeTransport.RESPONSE_MAX_BYTES,
    /** For message histories: drop attachments and file bodies while reading, and limit what is kept. */
    val maxProjectedHistoryBytes: Long? = null,
    /** With [maxProjectedHistoryBytes], keep only what usage reports count: no text, and tools only as question times. */
    val historyUsageOnly: Boolean = false,
    /** Skip directory scoping entirely (global endpoints). */
    val unscoped: Boolean = false,
    /** Override the directory this request is scoped to. */
    val directory: String? = null,
    val timeoutMs: Long? = null,
    /** Retained for existing callers; all response bodies now honor cancellation and deadlines. */
    val cancellableBody: Boolean = true,
    val isCancelled: () -> Boolean = { false },
    /** Shared by every HTTP operation in an adapter request, using a monotonic clock. */
    val deadlineNanos: Long? = null,
    /** Local database maintenance must compare and address exact native stored paths. */
    val nativePaths: Boolean = false,
    /** Send [directory] as spelled instead of resolving symlinks. Responses still use workspace paths. */
    val exactDirectory: Boolean = false,
    /** Send the exact directory this session was saved under, which decides its V2 configuration. */
    val sessionLocation: String? = null,
    val onResponseBytes: ((Int) -> Unit)? = null,
    val sessionProjectID: String? = null,
    /** Discovery must not teach the transport about sessions outside the selected scope. */
    val sessionDirectoriesOnly: Boolean = false,
    val sessionDirectoryFilter: ((String, String?) -> Boolean)? = null,
    /** Optional work that logs its own outcome. Failures are recorded at info, not warn. */
    val quietFailures: Boolean = false,
    /** Include the recorded model and tokens of completed V2 compactions in message history. */
    val keepCompactionUsage: Boolean = false,
    /** V2 calls this at the native admission POST, after session setup and before `/wait`. */
    val admitPrompt: ((post: () -> Any?) -> Any?)? = null,
    /** Final check on the thread that will actually post, after both admission barriers. */
    val beforePrompt: (() -> Unit)? = null,
) {
    fun checkCancelled() {
        if (isCancelled()) throw java.util.concurrent.CancellationException("OpenCode request cancelled")
        if (deadlineNanos != null && System.nanoTime() - deadlineNanos >= 0) {
            throw HttpTimeoutException("OpenCode request timed out")
        }
    }
}

/**
 * REST and SSE transport for the OpenCode server.
 *
 * Port of `src/extension/open-code-transport.ts`. The behaviours that matter for
 * fidelity and are preserved here:
 *
 *  - Workspace scoping differs per route. Session *writes* are scoped to the
 *    current workspace; session *reads* are intentionally unscoped because the
 *    webview already filters them and backend scoping has repeatedly regressed
 *    reload and delete flows when directory strings differ in separators or
 *    casing.
 *  - Per-route timeouts: MCP/OAuth authentication gets minutes, async prompts
 *    get a little longer than a normal call, session generation gets 180s.
 *  - The event stream reconnects with jittered exponential backoff and reports
 *    `degraded` so the UI can show a reconnecting banner while REST still works.
 *  - `Last-Event-ID` is advanced *before* the payload is parsed, so one
 *    malformed poison event is not replayed on every reconnect.
 */
class OpenCodeTransport(
    private val getUrl: () -> String,
    private val getWorkspaceCwd: () -> String?,
    private val getStatus: () -> ServerStatus,
    private val isDisposing: () -> Boolean,
    private val updateEventStreamState: (EventStreamState) -> Unit,
    private val emitEvent: (JsonElement) -> Unit,
    private val getAuthorization: () -> String? = { null },
    sessionStateDirectory: java.nio.file.Path? = null,
    private val verifyConnection: (Boolean) -> Unit = {},
    initialSavedPermissions: com.google.gson.JsonArray = com.google.gson.JsonArray(),
    persistSavedPermissions: (com.google.gson.JsonArray) -> Unit = {},
    canAliasWorkspacePaths: () -> Boolean = { true },
    private val beforeReload: () -> Unit = {},
    isWorkspaceFolder: (String) -> Boolean = { false },
    /** Reads session directories saved through a symlink from OpenCode's local database. */
    private val readSymlinkedDirectories: ((Int) -> Map<String, String>)? = null,
) {
    private val log = logger<OpenCodeTransport>()
    private val pathAliases = OpenCodePathAliases(canAliasWorkspacePaths, isWorkspaceFolder = isWorkspaceFolder)
    private class SavedRead(val apiVersion: Int, val result: CompletableFuture<Void>) {
        @Volatile var finishedAt: Long? = null
    }
    private val savedReadLock = Any()
    private var savedRead: SavedRead? = null
    @Volatile private var savedReadFailed = false
    /** The saved spelling whose location owns a background shell. */
    private val shellDirectories = ConcurrentHashMap<String, String>()
    @Volatile var apiVersion: Int = 1
        private set
    @Volatile var healthFailure: String? = null
        private set
    @Volatile internal var backgroundJudgeModel: (JsonObject?, RequestOptions) -> JsonObject? = { model, _ -> model }
    @Volatile private var localServerCandidate: Pair<String, Long>? = null
    private val v2 = OpenCodeV2Adapter(::requestLocations,
        sessionStateDirectory?.let(::OpenCodeV2SessionState) ?: OpenCodeV2SessionState(),
        BackgroundProcessJudge({ model, options -> backgroundJudgeModel(model, options) }, ::request)::classify,
        ::publishBackgroundStatus, ::sampleShell)

    internal fun setStopCheck(check: (String) -> Boolean) { v2.isStopped = check }

    private fun sampleShell(pid: Long): List<ProcessSample>? {
        val (url, candidate) = localServerCandidate ?: return null
        val uri = URI(url)
        if (url != getUrl() || uri.host !in setOf("127.0.0.1", "localhost", "[::1]") ||
            System.getProperty("os.name").startsWith("Windows")) return null
        if (ProcessIdentity().listeners(uri.port).singleOrNull() != candidate) return null
        return sampleBackgroundTree(pid, candidate)
    }

    internal val savedPermissions = OpenCodeSavedPermissions({ apiVersion }, initialSavedPermissions, persistSavedPermissions, getUrl, ::request)

    /** Publishes [known] as the session's status, or reads `/session/status` when it is not given. */
    private fun publishBackgroundStatus(sessionID: String, directory: String?, known: JsonObject?) {
        if (disposed.get() || isDisposing() || apiVersion != 2) return
        val current = known ?: request("GET", "/session/status", options = RequestOptions(directory = directory)).data.asObjectOrNull().obj(sessionID)
        val status = (current ?: Json.obj("type" to "idle")).deepCopy().apply {
            addProperty("backgroundServices", v2.backgroundServiceCount(sessionID))
        }
        if (disposed.get() || isDisposing() || apiVersion != 2) return
        val event = Json.obj("type" to "session.status", "workspaceDirectory" to directory?.let(pathAliases::fromServerDirectory),
            "properties" to Json.obj("sessionID" to sessionID, "status" to status).apply {
                // The turn's own end event still said busy, so this idle carries its server time.
                // Without it, views and notifications cannot tell this reply from an earlier one.
                if (status.str("type") == "idle") v2.executionEndedAt(sessionID)?.let { addProperty("timestamp", it) }
            })
        ServerEvents.observe(event, pendingAttentionRequests, observedSessionDirectories)
        emitEvent(event)
    }

    fun resetProtocol() {
        apiVersion = 1; localServerCandidate = null; v2.reset(); savedPermissions.reset(); shellDirectories.clear()
        synchronized(savedReadLock) { savedRead = null }
    }

    private val client: HttpClient = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(10))
        .followRedirects(HttpClient.Redirect.NEVER)
        // HTTP/1.1 is not a preference, it is required. Java's HttpClient defaults
        // to HTTP/2, which it negotiates by sending `Connection: Upgrade` on a
        // 1.1 request. OpenCode's server mishandles that on some routes: the
        // request simply never completes. `GET /model/default` times out after
        // 10s under HTTP/2 and answers in 2ms under HTTP/1.1, and under
        // concurrency the same fault surfaces as `IOException: closed` on
        // unrelated requests.
        .version(HttpClient.Version.HTTP_1_1)
        .build()

    /** SSE reads block, so the stream gets its own thread rather than the common pool. */
    private val streamExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "varro-opencode-events").apply { isDaemon = true }
    }
    private val bodyExecutor = Executors.newVirtualThreadPerTaskExecutor()

    private val requestWorkspaceDirectory = AtomicReference<String?>(getWorkspaceCwd())
    private val eventStreamDirectory = AtomicReference<String?>(null)
    private val eventStreamServerUrl = AtomicReference<String?>(null)
    private val lastEventId = AtomicReference("")
    private val eventStreamGeneration = AtomicInteger(0)
    private val eventReconnectDelayMs = AtomicLong(1_000)
    private val eventReconnectCount = AtomicInteger(0)
    private val activeStream = AtomicReference<StreamHandle?>(null)
    private val disposed = AtomicBoolean(false)

    /** Request ids currently in flight, so a restart can abort them. */
    private val inFlight = ConcurrentHashMap.newKeySet<CompletableFuture<*>>()
    private val activeRequestCount = AtomicInteger(0)
    private val lastMutationAt = AtomicLong(System.currentTimeMillis())

    fun isQuiet(): Boolean = activeRequestCount.get() == 0 && pendingAttentionRequests.isEmpty() &&
        System.currentTimeMillis() - lastMutationAt.get() >= 60_000

    internal fun isIdleForOfflineMaintenance(): Boolean = activeRequestCount.get() == 0 && pendingAttentionRequests.isEmpty()

    fun attentionCount(): Int = pendingAttentionRequests.values.toSet().size
    fun pendingAttentionSessionIDs(): Set<String> = pendingAttentionRequests.values.toSet()
    val hasGlobalSessionStatus: Boolean get() = apiVersion == 2

    /** Attention requests (permissions/questions) awaiting a reply, mapped to their session. */
    private val pendingAttentionRequests = ConcurrentHashMap<String, String>()

    /** Directory each observed session belongs to, learned from the event stream. */
    private val observedSessionDirectories = ConcurrentHashMap<String, String>()

    /** Receives the session and the [ReadOrder] taken before its request was sent. */
    var onSessionObserved: (com.google.gson.JsonObject, Long) -> Unit = { _, _ -> }
    var onRequestSucceeded: (String, String) -> Unit = { _, _ -> }

    private class StreamHandle(val generation: Int) {
        @Volatile var cancelled: Boolean = false
        @Volatile var body: InputStream? = null

        fun cancel() {
            cancelled = true
            runCatching { body?.close() }
        }
    }

    // --- REST -----------------------------------------------------------------

    fun request(
        method: String,
        path: String,
        body: JsonElement? = null,
        options: RequestOptions = RequestOptions(),
    ): OpenCodeResponse {
        val requestedDeadline = System.nanoTime() + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(
            options.timeoutMs ?: requestTimeoutMs(method.uppercase(), path))
        val bounded = options.copy(deadlineNanos = minOf(options.deadlineNanos ?: requestedDeadline, requestedDeadline))
        bounded.checkCancelled()
        val order = ReadOrder.next()
        if (method.equals("POST", true) && path.substringBefore('?') == "/global/dispose") {
            beforeReload()
            bounded.checkCancelled()
        }
        activeRequestCount.incrementAndGet()
        if (method.uppercase() !in setOf("GET", "HEAD")) lastMutationAt.set(System.currentTimeMillis())
        try {
            val approval = savedPermissions.prepare(method.uppercase(), path, body, bounded)
            val response = requestSpellings(method.uppercase(), path, body, bounded, order)
            approval?.let { savedPermissions.approved(it.rules, bounded) }
            runCatching { onRequestSucceeded(method, path) }
                .onFailure { log.warn("Request observer failed", it) }
            return response
        }
        finally { activeRequestCount.decrementAndGet() }
    }

    private fun requestDirectory(method: String, path: String, body: JsonElement?, options: RequestOptions, order: Long): OpenCodeResponse {
        if (apiVersion != 2) return performRequest(method, path, body, options, order)
        val response = v2.request(method, path, body,
            options.copy(directory = options.directory ?: if (options.unscoped) null else workspaceDirectoryForRequest(method, path)))
        if (!options.nativePaths && !options.sessionDirectoriesOnly && options.sessionDirectoryFilter == null)
            observeSessions(method, path, response.data, order)
        return response
    }

    /** Resolves [RequestOptions.sessionLocation] and lists a folder's sessions under every saved spelling. */
    private fun requestSpellings(method: String, path: String, body: JsonElement?, options: RequestOptions, order: Long): OpenCodeResponse {
        options.sessionLocation?.let { id ->
            val rest = options.copy(sessionLocation = null)
            val directory = sessionLocation(id, rest) ?: return requestDirectory(method, path, body, rest, order)
            return requestDirectory(method, path, body, rest.copy(directory = directory, exactDirectory = true), order)
        }
        // Cursors belong to one directory, so callers that page with them name each spelling.
        if (method != "GET" || path.substringBefore('?') != "/session" || options.exactDirectory || options.nativePaths ||
            options.captureNextCursor) return requestDirectory(method, path, body, options, order)
        val directory = requestedDirectory(method, path, options)
        val saved = if (directory == null || queryValue(path, "scope") == "project" || queryValue(path, "cursor") != null) emptyList()
            else savedDirectories(directory, options)
        if (saved.isEmpty()) return requestDirectory(method, path, body, options, order)
        val lists = mutableListOf(requestDirectory(method, path, body, options, order).data)
        if (apiVersion == 1) lists.add(scanV1Sessions(path, directory!!, options, order))
        else saved.mapTo(lists) { spelling ->
            requestDirectory(method, pathInDirectory(path, spelling), body,
                options.copy(directory = spelling, exactDirectory = true), order).data
        }
        // Each response holds its newest rows, so the merged page has the newest rows of all.
        val limit = queryValue(path, "limit")?.toIntOrNull()?.takeIf { it > 0 } ?: Int.MAX_VALUE
        return OpenCodeResponse(Json.array(mergeRows(lists).sortedWith(NEWEST_SESSION_FIRST).take(limit)))
    }

    /**
     * V1 resolves symlinks in every directory filter, so no filter matches a saved spelling.
     * Read the newest sessions of the whole server until enough belong to this folder.
     */
    private fun scanV1Sessions(path: String, directory: String, options: RequestOptions, order: Long): JsonElement {
        val folder = pathAliases.fromServerDirectory(pathAliases.toServerDirectory(directory)!!)
        val limit = queryValue(path, "limit")?.toIntOrNull()?.takeIf { it > 0 } ?: Int.MAX_VALUE
        val filters = path.substringAfter('?', "").split('&').filter { pair ->
            pair.isNotEmpty() && decodeQuery(pair.substringBefore('=')) !in setOf("directory", "limit", "archived")
        }
        // `/session` includes archived sessions; this route hides them unless asked.
        val target = "/experimental/session?" + (filters + listOf("archived=true", "limit=250")).joinToString("&")
        val found = mutableListOf<JsonElement>()
        val seen = HashSet<String>()
        var cursor: String? = null
        do {
            options.checkCancelled()
            val known = seen.size
            val response = performRequest("GET", target + cursor?.let { "&cursor=${encodeQuery(it)}" }.orEmpty(), null,
                options.copy(directory = null, unscoped = true, captureNextCursor = true), order)
            for (row in listRows(response.data)) {
                val session = row.asObjectOrNull()
                val id = session.str("id") ?: continue
                // V2 writes shared session headers, but V1 cannot read their transcripts.
                if (seen.add(id) && session.str("directory") == folder && session.str("version")?.startsWith("2.") != true) found.add(row)
            }
            // The cursor is a time that the next page excludes. Read that millisecond again, because
            // it can hold more sessions, unless the last page was already nothing but repeats.
            cursor = response.nextCursor?.let { next ->
                if (seen.size > known) next.toLongOrNull()?.let { (it + 1).toString() } ?: next else next
            }
        } while (cursor != null && found.size < limit)
        return Json.array(found).also { observeSessions("GET", "/session", it, order) }
    }

    /** The directory text OpenCode stores for a session, before any path mapping. */
    private fun sessionLocation(id: String, options: RequestOptions): String? {
        if (apiVersion != 2 || !pathAliases.enabled()) return null
        val response = performRequest("GET", "/api/session/${encodeQuery(id)}", null, RequestOptions(unscoped = true, nativePaths = true,
            isCancelled = options.isCancelled, deadlineNanos = options.deadlineNanos))
        return response.data.asObjectOrNull().obj("data").obj("location").str("directory")?.takeIf { it.isNotEmpty() }
            ?: error("OpenCode returned a session without a location")
    }

    /**
     * Other spellings of a directory that sessions were saved under, such as `/home/me/app` for
     * `/var/home/me/app`. Also makes responses report those sessions under the workspace spelling.
     */
    internal fun savedDirectories(directory: String, options: RequestOptions = RequestOptions()): List<String> {
        if (!pathAliases.enabled()) return emptyList()
        readSymlinkedDirectories?.let { read ->
            val current = synchronized(savedReadLock) {
                savedRead?.takeIf { it.apiVersion == apiVersion && it.finishedAt.let { at ->
                    at == null || System.nanoTime() - at < SAVED_DIRECTORIES_CACHE_NANOS } }
                    ?: apiVersion.let { version ->
                        SavedRead(version, CompletableFuture.runAsync({ readSavedDirectories(read, version) }, bodyExecutor)).also { entry ->
                            entry.result.whenComplete { _, _ -> entry.finishedAt = System.nanoTime() }
                            savedRead = entry
                        }
                    }
            }
            while (!current.result.isDone) {
                options.checkCancelled()
                if (disposed.get()) throw java.util.concurrent.CancellationException("OpenCode transport disposed")
                try { current.result.get(100, java.util.concurrent.TimeUnit.MILLISECONDS) }
                catch (_: java.util.concurrent.TimeoutException) { /* Recheck cancellation and the deadline. */ }
            }
        }
        return pathAliases.savedDirectories(directory)
    }

    private fun readSavedDirectories(read: (Int) -> Map<String, String>, version: Int) {
        try {
            val startedAt = pathAliases.loadedReads
            pathAliases.replaceSavedDirectories(read(version), startedAt)
            savedReadFailed = false
        } catch (failure: Exception) {
            // Keep the spellings already found. A database that never opens is reported once.
            if (!savedReadFailed) log.warn("Could not look up symlinked session folders: ${failure.message}")
            savedReadFailed = true
        }
    }

    /**
     * Resolves the locations V2 has loaded, so sessions saved under another spelling are matched
     * to their workspace even when the database lookup is stale or failed.
     */
    internal fun learnLoadedDirectories(options: RequestOptions = RequestOptions()): List<String> {
        if (apiVersion != 2 || !pathAliases.enabled()) return emptyList()
        val response = performRequest("GET", LOADED_LOCATIONS_PATH, null, RequestOptions(unscoped = true,
            isCancelled = options.isCancelled, deadlineNanos = options.deadlineNanos))
        val loaded = listRows(response.data).map { location ->
            location.asObjectOrNull().str("directory")?.takeIf { it.isNotEmpty() }
                ?: error("OpenCode returned an invalid loaded location list")
        }
        val resolved = RealPaths.resolve(loaded, options::checkCancelled)
        pathAliases.replaceLoadedDirectories(loaded.associateWith { resolved[it] })
        return loaded
    }

    /**
     * Other spellings of a directory that V2 has loaded. Pending requests and shells live in
     * memory, so an unloaded spelling has none, and asking would start its plugins and MCP servers.
     */
    private fun loadedSpellings(directory: String, options: RequestOptions): List<String> {
        val loaded = learnLoadedDirectories(options)
        val spellings = pathAliases.savedDirectories(directory).toSet()
        return loaded.filter { it in spellings }.distinct()
    }

    private fun readSavedShells(directory: String, options: RequestOptions): List<JsonElement> =
        loadedSpellings(directory, options).flatMap { spelling ->
            val response = performRequest("GET", "/api/shell?location%5Bdirectory%5D=${encodeQuery(spelling)}", null,
                RequestOptions(directory = spelling, exactDirectory = true, isCancelled = options.isCancelled, deadlineNanos = options.deadlineNanos))
            listRows(response.data).onEach { row -> row.asObjectOrNull().str("id")?.let { shellDirectories[it] = spelling } }
        }

    /** V2 keeps pending requests and shells in memory, separately for each directory spelling. */
    private fun requestLocations(method: String, path: String, body: JsonElement?, options: RequestOptions): OpenCodeResponse {
        fun direct() = performRequest(method, path, body, options)
        val route = path.substringBefore('?')
        val pending = method == "GET" && route in PENDING_REQUEST_PATHS
        val shell = SHELL_ROUTE.find(route)
        if (apiVersion != 2 || options.exactDirectory || options.nativePaths || !pending && shell == null || !pathAliases.enabled()) return direct()
        val directory = requestedDirectory(method, path, options) ?: return direct()
        fun send(spelling: String) = performRequest(method, pathInDirectory(path, spelling), body,
            options.copy(directory = spelling, exactDirectory = true))
        if (shell == null) {
            val response = direct()
            val others = loadedSpellings(directory, options).map { send(it).data }
            return if (others.isEmpty()) response else withRows(response, others)
        }
        val id = shell.groupValues[1].takeIf { it.isNotEmpty() }?.let(::decodeQuery)
        // Shells belong to saved sessions, so the database is enough to rule out other spellings.
        // Pending requests must not depend on it: an omission reads as a resolved prompt.
        if ((id == null || !shellDirectories.containsKey(id)) && savedDirectories(directory, options).isEmpty()) return direct()
        if (id != null) {
            if (!shellDirectories.containsKey(id)) readSavedShells(directory, options)
            val owner = shellDirectories[id] ?: return direct()
            return send(owner).also { if (method == "DELETE") shellDirectories.remove(id) }
        }
        if (method != "GET") return direct()
        val response = direct()
        val saved = readSavedShells(directory, options)
        return if (saved.isEmpty()) response else withRows(response, listOf(Json.array(saved)))
    }

    private fun withRows(response: OpenCodeResponse, others: List<JsonElement?>): OpenCodeResponse {
        val merged = Json.array(mergeRows(listOf(response.data) + others))
        val record = response.data.asObjectOrNull() ?: return response.copy(data = merged)
        return response.copy(data = JsonObject().apply { record.entrySet().forEach { add(it.key, it.value) }; add("data", merged) })
    }

    private fun requestedDirectory(method: String, path: String, options: RequestOptions): String? =
        queryValue(path, "location[directory]") ?: queryValue(path, "directory")
            ?: if (options.unscoped) null else options.directory ?: workspaceDirectoryForRequest(method, path)

    private fun performRequest(method: String, path: String, body: JsonElement?, options: RequestOptions, order: Long = ReadOrder.next()): OpenCodeResponse {
        val timeoutMs = if (method == "POST" && SESSION_GENERATE_ROUTE.matches(path.substringBefore('?')))
            minOf(options.timeoutMs ?: SESSION_GENERATE_TIMEOUT_MS, SESSION_GENERATE_TIMEOUT_MS)
        else options.timeoutMs ?: requestTimeoutMs(method, path)
        val requestedDeadline = System.nanoTime() + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(
            timeoutMs)
        val deadline = minOf(options.deadlineNanos ?: requestedDeadline, requestedDeadline)
        fun checkActive() {
            if (disposed.get() || isDisposing()) throw java.util.concurrent.CancellationException("OpenCode transport disposed")
            options.checkCancelled()
            if (System.nanoTime() - deadline >= 0) throw HttpTimeoutException("OpenCode request timed out")
        }
        checkActive()
        verifyConnection(false)
        checkActive()
        val directory = if (options.unscoped) {
            null
        } else {
            options.directory ?: workspaceDirectoryForRequest(method, path)
        }
        val asSpelled = options.nativePaths || options.exactDirectory
        val scoped = OpenCodeRequestScope.scope(getUrl(), if (asSpelled) path else pathAliases.toServerRequestPath(path),
            if (asSpelled) directory else pathAliases.toServerDirectory(directory), legacyDirectoryDecoding = apiVersion == 1)

        val normalizedMethod = method.uppercase()
        val builder = HttpRequest.newBuilder(URI.create(scoped.url))
            .timeout(Duration.ofMillis(timeoutMs))
        getAuthorization()?.let { builder.header("Authorization", it) }

        OpenCodeRequestScope.directoryHeaders(scoped.directory).forEach(builder::header)

        val publisher = if (body != null && normalizedMethod != "GET" && normalizedMethod != "HEAD") {
            builder.header("Content-Type", "application/json")
            HttpRequest.BodyPublishers.ofString(Json.stringify(if (options.nativePaths) body else pathAliases.toServer(body)))
        } else {
            HttpRequest.BodyPublishers.noBody()
        }
        builder.method(normalizedMethod, publisher)

        val request = builder.build()
        // Connection verification and encoding attachments can outlive the original claim.
        if (options.beforePrompt != null) {
            options.beforePrompt.invoke()
            checkActive()
        }
        val future = client.sendAsync(request, HttpResponse.BodyHandlers.ofInputStream())
        inFlight.add(future)
        val response = try {
            var received: HttpResponse<InputStream>? = null
            while (received == null) {
                checkActive()
                try { received = future.get(100, java.util.concurrent.TimeUnit.MILLISECONDS) }
                catch (_: java.util.concurrent.TimeoutException) { /* Check cancellation while waiting for headers. */ }
            }
            received
        } catch (failure: Exception) {
            // Headers may have arrived just as cancellation won. A completed future cannot
            // be cancelled, but its streaming body still needs to be closed.
            future.whenComplete { received, _ -> runCatching { received?.body()?.close() } }
            future.cancel(true)
            if (failure is java.util.concurrent.CancellationException) throw failure
            val cause = failure.cause ?: failure
            val message = "OpenCode request failed: $normalizedMethod ${diagnosticRoute(path)}: ${cause.message}"
            if (options.quietFailures) log.info(message) else log.warn(message)
            if (cause is HttpTimeoutException) {
                throw OpenCodeRequestException("OpenCode request timed out: $normalizedMethod $path", cause)
            }
            throw OpenCodeRequestException(cause.message ?: "OpenCode request failed", cause)
        } finally {
            inFlight.remove(future)
        }

        val text = response.body().use { stream ->
            run {
                val read = CompletableFuture.supplyAsync({
                    if (options.maxProjectedHistoryBytes == null || response.statusCode() !in 200..299)
                        readBounded(stream, options.maxResponseBytes, options.onResponseBytes)
                    else HistoryProjection.read(BoundedStream(stream, options.maxResponseBytes, options.onResponseBytes),
                        options.maxProjectedHistoryBytes, options.historyUsageOnly)
                }, bodyExecutor)
                inFlight.add(read)
                try {
                    var text: String? = null
                    while (text == null) {
                        checkActive()
                        try { text = read.get(100, java.util.concurrent.TimeUnit.MILLISECONDS) }
                        catch (_: java.util.concurrent.TimeoutException) { /* Recheck the caller's deadline. */ }
                    }
                    text
                } catch (failure: java.util.concurrent.ExecutionException) {
                    throw failure.cause ?: failure
                } finally {
                    inFlight.remove(read)
                    read.cancel(true)
                }
            }
        }
        checkActive()
        // Loaded locations are keyed by OpenCode's spelling; merging two would hide one.
        val rawPaths = options.nativePaths || path.substringBefore('?') == LOADED_LOCATIONS_PATH
        // A finished event log, such as a session's usage log, is text that the caller parses.
        val isEventLog = response.statusCode() in 200..299 &&
            response.headers().firstValue("content-type").orElse("").startsWith("text/event-stream")
        val data = if (isEventLog) com.google.gson.JsonPrimitive(text)
            else Json.parseOrNull(text).let { if (rawPaths) it else pathAliases.fromServer(it) }

        if (response.statusCode() !in 200..299) {
            throw OpenCodeRequestException(
                "${response.statusCode()} ${errorMessage(data, response.statusCode().toString())}",
            )
        }

        // OpenCode serves its own web UI, so an unknown API path returns the HTML
        // shell with a 200 rather than a 404. Treating that as an error is what
        // lets callers distinguish "this server has no such endpoint" from "the
        // endpoint answered null" — upstream's optional endpoints are written
        // against exactly that distinction.
        if (data == null && text.isNotBlank()) {
            throw OpenCodeRequestException(
                "OpenCode returned a non-JSON response for $normalizedMethod ${diagnosticRoute(path)}; " +
                    "this build likely does not implement that endpoint",
            )
        }

        val cursor = if (options.captureNextCursor) {
            response.headers().firstValue("x-next-cursor").orElse(null)?.trim()?.takeIf { it.isNotEmpty() }
        } else {
            null
        }
        val pathname = path.substringBefore('?')
        if (!options.nativePaths && !options.sessionDirectoriesOnly && options.sessionDirectoryFilter == null &&
            (pathname == "/session" || SESSION_BY_ID_ROUTE.matches(pathname) ||
            (normalizedMethod == "POST" && pathname.matches(Regex("/session/[^/]+/fork"))))) {
            val sessions = if (data?.isJsonArray == true) data.asJsonArray.toList() else listOfNotNull(data)
            sessions.forEach { value -> value.asObjectOrNull()?.let { session ->
                val id = session.str("id")
                if (id != null) {
                    session.str("directory")?.let { observedSessionDirectories[id] = it }
                    onSessionObserved(session, order)
                }
            } }
        }
        return OpenCodeResponse(data, cursor)
    }

    /**
     * Per-route timeouts. MCP and provider OAuth callbacks wait on a human in a
     * browser, so they get minutes rather than the default 30 seconds.
     */
    internal fun requestTimeoutMs(method: String, path: String): Long {
        val pathname = path.substringBefore('?')
        if (method == "POST" &&
            (MCP_AUTH_ROUTE.matches(pathname) || PROVIDER_OAUTH_ROUTE.matches(pathname))
        ) {
            return MCP_AUTH_TIMEOUT_MS
        }
        if (method == "POST" && ASYNC_SESSION_ROUTE.matches(pathname)) return ASYNC_REQUEST_TIMEOUT_MS
        if (method == "POST" && SESSION_GENERATE_ROUTE.matches(pathname)) return SESSION_GENERATE_TIMEOUT_MS
        return REQUEST_TIMEOUT_MS
    }

    /**
     * Decides which workspace a request is scoped to.
     *
     * Scoping stays on writes that create or continue work in the current
     * workspace. Session reads are intentionally unscoped: the webview already
     * filters them by workspace, and re-adding backend scoping has repeatedly
     * regressed reload and delete flows when directory strings differ in
     * separators, casing, or other formatting.
     */
    private fun workspaceDirectoryForRequest(method: String, path: String): String? {
        val normalizedMethod = method.uppercase()
        val pathname = path.substringBefore('?')
        val current = requestWorkspaceDirectory.get()

        if (normalizedMethod == "POST" && pathname == "/session") return current
        if (normalizedMethod == "POST" && PROMPT_ASYNC_ROUTE.matches(pathname)) return current
        if (pathname == "/session") return current
        if (normalizedMethod == "GET" &&
            (SESSION_BY_ID_ROUTE.matches(pathname) || SESSION_MESSAGES_ROUTE.matches(pathname))
        ) {
            return current
        }
        if (pathname == "/session/status" || pathname.startsWith("/session/")) return null
        return current
    }

    fun readHealthInfo(): HealthInfo = readHealthInfo(HEALTH_TIMEOUT_MS * 3) { false }

    /** Finds out whether OpenCode answers, without showing a password to a server nobody approved. */
    internal fun readAnonymousHealthInfo(): HealthInfo = probeHealth(HEALTH_TIMEOUT_MS * 3, authorize = false) { false }

    internal fun readHealthInfo(timeoutMs: Long, isCancelled: () -> Boolean): HealthInfo = probeHealth(timeoutMs, authorize = true, isCancelled)

    private fun probeHealth(timeoutMs: Long, authorize: Boolean, isCancelled: () -> Boolean): HealthInfo {
        val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        fun checkCurrent() {
            if (isCancelled() || disposed.get()) throw java.util.concurrent.CancellationException("OpenCode health probe cancelled")
        }
        fun <T> await(future: CompletableFuture<T>): T {
            inFlight.add(future)
            try {
                while (true) {
                    checkCurrent()
                    val remaining = deadline - System.nanoTime()
                    if (remaining <= 0) throw HttpTimeoutException("OpenCode health probe timed out")
                    try { return future.get(minOf(remaining, java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(100)), java.util.concurrent.TimeUnit.NANOSECONDS) }
                    catch (_: java.util.concurrent.TimeoutException) { /* Recheck cancellation and the shared deadline. */ }
                }
            } finally {
                inFlight.remove(future)
                future.cancel(true)
            }
        }
        var failure: String? = null
        val url = getUrl()
        for (path in listOf("/api/info", "/api/status", HEALTH_PATH)) {
            checkCurrent()
            val remaining = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())
            if (remaining <= 0) break
            val health = runCatching {
                val builder = HttpRequest.newBuilder(URI.create("$url$path")).timeout(Duration.ofMillis(minOf(HEALTH_TIMEOUT_MS, remaining))).GET()
                if (authorize) getAuthorization()?.let { builder.header("Authorization", it) }
                val response = await(client.sendAsync(builder.build(), HttpResponse.BodyHandlers.ofInputStream()))
                val text = response.body().use { body ->
                    if (response.statusCode() !in 200..299) {
                        if (response.statusCode() in setOf(401, 403)) failure = "OpenCode rejected authentication. Check the registered service credentials or OPENCODE_SERVER_PASSWORD."
                        return@runCatching null
                    }
                    await(CompletableFuture.supplyAsync { readBounded(body, 65536) })
                }
                val record = Json.parseOrNull(text).asObjectOrNull() ?: return@runCatching null
                val version = record.str("version") ?: return@runCatching null
                val processId = record.get("pid")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }?.let {
                    runCatching { it.asBigDecimal.longValueExact() }.getOrNull()?.takeIf { pid -> pid in 1..9_007_199_254_740_991L }
                }
                if (path == HEALTH_PATH) {
                    if (record.bool("healthy") != true || !version.startsWith("1.")) return@runCatching null
                    apiVersion = 1
                } else {
                    if (!version.startsWith("2.") || processId == null) return@runCatching null
                    apiVersion = 2
                }
                HealthInfo(true, version, processId)
            }.getOrElse {
                if (it is java.util.concurrent.CancellationException) throw it
                if (it is InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw java.util.concurrent.CancellationException("OpenCode health probe interrupted")
                }
                null
            }
            if (health != null) {
                localServerCandidate = health.pid?.takeIf { apiVersion == 2 }?.let { url to it }
                v2.setServerVersion(if (apiVersion == 2) health.version else null)
                healthFailure = null
                return health
            }
            // Never bypass explicit credential rejection with another health route.
            if (failure != null) break
        }
        localServerCandidate = null
        healthFailure = failure
        return HealthInfo(false)
    }

    private fun observeSessions(method: String, path: String, data: JsonElement?, order: Long) {
        val route = path.substringBefore('?')
        if (route != "/session" && !SESSION_BY_ID_ROUTE.matches(route) && !(method == "POST" && route.endsWith("/fork"))) return
        val sessions = if (data?.isJsonArray == true) data.asJsonArray.toList() else listOfNotNull(data)
        sessions.forEach { value -> value.asObjectOrNull()?.let { session -> session.str("id")?.let { id ->
            session.str("directory")?.let { observedSessionDirectories[id] = it }
            onSessionObserved(session, order)
        } } }
    }

    fun checkHealth(): Boolean = readHealthInfo().healthy

    // --- Event stream ---------------------------------------------------------

    /**
     * Opens the global SSE stream. The stream is global rather than per-workspace
     * because it survives per-workspace instance disposal; each envelope carries
     * its own directory so events can still be routed to the owning workspace.
     */
    fun startEventStream(
        directory: String? = requestWorkspaceDirectory.get(),
        promoteDirectoryImmediately: Boolean = true,
    ) {
        if (disposed.get()) return

        val serverUrl = getUrl()
        if (eventStreamServerUrl.getAndSet(serverUrl) != serverUrl) lastEventId.set("")
        resetEventStream()
        eventStreamDirectory.set(directory)
        pathAliases.toServerDirectory(directory)
        if (promoteDirectoryImmediately) requestWorkspaceDirectory.set(directory)

        val handle = StreamHandle(eventStreamGeneration.incrementAndGet())
        activeStream.set(handle)
        streamExecutor.execute { runEventStream(handle, serverUrl) }
    }

    private fun runEventStream(handle: StreamHandle, serverUrl: String) {
        var shouldReconnect = false
        var continuityEstablished = false
        val connectedAt: Long

        try {
            verifyConnection(true)
            if (!isCurrent(handle) || getUrl() != serverUrl) return
            val scoped = OpenCodeRequestScope.scope(serverUrl, if (apiVersion == 2) "/api/event" else EVENT_STREAM_PATH, null)
            val builder = HttpRequest.newBuilder(URI.create(scoped.url))
                .header("Accept", "text/event-stream")
                // No read timeout: an idle SSE connection is normal, and OpenCode V2
                // sends no periodic heartbeat to distinguish idleness from a stall.
                // A half-open connection is recovered by restart or rescope.
                .timeout(Duration.ofMillis(EVENT_CONNECT_TIMEOUT_MS))
                .GET()
            OpenCodeRequestScope.directoryHeaders(scoped.directory).forEach(builder::header)
            getAuthorization()?.let { builder.header("Authorization", it) }
            lastEventId.get().takeIf { it.isNotEmpty() }?.let { builder.header("Last-Event-ID", it) }

            val response = client.send(builder.build(), HttpResponse.BodyHandlers.ofInputStream())
            // Publish the body before the currency check: a cancel() between the two
            // either sees it and closes it, or is seen by the check. Otherwise the
            // read below could block this single stream thread on an orphaned socket.
            handle.body = response.body()
            if (!isCurrent(handle)) {
                runCatching { response.body().close() }
                return
            }
            if (response.statusCode() !in 200..299) {
                response.body().close()
                throw OpenCodeRequestException("Failed to open event stream: ${response.statusCode()}")
            }
            if (!response.headers().firstValue("content-type").orElse("").startsWith("text/event-stream")) {
                response.body().close()
                throw OpenCodeRequestException("OpenCode returned a non-SSE event stream")
            }

            continuityEstablished = true
            connectedAt = System.currentTimeMillis()
            updateEventStreamState(EventStreamState.HEALTHY)

            var backoffReset = false
            val reader = response.body().bufferedReader()
            val chunk = StringBuilder()
            while (true) {
                val line = reader.readLine()
                if (!isCurrent(handle)) return
                if (line == null) {
                    // SSE dispatches only records terminated by a blank line.
                    // Dropping an unterminated tail is safer than acknowledging a
                    // partially received id.
                    log.info("OpenCode event stream closed; reconnecting")
                    shouldReconnect = true
                    break
                }

                if (!backoffReset && System.currentTimeMillis() - connectedAt >= EVENT_STABILITY_WINDOW_MS) {
                    eventReconnectDelayMs.set(1_000)
                    eventReconnectCount.set(0)
                    backoffReset = true
                }

                if (line.isEmpty()) {
                    if (chunk.isNotEmpty()) {
                        processSseChunk(chunk.toString(), handle)
                        chunk.setLength(0)
                    }
                    continue
                }

                if (chunk.length > EVENT_MAX_BUFFER_CHARS) {
                    log.warn("OpenCode event stream record exceeded safety limit; reconnecting")
                    shouldReconnect = true
                    break
                }
                chunk.append(line).append('\n')
            }
        } catch (failure: Exception) {
            if (handle.cancelled) return
            log.warn("OpenCode event stream error: ${failure.message}")
            shouldReconnect = true
        } finally {
            runCatching { handle.body?.close() }
        }

        if (!shouldReconnect || !isCurrent(handle)) return
        if (getStatus() !is ServerStatus.Running || isDisposing()) return

        // A stream that connected and then dropped may have missed replies, so
        // the attention cache is cleared rather than left to go stale.
        if (continuityEstablished) pendingAttentionRequests.clear()
        updateEventStreamState(EventStreamState.DEGRADED)

        val attempt = eventReconnectCount.incrementAndGet()
        if (attempt == EVENT_RECONNECT_WARNING_THRESHOLD) {
            log.warn(
                "OpenCode event stream reconnect attempts reached $EVENT_RECONNECT_WARNING_THRESHOLD; " +
                    "continuing background retries while keeping REST requests available",
            )
        }

        val delay = nextReconnectDelay()
        streamExecutor.execute {
            Thread.sleep(delay)
            if (isDisposing() || getStatus() !is ServerStatus.Running) return@execute
            if (!isCurrent(handle)) return@execute
            startEventStream(eventStreamDirectory.get(), promoteDirectoryImmediately = false)
        }
    }

    /**
     * Parses one SSE record. Only `id:` and `data:` matter; OpenCode does not use
     * named events on this stream.
     */
    private fun processSseChunk(chunk: String, handle: StreamHandle) {
        var data = StringBuilder()
        var eventId: String? = null

        for (line in chunk.split('\n')) {
            when {
                line == "id" -> eventId = ""
                line.startsWith("id:") -> {
                    val value = line.substring(3).removePrefix(" ")
                    if (!value.contains(' ')) {
                        eventId = if (value.length <= MAX_SERVER_EVENT_ID_LENGTH) value else ""
                    }
                }
                line.startsWith("data:") -> {
                    val value = line.substring(5).trimStart()
                    if (data.isEmpty()) data = StringBuilder(value) else data.append('\n').append(value)
                }
            }
        }

        if (data.isEmpty()) return
        if (!isCurrent(handle)) return

        // Advance before parsing so a malformed poison event is not replayed on
        // every reconnect.
        eventId?.let { lastEventId.set(it) }

        if (data.length > EVENT_MAX_PAYLOAD_CHARS) {
            log.warn("Ignoring oversized event stream payload (${data.length} chars)")
            return
        }

        val parsed = runCatching { pathAliases.fromServer(Json.parse(data.toString()))!! }.getOrElse {
            log.warn("Ignoring malformed event stream payload: ${it.message}")
            return
        }

        val events = if (apiVersion == 2) parsed.asObjectOrNull()?.let(v2::events).orEmpty() else listOf(parsed)
        for (event in events) {
        if (apiVersion == 1 && isRulePlaceholder(event)) continue
        runCatching { ServerEvents.observe(event, pendingAttentionRequests, observedSessionDirectories) }
            .onFailure { log.warn("Event observation threw: ${it.message}") }
        runCatching { emitEvent(event) }
            .onFailure { log.warn("Event listener threw: ${it.message}") }
        }
    }

    /** The message that replaces a V1 session's rules is deleted again and must never reach a view. */
    private fun isRulePlaceholder(event: JsonElement): Boolean = ServerEvents.parse(event)?.let {
        it.type == "message.updated" && varro.host.V1SessionRules.isPlaceholderMessage(it.properties.obj("info"))
    } == true

    fun stopEventStream() {
        resetEventStream()
        eventStreamServerUrl.set(null)
        lastEventId.set("")
    }

    private fun resetEventStream() {
        eventStreamGeneration.incrementAndGet()
        activeStream.getAndSet(null)?.cancel()
    }

    private fun isCurrent(handle: StreamHandle): Boolean =
        !handle.cancelled && activeStream.get() === handle

    /** Exponential backoff with +/-20% jitter, so reconnects do not synchronize. */
    private fun nextReconnectDelay(): Long {
        val delay = eventReconnectDelayMs.get()
        eventReconnectDelayMs.set(minOf(delay * 2, MAX_EVENT_RECONNECT_DELAY_MS))
        val min = (delay * 0.8).toLong()
        val max = minOf((delay * 1.2).toLong(), MAX_EVENT_RECONNECT_DELAY_MS)
        return if (max <= min) min else ThreadLocalRandom.current().nextLong(min, max + 1)
    }

    // --- Scope and lifecycle --------------------------------------------------

    /** Repoints both REST scoping and the event stream at another workspace root. */
    fun rescope(directory: String?): Boolean {
        if (requestWorkspaceDirectory.get() == directory && eventStreamDirectory.get() == directory) {
            return false
        }
        requestWorkspaceDirectory.set(directory)
        eventStreamDirectory.set(directory)
        pathAliases.toServerDirectory(directory)
        return true
    }

    fun workspaceDirectory(): String? = requestWorkspaceDirectory.get()

    internal fun storedDirectory(directory: String) = pathAliases.toServerDirectory(directory)!!
    internal fun workspaceDirectory(directory: String) = pathAliases.fromServerDirectory(directory)

    fun clearPendingAttentionRequests() = pendingAttentionRequests.clear()

    fun hasPendingAttentionRequests(): Boolean = pendingAttentionRequests.isNotEmpty()

    fun pendingAttentionSessionIds(): List<String> = pendingAttentionRequests.values.distinct()

    fun isPendingAttentionRequest(requestId: String): Boolean = pendingAttentionRequests.containsKey(requestId)

    fun pendingAttentionSessionId(requestId: String): String? = pendingAttentionRequests[requestId]

    fun pendingAttentionDirectory(requestId: String): String? =
        pendingAttentionRequests[requestId]?.let(::observedSessionDirectory)

    // Mapped on read, because a session can be observed before its saved spelling is known.
    fun observedSessionDirectories(): Map<String, String> = observedSessionDirectories.mapValues { pathAliases.fromServerDirectory(it.value) }

    /** One session's observed directory, without copying the whole map. */
    fun observedSessionDirectory(sessionId: String): String? = observedSessionDirectories[sessionId]?.let(pathAliases::fromServerDirectory)

    fun abortRequests() {
        inFlight.forEach { it.cancel(true) }
        inFlight.clear()
    }

    fun dispose() {
        if (!disposed.compareAndSet(false, true)) return
        v2.reset()
        stopEventStream()
        abortRequests()
        streamExecutor.shutdownNow()
        bodyExecutor.shutdownNow()
    }

    private fun readBounded(stream: InputStream, maxBytes: Long, onBytes: ((Int) -> Unit)? = null): String {
        val out = java.io.ByteArrayOutputStream()
        BoundedStream(stream, maxBytes, onBytes).copyTo(out, 16 * 1024)
        return out.toString(Charsets.UTF_8)
    }

    private class BoundedStream(stream: InputStream, private val maxBytes: Long, private val onBytes: ((Int) -> Unit)?) : java.io.FilterInputStream(stream) {
        private var total = 0L
        override fun read(): Int = super.read().also { if (it >= 0) received(1) }
        override fun read(bytes: ByteArray, offset: Int, length: Int): Int = super.read(bytes, offset, length).also { if (it >= 0) received(it) }
        private fun received(count: Int) {
            onBytes?.invoke(count)
            total += count
            if (total > maxBytes) throw OpenCodeResponseTooLargeException(maxBytes)
        }
    }

    private fun errorMessage(data: JsonElement?, fallback: String): String {
        val record = data.asObjectOrNull()
        record.str("message")?.let { return it }
        record.str("detail")?.let { return it }
        record.str("error")?.let { return it }
        val nested = record?.get("data").asObjectOrNull()
        nested.str("message")?.let { return it }
        nested.str("detail")?.let { return it }
        return fallback
    }

    /** Strips query strings from log output so paths never carry workspace data. */
    private fun diagnosticRoute(path: String): String = path.substringBefore('?')

    companion object {
        const val HEALTH_PATH = "/global/health"
        const val EVENT_STREAM_PATH = "/global/event"

        const val RESPONSE_MAX_BYTES = 16L * 1024 * 1024
        const val MAX_SERVER_EVENT_ID_LENGTH = 512

        private val SAVED_DIRECTORIES_CACHE_NANOS = java.util.concurrent.TimeUnit.SECONDS.toNanos(30)
        // V2 keeps these in memory, separately for each directory spelling. V1 resolves symlinks first.
        private val PENDING_REQUEST_PATHS = setOf("/api/permission/request", "/api/form")
        private val SHELL_ROUTE = Regex("^/api/shell(?:/([^/]+)|$)")
        private const val LOADED_LOCATIONS_PATH = "/api/debug/location"

        /** OpenCode's own order: newest first, then the highest ID. */
        private val NEWEST_SESSION_FIRST = compareByDescending<JsonElement> { row ->
            row.asObjectOrNull().obj("time").let { it.num("updated") ?: it.num("created") } ?: 0.0
        }.thenByDescending { it.asObjectOrNull().str("id").orEmpty() }

        private fun listRows(value: JsonElement?): List<JsonElement> =
            (value.asArrayOrNull() ?: value.asObjectOrNull().arr("data"))?.toList() ?: error("Malformed OpenCode list response")

        /** Joins lists read from several spellings of one directory; the first copy of an ID wins. */
        private fun mergeRows(responses: List<JsonElement?>): List<JsonElement> {
            val seen = HashSet<JsonElement>()
            return responses.flatMap(::listRows).filter { row -> row.asObjectOrNull()?.get("id")?.let(seen::add) ?: true }
        }

        private fun decodeQuery(value: String): String = java.net.URLDecoder.decode(value.replace("+", "%20"), Charsets.UTF_8)
        private fun encodeQuery(value: String): String = java.net.URLEncoder.encode(value, Charsets.UTF_8).replace("+", "%20")

        private fun queryValue(path: String, key: String): String? = path.substringAfter('?', "").split('&')
            .firstOrNull { it.isNotEmpty() && decodeQuery(it.substringBefore('=')) == key }?.let { decodeQuery(it.substringAfter('=', "")) }

        private fun pathInDirectory(path: String, directory: String): String {
            if ('?' !in path) return path
            return path.substringBefore('?') + "?" + path.substringAfter('?').split('&').joinToString("&") { pair ->
                val key = pair.substringBefore('=')
                if (decodeQuery(key) in setOf("directory", "location[directory]")) "$key=${encodeQuery(directory)}" else pair
            }
        }

        private const val HEALTH_TIMEOUT_MS = 2_000L
        private const val REQUEST_TIMEOUT_MS = 30_000L
        private const val SESSION_GENERATE_TIMEOUT_MS = 180_000L
        private val SESSION_GENERATE_ROUTE = Regex("^/api/session/[^/]+/generate$")
        private const val ASYNC_REQUEST_TIMEOUT_MS = 35_000L
        private const val MCP_AUTH_TIMEOUT_MS = 5 * 60_000L + 10_000L
        private const val EVENT_CONNECT_TIMEOUT_MS = 10_000L
        private const val EVENT_STABILITY_WINDOW_MS = 15_000L
        private const val EVENT_MAX_BUFFER_CHARS = 8_000_000
        private const val EVENT_MAX_PAYLOAD_CHARS = 8_000_000
        private const val EVENT_RECONNECT_WARNING_THRESHOLD = 10
        private const val MAX_EVENT_RECONNECT_DELAY_MS = 30_000L

        private val MCP_AUTH_ROUTE = Regex("""^/mcp/[^/]+/auth/authenticate$""")
        private val PROVIDER_OAUTH_ROUTE = Regex("""^/provider/[^/]+/oauth/callback$""")
        private val ASYNC_SESSION_ROUTE = Regex("""^/session/[^/]+/(?:prompt_async|summarize)$""")
        private val PROMPT_ASYNC_ROUTE = Regex("""^/session/[^/]+/prompt_async$""")
        private val SESSION_BY_ID_ROUTE = Regex("""^/session/[^/]+$""")
        private val SESSION_MESSAGES_ROUTE = Regex("""^/session/[^/]+/message$""")
    }
}

class OpenCodeRequestException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)
