package varro.host

import com.google.gson.JsonObject
import varro.protocol.*
import varro.server.WorkspacePaths
import varro.store.VarroStore
import java.net.http.HttpTimeoutException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock

/** Per-view discovery and wildcard searches. Discovery never adds sessions to the routing catalog. */
internal class SessionHistory(
    private val backend: RestProxy.Backend,
    private val roots: () -> List<String>,
    private val store: VarroStore,
    private val locations: SessionLocations,
    private val catalog: SessionCatalog?,
    private val transfers: SessionTransfers?,
    private val recycled: () -> Set<String>,
    private val observe: (JsonObject) -> Unit,
) {
    private data class Context(val generation: Int, val url: String, val roots: List<String>, val scope: String)
    private fun context() = Context(backend.requestGeneration(), backend.url(), roots(), store.sessionHistoryScope)
    private data class Inventory(
        val options: JsonObject,
        val stream: HistoryStream? = null,
        val directories: Map<String, Set<String>>? = null,
        val expires: Long = System.nanoTime() + TimeUnit.SECONDS.toNanos(30),
    )
    private data class Search(val token: Int, val project: String?, val streams: List<HistoryStream>?)
    private class State {
        val lock = ReentrantLock()
        @Volatile var project: String? = null
        @Volatile var inventory: Inventory? = null
        @Volatile var revision = 0L
        @Volatile var active: Any? = null
        var search: Search? = null
    }
    private val states = ConcurrentHashMap<String, State>()
    private var connection: Context? = null
    private var token = 0

    @Synchronized private fun state(key: Context, root: String): State {
        require(root in key.roots) { "Workspace folder is not open" }
        if (key != connection) {
            clear(connection?.copy(scope = key.scope) == key)
            connection = key
        }
        return states.computeIfAbsent(root) { State() }
    }

    @Synchronized fun clear(scopeChanged: Boolean = false) {
        if (scopeChanged) {
            states.replaceAll { _, previous ->
                State().apply {
                    project = previous.project
                    inventory = previous.inventory
                }
            }
        } else {
            states.clear()
            locations.invalidateWorktrees()
        }
    }

    @Synchronized fun created(directory: String, project: String?): Boolean {
        var changed = false
        for ((root, state) in states) {
            val relative = WorkspacePaths.relativeWithin(directory, root)
            if (relative == "." || relative == null && (project == null || project != state.project)) continue
            state.revision++
            state.inventory = null
            changed = true
        }
        if (changed) locations.invalidateWorktrees()
        return changed
    }

    /**
     * OpenCode changed [projectID]'s saved worktrees. Drops that project's cached inventories and
     * returns whether this view received labels or options derived from them, so only lists that
     * showed its worktrees reload. A removal that already dropped the cache still counts.
     */
    @Synchronized fun worktreesUpdated(projectID: String): Boolean {
        var changed = locations.invalidateLabels(projectID)
        for (state in states.values) {
            if (state.project != projectID) continue
            state.revision++
            state.inventory = null
            changed = true
        }
        return changed
    }

    @Synchronized fun deleted(id: String) {
        for (state in states.values) {
            state.revision++
            state.inventory = null
            val search = state.search
            if (search?.streams != null) state.search = search.copy(streams = search.streams.map { stream ->
                stream.copy(buffered = ArrayDeque(stream.buffered.filterNot { it.text("id") == id }))
            })
            state.active = null
        }
    }

    private fun project(root: String, batch: SessionHistoryBatch): JsonObject {
        val project = SessionCatalog.currentProject({ path, directory ->
            try {
                batch.request(path, batch.options(directory)).data
            } catch (failure: varro.server.OpenCodeRequestException) {
                if (path != "/project") throw failure
                null
            }
        }, root) ?: error("Missing current project")
        require(project.text("id") != null) { "Malformed current project" }
        return project
    }

    private fun JsonObject.gitID() = text("id")?.takeIf { str("vcs") == "git" && it != "global" }

    fun selection(root: String, requested: String?, cancelled: () -> Boolean): JsonObject {
        val key = context()
        val state = state(key, root)
        val batch = SessionHistoryBatch(backend, 0) { cancelled() || key != context() || states[root] !== state }
        val git = project(root, batch).gitID()
        batch.checkCaller()
        val scope = (requested ?: key.scope).let { if (it == "project" && git == null) "descendants" else it }
        if (requested != null) {
            require(requested in setOf("directory", "descendants", "project")) { "Invalid session history scope" }
            store.sessionHistoryScope = scope
            catalog?.invalidate()
            clear(scopeChanged = true)
        }
        return Json.obj("scope" to scope, "git" to (git != null)).apply { git?.let { addProperty("projectID", it) } }
    }

    /** Longest matching checkout wins, including a linked checkout inside the main folder. */
    private class Matcher(val root: String, val git: String?, val main: String, val worktrees: Map<String, String>?) {
        private fun checkout(path: String) = worktrees?.keys?.filter { WorkspacePaths.relativeWithin(path, it) != null }?.maxByOrNull { it.length }
        private val current = checkout(root)
        private val inMain = WorkspacePaths.relativeWithin(root, main) != null
        /** Every registered worktree except the checkout this root is in. */
        val others = worktrees.orEmpty().filterKeys { it != current }.values.sorted()
        val canHaveTrees = git != null && worktrees?.isEmpty() != true

        fun classify(directory: String, project: String?): String? {
            val relative = WorkspacePaths.relativeWithin(directory, root)
            if (relative == ".") return null
            if (git != null && project == git) {
                val other = checkout(directory)
                val inMainCheckout = WorkspacePaths.relativeWithin(directory, main) != null
                val different = if (worktrees != null) current != other && (other != null || inMainCheckout)
                    else relative == null && (!inMain || !inMainCheckout)
                if (different) return "project"
            }
            return if (relative != null) "descendants" else null
        }
    }

    private fun matcher(root: String, project: JsonObject, batch: SessionHistoryBatch): Matcher {
        val git = project.gitID()
        val trees = if (git != null && backend.apiVersion == 2) try {
            // Scope options and history results derive from this inventory.
            locations.labeledWorktrees(git, root, { false }, batch.options(root))
        } catch (failure: Exception) {
            batch.checkCaller()
            if (failure is HttpTimeoutException) throw failure
            if (failure.cause is HttpTimeoutException) throw failure.cause!!
            null // Older servers only expose the main checkout.
        } else null
        return Matcher(root, git, project.text("canonical") ?: project.text("worktree") ?: root, trees)
    }

    private fun hidden(root: String) = buildSet {
        addAll(store.hiddenSessionIds)
        addAll(recycled())
        transfers?.list(includeHidden = true, directory = root)?.forEach {
            if (it.obj("transfer").bool("hidden") == true) it.text("id")?.let(::add)
        }
    }

    private fun visible(row: JsonObject, hidden: Set<String>) = row.text("parentID") == null &&
        row.text("id")?.let { it !in hidden } == true && WorkspacePaths.isAbsolute(row.text("directory")) &&
        !InternalHelperSessions.isHidden(row)

    fun options(root: String, older: Boolean, cancelled: () -> Boolean): JsonObject {
        val key = context()
        val state = state(key, root)
        val batch = SessionHistoryBatch(backend, if (older) 10 else 4) { cancelled() || key != context() || states[root] !== state }
        return try {
            val project = project(root, batch)
            val match = matcher(root, project, batch)
            inventory(state, match, batch, older).options
        } catch (_: HttpTimeoutException) {
            batch.checkCaller()
            Json.obj("nested" to null, "worktree" to null)
        }
    }

    private fun inventory(state: State, match: Matcher, batch: SessionHistoryBatch, older: Boolean): Inventory {
        val root = match.root
        while (!state.lock.tryLock(50, TimeUnit.MILLISECONDS)) batch.options(root).checkCancelled()
        try {
            batch.checkCaller()
            val cached = state.inventory?.takeIf { state.project == match.git }
            if (cached != null && cached.expires > System.nanoTime() && (!older || cached.stream == null)) return cached
            state.project = match.git
            val revision = state.revision
            val value = discover(match, batch, if (older) cached else null)
            batch.checkCaller()
            synchronized(this) {
                if (revision == state.revision) state.inventory = value
            }
            return value
        } finally {
            state.lock.unlock()
        }
    }

    private fun discover(match: Matcher, batch: SessionHistoryBatch, previous: Inventory?): Inventory {
        val hidden = hidden(match.root)
        var nested = previous?.options.bool("nested") == true
        var worktree = previous?.options.bool("worktree") == true
        fun result(stream: HistoryStream? = null, directories: Map<String, Set<String>>? = null) = Inventory(
            Json.obj("nested" to nested.takeIf { it || stream == null },
                "worktree" to worktree.takeIf { it || !match.canHaveTrees || stream == null }).apply {
                if (match.others.isNotEmpty()) add("worktrees", Json.array(match.others))
            }, stream, directories)

        if (previous?.stream == null && !backend.isAttachOnly()) {
            val local = try {
                // Rows below resolve to workspace paths only after their saved spellings are known.
                backend.savedDirectories(match.root, batch.options(match.root))
                backend.localDirectories(match.root, match.git, hidden, batch.options(match.root)::checkCancelled)
            } catch (_: Exception) {
                batch.checkCaller()
                null // The server API also works when the local schema is unavailable.
            }
            if (local != null) {
                val directories = mapOf("descendants" to mutableSetOf<String>(), "project" to mutableSetOf())
                for ((directory, project) in local) {
                    val kind = match.classify(directory, project) ?: continue
                    directories.getValue(kind).add(directory)
                }
                nested = directories.getValue("descendants").isNotEmpty()
                worktree = directories.getValue("project").isNotEmpty()
                return result(directories = directories)
            }
        }
        val stream = if (previous?.stream != null && previous.stream.projectID == null && nested && backend.apiVersion == 2)
            HistoryStream(projectID = match.git) else previous?.stream?.copy() ?: HistoryStream()
        while (!stream.done) {
            val rows = batch.read(stream) ?: return result(stream)
            for (row in rows) {
                val session = row.asObjectOrNull() ?: continue
                if (!visible(session, hidden)) continue
                when (match.classify(session.text("directory")!!, session.text("projectID"))) {
                    "descendants" -> nested = true
                    "project" -> worktree = true
                }
                if (nested && (worktree || !match.canHaveTrees)) return result()
            }
        }
        return result()
    }

    fun search(root: String, limit: Int, continuation: Int?, cancelled: () -> Boolean): JsonObject {
        val key = context()
        val state = state(key, root)
        require(key.scope != "directory") { "The session search scope has changed" }
        val active = Any()
        val previous = synchronized(this) {
            if (continuation == null) state.search = null
            else require(state.search?.token == continuation) { "Session history changed. Clear the search and try again." }
            state.active = active
            state.search
        }
        val batch = SessionHistoryBatch(backend, 10) {
            cancelled() || states[root] !== state || active !== state.active || key != context()
        }
        try {
            val project = project(root, batch)
            val projectID = project.text("id")!!
            require(previous?.project == null || previous.project == projectID) { "The session search project has changed" }
            val match = matcher(root, project, batch)
            // Wildcard pages list every directory, so learn this folder's other spellings first.
            backend.savedDirectories(root, batch.options(root))
            val scope = if (key.scope == "project" && match.git != null) "project" else "descendants"
            val matches = { dir: String, id: String? -> match.classify(dir, id) == scope }
            batch.checkCaller()
            catalog?.rememberProject(root, project)
            val hidden = hidden(root)
            fun admitted(row: JsonObject) = visible(row, hidden) && matches(row.text("directory")!!, row.text("projectID")) &&
                catalog?.admitsListed(row) != false

            // Only advance the copy. A cancelled or failed request leaves the continuation retryable.
            val streams = previous?.streams?.map { it.copy(buffered = ArrayDeque(it.buffered.filter(::admitted))) } ?: run {
                val local = if (backend.apiVersion == 2 && !backend.isAttachOnly())
                    inventory(state, match, batch, older = false).directories?.get(scope) else null
                val size = minOf(limit + 1, 250)
                if (local != null && local.size <= 8) local.flatMap { directory ->
                    listOf(HistoryStream(directory = directory, size = size)) + backend.savedDirectories(directory, batch.options(directory))
                        .map { HistoryStream(directory = it, exactDirectory = true, size = size) }
                }
                else listOf(HistoryStream(projectID = match.git.takeIf { scope == "project" && backend.apiVersion == 2 }))
            }
            val page = linkedMapOf<String, JsonObject>()
            // Wait for a head from every stream before emitting the newest session.
            search@ while (page.size < limit) {
                for (stream in streams) {
                    while (stream.buffered.isEmpty() && !stream.done) {
                        val rows = batch.read(stream, matches) ?: break@search
                        stream.buffered.addAll(rows.mapNotNull { it.asObjectOrNull() }.filter(::admitted).sortedByDescending(::activity))
                    }
                }
                val newest = streams.filter { it.buffered.isNotEmpty() }.maxByOrNull { activity(it.buffered.first()) } ?: break
                val session = newest.buffered.removeFirst()
                page.putIfAbsent(session.text("id")!!, session)
            }
            batch.checkCaller()
            val items = page.values.map { session ->
                if (match.worktrees != null && session.text("projectID") == match.git) session.deepCopy().apply {
                    addProperty("isGitWorktree", WorkspacePaths.normalizeIdentity(text("directory")) in match.worktrees)
                } else session
            }
            return synchronized(this) {
                batch.checkCaller()
                items.forEach(observe)
                val more = streams.any { !it.done || it.buffered.isNotEmpty() }
                state.search = if (more) Search(nextToken(), projectID, streams) else null
                Json.obj("items" to items, "hasMore" to (more && items.size == limit)).apply {
                    state.search?.let { addProperty("continuation", it.token) }
                }
            }
        } catch (_: HttpTimeoutException) {
            return synchronized(this) {
                batch.checkCaller()
                val paused = previous ?: Search(nextToken(), null, null)
                state.search = paused
                Json.obj("items" to emptyList<String>(), "hasMore" to false, "continuation" to paused.token)
            }
        }
    }

    private fun nextToken(): Int {
        token = token % ApiRoutes.MAX_SESSION_PAGE_LIMIT + 1
        return token
    }

    private fun activity(row: JsonObject) = row.obj("time").num("updated") ?: row.obj("time").num("created") ?: 0.0
}
