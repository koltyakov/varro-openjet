package varro.host

import varro.server.WorkspacePaths
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap

/**
 * Session folders that OpenCode reported as removed, so that no poll of any view keeps asking about
 * them. Port of the missing-directory part of `workspace-session-status-coordinator.ts`.
 */
internal class MissingDirectories(private val now: () -> Long = System::currentTimeMillis) {
    /** When to ask OpenCode about each folder again. */
    private val retryAt = ConcurrentHashMap<String, Long>()

    fun mark(directory: String) {
        val time = now()
        retryAt.values.removeIf { time >= it }
        retryAt[identity(directory)] = time + RETRY_MS
    }

    /**
     * A server Varro did not start may run on another disk, where a folder with the same path here
     * proves nothing, so only the retry time ends the skip for it.
     */
    fun isMissing(directory: String, sharesDisk: Boolean): Boolean {
        val identity = identity(directory)
        val retry = retryAt[identity] ?: return false
        // A worktree recreated at the same path must report its sessions right away.
        val exists = sharesDisk && runCatching { Files.isDirectory(Path.of(directory)) }.getOrDefault(false)
        if (now() < retry && !exists) return true
        retryAt.remove(identity, retry)
        return false
    }

    private fun identity(directory: String) = WorkspacePaths.normalizeIdentity(directory) ?: directory

    companion object {
        /** Bounds how long a folder that this host cannot check itself stays skipped. */
        const val RETRY_MS = 60_000L
    }
}
