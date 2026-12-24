package varro.server

import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/** Resolves symlinks off the calling thread, because a disconnected mount can block without a timeout. */
internal object RealPaths {
    private const val TIMEOUT_MS = 2_000L
    private val resolving = ConcurrentHashMap<String, Long>()
    private val executor: ExecutorService = Executors.newCachedThreadPool { runnable ->
        Thread(runnable, "varro-real-paths").apply { isDaemon = true }
    }

    /** The paths that resolved in time. Missing, unreadable and blocked paths are left out. */
    fun resolve(paths: Collection<String>, checkCancelled: () -> Unit = {}): Map<String, String> {
        val found = ConcurrentHashMap<String, String>()
        val candidates = paths.filter { it.startsWith("/") }.distinct()
        if (candidates.isEmpty()) return found
        val timeout = TimeUnit.MILLISECONDS.toNanos(TIMEOUT_MS)
        val task = CompletableFuture.runAsync({
            for (path in candidates) {
                // A path that already blocked another call would block this one too.
                if (resolving[path]?.let { System.nanoTime() - it > timeout } == true) continue
                resolving[path] = System.nanoTime()
                try {
                    runCatching { Path.of(path).toRealPath().toString() }.getOrNull()?.let { found[path] = it }
                } finally {
                    resolving.remove(path)
                }
            }
        }, executor)
        val deadline = System.nanoTime() + timeout
        while (!task.isDone && System.nanoTime() - deadline < 0) {
            checkCancelled()
            try { task.get(100, TimeUnit.MILLISECONDS) }
            catch (_: TimeoutException) { /* Recheck cancellation and the deadline. */ }
        }
        return found.toMap()
    }
}
