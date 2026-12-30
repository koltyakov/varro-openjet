package varro.host

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.intellij.openapi.diagnostic.logger
import varro.protocol.hasNonNull
import varro.protocol.num
import varro.protocol.obj
import varro.protocol.text
import varro.server.WorkspacePaths
import varro.settings.VarroSettings
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit

/** Sessions that Varro itself is creating. Their event can arrive before the response names them. */
internal class SessionCreations {
    private val pending = ConcurrentHashMap.newKeySet<CompletableFuture<String?>>()

    fun <T : JsonElement?> track(create: () -> T): T {
        val created = CompletableFuture<String?>()
        pending.add(created)
        try {
            return create().also { created.complete((it as? JsonObject).text("id")) }
        } finally {
            // A failed creation names no session.
            created.complete(null)
            pending.remove(created)
        }
    }

    /** The creations under way now. The result waits for them, and tells whether one made the session. */
    fun snapshot(): (id: String, timeoutMs: Long) -> Boolean {
        val current = pending.toList()
        return { id, timeoutMs ->
            CompletableFuture.allOf(*current.toTypedArray()).get(timeoutMs, TimeUnit.MILLISECONDS)
            current.any { it.join() == id }
        }
    }
}

/**
 * Gives a new root session of another client, such as the OpenCode CLI or an agent, the permission
 * mode that the user chose for them. Applies only to a live `session.created` event, never to history.
 *
 * Port of `initializeExternalPermissionMode` of `sidebar-provider.ts`.
 */
internal class ExternalPermissionModes(
    /** `inherit`, or the mode to install. */
    private val setting: () -> String,
    /** The mode that `inherit` copies: the open chat's, or the default for new chats. */
    private val inherited: () -> String,
    /** The mode this host already knows for a session. */
    private val known: (String) -> String?,
    /** Changes with the server connection and the view that owns permission automation. Null without an owner. */
    private val owner: () -> Any?,
    private val isHidden: (String) -> Boolean,
    private val creations: SessionCreations,
    private val executor: Executor,
    /** Installs a mode when no mode is known for the session and its record, as read under its lock, passes the check. */
    private val install: (id: String, mode: String, directory: String, verify: (JsonObject) -> Boolean) -> Boolean,
) {
    private val log = logger<ExternalPermissionModes>()

    fun created(info: JsonObject, directory: String?) {
        val id = info.text("id")?.takeIf { it.length <= 512 && it.matches(Regex("[A-Za-z0-9_-]+")) } ?: return
        if (directory == null || !isUnconfiguredRoot(info)) return
        val chosen = setting()
        if (chosen == "default") return
        val lease = owner() ?: return
        fun isCurrent() = owner() == lease && setting() == chosen && !isHidden(id)
        if (known(id) != null || !isCurrent()) return
        // Take the source before any read. Switching chats must not change a handoff's mode.
        val mode = if (chosen == VarroSettings.EXTERNAL_MODE_INHERIT) inherited() else chosen
        if (mode == "default") return
        // Taken now, because Varro's own creation can finish before the check below runs.
        val isOwn = creations.snapshot()
        executor.execute {
            try {
                if (isOwn(id, TIMEOUT_MS) || known(id) != null || !isCurrent()) return@execute
                install(id, mode, directory) { session ->
                    isCurrent() && WorkspacePaths.isSame(session.text("directory"), directory) &&
                        isUnconfiguredRoot(session)
                }
            } catch (failure: Exception) {
                log.warn("Could not set permissions for external session $id", failure)
            }
        }
    }

    companion object {
        private const val TIMEOUT_MS = 5_000L

        /** Event data can omit the parent, metadata or rules. Check the canonical session too. */
        fun isUnconfiguredRoot(session: JsonObject): Boolean {
            val metadata = session.get("metadata")?.takeUnless { it.isJsonNull }
            return !session.hasNonNull("parentID") && !session.hasNonNull("fork") &&
                (session.obj("time").num("archived") ?: 0.0) == 0.0 &&
                (metadata == null || metadata is JsonObject && !metadata.hasNonNull("varro") && !metadata.hasNonNull("varroInternal")) &&
                listOf(session.get("permission"), session.get("permissions")).all {
                    it == null || it.isJsonNull || it is JsonArray && it.isEmpty
                }
        }
    }
}
