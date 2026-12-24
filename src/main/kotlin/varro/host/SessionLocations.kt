package varro.host

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import varro.protocol.*
import varro.server.OpenCodeResponse
import varro.server.RequestOptions
import varro.server.WorkspacePaths
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/** Saved inventories are read through open roots, never by loading an unapproved location. */
class SessionLocations(
    private val request: (String, String, JsonElement?, RequestOptions) -> OpenCodeResponse,
    private val apiVersion: () -> Int,
    private val connectionKey: () -> Any,
    private val roots: () -> List<String>,
    private val nanoTime: () -> Long = System::nanoTime,
) {
    /** Registered worktree folders by their normalized identity. */
    private data class Inventory(val expires: Long, val directories: Map<String, String>)
    private data class Grant(val connection: Any, val root: String, val directory: String, val projectID: String)
    private val inventories = ConcurrentHashMap<List<Any?>, Inventory>()
    private val grants = ConcurrentHashMap<String, Grant>()
    private val refreshAttempts = ConcurrentHashMap<List<Any?>, Long>()
    // Projects whose worktree labels or scope options this view received. Tracked apart from the
    // inventory cache because removal and eviction drop that cache without reloading the list.
    private val labelProjects = ConcurrentHashMap.newKeySet<String>()
    private val log = com.intellij.openapi.diagnostic.logger<SessionLocations>()
    private fun encode(value: String) = java.net.URLEncoder.encode(value, Charsets.UTF_8)

    private fun options(root: String?, cancelled: () -> Boolean = { false }, timeoutSeconds: Long = 5): RequestOptions {
        val key = connectionKey()
        val openRoots = roots().map(WorkspacePaths::normalizeIdentity)
        val deadline = nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds)
        return RequestOptions(directory = root, unscoped = root == null, timeoutMs = timeoutSeconds * 1_000,
            maxResponseBytes = 2 * 1024 * 1024, cancellableBody = true, isCancelled = {
                check(key == connectionKey()) { "Connection changed while verifying conversation location" }
                check(openRoots == roots().map(WorkspacePaths::normalizeIdentity)) { "Workspace folders changed while verifying conversation location" }
                check(nanoTime() < deadline) { "Conversation location verification timed out" }
                cancelled()
            })
    }

    private fun read(path: String, options: RequestOptions): JsonElement? {
        options.checkCancelled()
        return request("GET", path, null, options).data.also { options.checkCancelled() }
    }

    /** Reference lookup does not grant access to the destination's catalog, events or writes. */
    fun reference(id: String, hidden: () -> Boolean, authorized: (String) -> Boolean = { false },
        cancelled: () -> Boolean = { false }): JsonObject {
        val root = roots().firstOrNull() ?: error("Workspace folder is not open")
        val options = options(root, cancelled)
        val session = sessionRecord(id, options, hidden)
        require(session.str("title") != null) { "404 Session not found" }
        val directory = session.text("directory")!!
        val external = roots().none { WorkspacePaths.isSame(it, directory) } && !authorized(directory)
        options.checkCancelled()
        require(!hidden()) { "404 Session not found" }
        return Json.obj("id" to id, "title" to session.str("title"), "directory" to directory, "external" to external)
    }

    /** Resolve an external open-chat request against this project's open roots. */
    internal fun chatSession(id: String, requested: String?, hidden: () -> Boolean, cancelled: () -> Boolean,
        authorized: (String) -> Boolean = { false }): JsonObject {
        require(requested == null || requested.length <= 4096 && requested.none(Character::isISOControl) &&
            WorkspacePaths.isAbsolute(requested)) { "Expected an absolute chat directory" }
        val root = if (requested == null) roots().firstOrNull() else roots().firstOrNull { WorkspacePaths.isSame(it, requested) }
        require(root != null) { "The chat workspace folder is not open in this project" }
        val options = options(root, cancelled)
        val session = sessionRecord(id, options, hidden)
        val directory = session.text("directory")!!
        require(requested == null || WorkspacePaths.isSame(requested, directory)) { "The chat does not belong to the requested directory" }
        require(roots().any { WorkspacePaths.isSame(it, directory) } || authorized(directory)) { "The chat workspace folder is not open in this project" }
        options.checkCancelled()
        require(!hidden()) { "404 Session not found" }
        return session
    }

    private fun sessionRecord(id: String, options: RequestOptions, hidden: () -> Boolean): JsonObject {
        require(!hidden() && id.matches(Regex("[A-Za-z0-9_-]{1,512}"))) { "404 Session not found" }
        val session = read("/session/${encode(id)}", options).asObjectOrNull()
        val directory = session.text("directory")
        require(session != null && session.str("id") == id &&
            directory != null && directory.length <= 4096 && directory.none(Character::isISOControl) &&
            WorkspacePaths.isAbsolute(directory)) { "404 Session not found" }
        return session
    }

    /** This capability belongs only to a retained session, not every session in the destination. */
    fun authorizeTransferred(transfer: JsonObject): Boolean {
        val id = transfer.text("id")?.takeIf { it.matches(Regex("[A-Za-z0-9_-]{1,512}")) } ?: return false
        grants.remove(id)
        val directory = transfer.text("directory")?.takeIf {
            it.length <= 4096 && it.none(Character::isISOControl) && WorkspacePaths.isAbsolute(it)
        } ?: return false
        val projectID = transfer.text("projectID") ?: return false
        val key = connectionKey()
        val open = roots()
        return try {
            val options = options(open.firstOrNull())
            open.any { root ->
                val scoped = options.copy(directory = root, unscoped = false)
                // A retained link grants only its canonical session. Optional worktree
                // metadata and destination configuration are not authorization evidence.
                val session = read("/session/${encode(id)}", scoped).asObjectOrNull()
                options.checkCancelled()
                val verified = session.str("id") == id && session.str("projectID") == projectID &&
                    WorkspacePaths.isSame(session.str("directory"), directory) &&
                    key == connectionKey() && roots().any { WorkspacePaths.isSame(it, root) }
                if (verified) {
                    if (grants.size >= 512) grants.clear()
                    grants[id] = Grant(key, root, directory, projectID)
                }
                verified
            }
        } catch (_: Exception) {
            false
        }
    }

    /** Catalog presentation may reuse a verified grant; every action still verifies it afresh. */
    fun knownTransferred(transfer: JsonObject): Boolean {
        val grant = grants[transfer.str("id")] ?: return false
        return grant.connection == connectionKey() && grant.projectID == transfer.str("projectID") &&
            WorkspacePaths.isSame(grant.directory, transfer.str("directory")) &&
            roots().any { WorkspacePaths.isSame(it, grant.root) }
    }

    internal fun invalidateWorktrees() = inventories.clear()

    internal fun gitWorktrees(projectID: String, root: String, cancelled: () -> Boolean, bounded: RequestOptions? = null): Map<String, String> {
        val key = listOf(connectionKey(), projectID, WorkspacePaths.normalizeIdentity(root))
        val inventory = inventories.compute(key) { _, previous ->
            if (previous != null && previous.expires > nanoTime()) previous else {
                val value = read("/experimental/worktree?projectID=${encode(projectID)}", bounded ?: options(root, cancelled))
                    .asArrayOrNull() ?: error("Malformed project worktree inventory")
                Inventory(nanoTime() + TimeUnit.SECONDS.toNanos(5), value.mapNotNull {
                    val info = it.asObjectOrNull()
                    info.text("directory")?.takeIf { info.str("strategy") == "git" }
                        ?.let { directory -> WorkspacePaths.normalizeIdentity(directory)?.let { it to directory } }
                }.toMap())
            }
        }!!
        if (inventories.size > 256) inventories.keys.filter { it != key }.forEach(inventories::remove)
        return inventory.directories
    }

    /** Whether [directory] is a registered Git worktree of an open project whose history includes them. */
    fun isProjectWorktree(directory: String, historyScope: String): Boolean {
        if (apiVersion() != 2 || historyScope != "project") return false
        val identity = WorkspacePaths.normalizeIdentity(directory) ?: return false
        return roots().any { root ->
            // A server without project worktree inventory cannot authorize this directory.
            runCatching {
                val options = options(root)
                val project = SessionCatalog.currentProject({ path, scope -> read(path, options.copy(directory = scope)) }, root)
                val projectID = project.text("id")
                projectID != null && project.str("vcs") == "git" && identity in gitWorktrees(projectID, root, { false })
            }.getOrDefault(false)
        }
    }

    fun annotate(items: JsonArray, cancelled: () -> Boolean): JsonArray {
        if (apiVersion() != 2) return items
        val root = roots().firstOrNull() ?: return items
        val projects = items.mapNotNull { it.asObjectOrNull().text("projectID") }.filter { it != "global" }.distinct()
        val known = projects.mapNotNull { project ->
            try { project to labeledWorktrees(project, root, cancelled) }
            catch (failure: Exception) {
                if (cancelled() || failure is java.util.concurrent.CancellationException) throw failure
                null
            }
        }.toMap()
        return Json.array(items.map { value ->
            val session = value.asObjectOrNull() ?: return@map value
            val inventory = known[session.str("projectID")] ?: return@map value
            session.deepCopy().apply { addProperty("isGitWorktree", WorkspacePaths.normalizeIdentity(str("directory")) in inventory) }
        })
    }

    private data class Verified(val root: String, val directory: String, val projectID: String, val options: RequestOptions)

    /** Reads a session's current location and checks that this project may act on it. */
    private fun verifiedLocation(id: String, directory: String?, retained: JsonObject?, historyScope: String,
        hidden: Boolean, cancelled: () -> Boolean): Verified {
        require(!hidden && id.matches(Regex("[A-Za-z0-9_-]{1,512}"))) { "404 Session not found" }
        val root = roots().firstOrNull() ?: error("Workspace folder is not open")
        val options = options(root, cancelled)
        val session = read("/session/${encode(id)}", options).asObjectOrNull()
        val current = session.text("directory")
        val projectID = session.text("projectID")
        require(session.str("id") == id && current != null && projectID != null && current.length <= 4096 &&
            current.none(Character::isISOControl) && WorkspacePaths.isAbsolute(current)) { "Malformed session location" }
        require(directory == null || WorkspacePaths.isSame(directory, current)) { "Conversation location changed. Refresh before opening its folder." }
        require(retained.str("id") == id && WorkspacePaths.isSame(retained.str("directory"), current) ||
            FileReferences.authorizeDirectory(id, current, roots(), historyScope, { session },
                { open -> SessionCatalog.currentProject({ path, directory -> read(path, options.copy(directory = directory)) }, open) })) { "404 Session not found" }
        return Verified(root, current, projectID, options)
    }

    /** Drops cached inventories of [projectID]. Returns whether any were cached. */
    internal fun invalidateProject(projectID: String): Boolean {
        val keys = inventories.keys.filter { it.getOrNull(1) == projectID }
        keys.forEach(inventories::remove)
        return keys.isNotEmpty()
    }

    internal fun rememberLabels(projectID: String) {
        labelProjects.add(projectID)
    }

    /**
     * Reads an inventory whose result reaches the view as labels or scope options. Marks before the
     * read so a change while it is pending still reloads, and again after a change consumed the mark.
     */
    internal fun labeledWorktrees(projectID: String, root: String, cancelled: () -> Boolean, bounded: RequestOptions? = null): Map<String, String> {
        rememberLabels(projectID)
        return gitWorktrees(projectID, root, cancelled, bounded).also { rememberLabels(projectID) }
    }

    /**
     * Drops [projectID]'s inventories and returns whether this view received labels derived from
     * them. The next labeled read marks the project again.
     */
    internal fun invalidateLabels(projectID: String): Boolean {
        invalidateProject(projectID)
        return labelProjects.remove(projectID)
    }

    private fun requestWorktreeRefresh(projectID: String, options: RequestOptions) {
        options.checkCancelled()
        request("POST", "/experimental/worktree/refresh?projectID=${encode(projectID)}", Json.obj("projectID" to projectID), options)
        options.checkCancelled()
    }

    /**
     * Asks OpenCode to reconcile the open projects' saved worktrees, at most once per interval per project.
     * OpenCode announces changes with `worktree.updated`, which invalidates the inventory, so list reads
     * never mutate it. Remote servers cannot reconcile worktrees, so failures stay informational.
     */
    fun refreshOpenProjectWorktrees() {
        if (apiVersion() != 2) return
        for (root in roots()) try {
            val options = options(root)
            val project = SessionCatalog.currentProject({ path, directory -> read(path, options.copy(directory = directory)) }, root)
            val projectID = project.text("id")?.takeIf { project.str("vcs") == "git" && it != "global" } ?: continue
            val key = listOf(connectionKey(), projectID)
            val now = nanoTime()
            var due = false
            refreshAttempts.compute(key) { _, previous ->
                if (previous != null && now - previous < TimeUnit.MILLISECONDS.toNanos(WORKTREE_REFRESH_INTERVAL_MS)) previous
                else { due = true; now }
            }
            if (refreshAttempts.size > 256) refreshAttempts.keys.filter { it != key }.forEach(refreshAttempts::remove)
            // Keep the cached inventory: its `worktree.updated` invalidation reloads affected lists.
            if (due) requestWorktreeRefresh(projectID, options)
        } catch (failure: Exception) {
            log.info("Could not refresh project worktree inventory: ${failure.message}")
        }
    }

    /**
     * Removes the clean Git worktree a conversation runs in. OpenCode V1 force-removes worktrees and
     * deletes their branches, so only V2 is supported. The saved inventory is refreshed and the
     * worktree verified first; OpenCode refuses to remove one with uncommitted changes.
     */
    fun removeWorktree(id: String, directory: String?, retained: JsonObject?, historyScope: String,
        hidden: Boolean = false, cancelled: () -> Boolean = { false },
        /** Closes local views of the folder once it is verified and about to be deleted. */
        beforeRemoval: (String) -> Unit = {}): Boolean {
        check(apiVersion() == 2) { "Removing worktrees requires OpenCode V2" }
        val target = verifiedLocation(id, directory, retained, historyScope, hidden, cancelled)
        check(roots().none { WorkspacePaths.isSame(it, target.directory) }) {
            "This worktree is open in this project. Close it before removing it."
        }
        try { requestWorktreeRefresh(target.projectID, target.options) }
        catch (failure: Exception) {
            target.options.checkCancelled()
            if (failure is java.util.concurrent.CancellationException) throw failure
            log.info("Could not refresh project worktree inventory: ${failure.message}")
        } finally { invalidateProject(target.projectID) }
        val verified = try {
            WorkspacePaths.normalizeIdentity(target.directory) in gitWorktrees(target.projectID, target.root, cancelled)
        } catch (failure: Exception) {
            target.options.checkCancelled()
            false
        }
        check(verified) { "The worktree could not be verified. Refresh before removing it." }
        target.options.checkCancelled()
        beforeRemoval(target.directory)
        // Git can take a while to delete a large checkout.
        val removal = options(target.root, cancelled, WORKTREE_REMOVAL_TIMEOUT_SECONDS)
        try {
            request("DELETE", "/experimental/worktree?projectID=${encode(target.projectID)}",
                Json.obj("directory" to target.directory), removal)
        } finally { invalidateProject(target.projectID) }
        return true
    }

    /** The current folder of a conversation this project may act on, read afresh. */
    fun folder(id: String, directory: String?, retained: JsonObject?, historyScope: String,
        hidden: Boolean = false, cancelled: () -> Boolean = { false }): String {
        requireNotNull(directory) { "Session folder is unavailable" }
        return verifiedLocation(id, directory, retained, historyScope, hidden, cancelled).directory
    }

    fun location(id: String, directory: String?, retained: JsonObject?, historyScope: String,
        hidden: Boolean = false, cancelled: () -> Boolean = { false }): JsonObject {
        val (root, current, projectID, options) = verifiedLocation(id, directory, retained, historyScope, hidden, cancelled)
        val worktree = try {
            if (apiVersion() == 2) WorkspacePaths.normalizeIdentity(current) in labeledWorktrees(projectID, root, cancelled)
            else {
                val worktrees = read("/experimental/worktree?projectID=${encode(projectID)}", options).asArrayOrNull()
                worktrees?.any {
                    if (it.isJsonPrimitive && it.asJsonPrimitive.isString) {
                        val project = read("/project/current", options).asObjectOrNull()
                        WorkspacePaths.isSame(it.asString, current) && project.str("id") == projectID && project.str("vcs") == "git" &&
                            !WorkspacePaths.isSame(project.str("worktree"), current)
                    } else it.asObjectOrNull().let { info -> info.str("strategy") == "git" && WorkspacePaths.isSame(info.str("directory"), current) }
                } == true
            }
        } catch (failure: Exception) {
            options.checkCancelled()
            false
        }
        return Json.obj("directory" to current, "isGitWorktree" to worktree).apply {
            if (worktree) {
                for (open in roots()) {
                    val project = read("/project/current", options.copy(directory = open)).asObjectOrNull()
                    if (project.str("id") != projectID) continue
                    val target = if (WorkspacePaths.isSame(open, current)) project.text("canonical") ?: project.text("worktree") else open
                    if (target != null && !WorkspacePaths.isSame(target, current)) addProperty("projectDirectory", target)
                    break
                }
            }
            options.checkCancelled()
        }
    }

    private companion object {
        /** Reconciling worktrees runs discovery in OpenCode, so focus changes share one attempt. */
        const val WORKTREE_REFRESH_INTERVAL_MS = 30_000L
        const val WORKTREE_REMOVAL_TIMEOUT_SECONDS = 120L
    }
}
