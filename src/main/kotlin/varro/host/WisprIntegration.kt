package varro.host

import com.google.gson.JsonParser
import com.intellij.openapi.application.ApplicationManager
import varro.host.HandyIntegration.Action
import varro.host.HandyIntegration.Status
import varro.protocol.*
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Wispr Flow on macOS. Flow has no documented local API, so this uses its hands-free links and reads
 * whether a dictation is active from its settings. Flow pastes the transcript into the focused
 * composer itself. Tracks only dictation started here, never Flow's use in other apps.
 */
internal class WisprIntegration(
    private val runtime: Runtime = Runtime(),
    private val localHost: () -> Boolean = { !IdeHostEnvironment.current.isRemoteHost() },
    private val executor: Executor = Executor { ApplicationManager.getApplication().executeOnPooledThread(it) },
    private val watchIntervalMs: Long = 500,
) : AutoCloseable {
    private val scheduler = Executors.newSingleThreadScheduledExecutor { Thread(it, "varro-wispr-state").apply { isDaemon = true } }
    private val lock = Any()
    private var state = "idle"
    private var revision = 0L
    private var watchGeneration = 0L
    @Volatile private var disposed = false

    fun request(action: Action, onState: ((Status) -> Unit)? = null): CompletableFuture<Status> {
        if (!runtime.mac || disposed || !localHost()) return CompletableFuture.completedFuture(Status(false, false))
        return CompletableFuture.supplyAsync({
            var available = false
            var running = false
            try {
                val app = findApp()
                available = app != null
                running = app != null && isRunning(app)
                if (app == null || !running) {
                    finish()
                    status(available, false, if (action == Action.STATUS) null else "Open Wispr Flow and finish its setup first.")
                } else when (action) {
                    Action.STATUS -> status()
                    Action.START -> start(app, onState)
                    Action.STOP -> stop(app, onState)
                    Action.CANCEL -> status(error = "Cancel this dictation in Wispr Flow instead.")
                }
            } catch (failure: Exception) {
                if (failure is InterruptedException) Thread.currentThread().interrupt()
                status(available, running, "Wispr Flow ${action.wireName} failed: ${failure.message ?: failure.javaClass.simpleName}")
            }
        }, executor)
    }

    private fun start(app: Path, onState: ((Status) -> Unit)?): Status {
        if (synchronized(lock) { state } == "recording") return status()
        // Flow ignores a start link while it is recording or transcribing.
        if (isDictating() == true) return status(error = "Wispr Flow is busy with another dictation.")
        if (disposed) return status()
        openLink(app, "start-hands-free")
        val deadline = runtime.nanoTime() + TimeUnit.MILLISECONDS.toNanos(START_TIMEOUT_MS)
        while (!disposed && runtime.nanoTime() < deadline) {
            if (isDictating() == true) {
                synchronized(lock) { if (!disposed) { state = "recording"; watch(onState) } }
                return status()
            }
            runtime.sleep(START_POLL_MS)
        }
        // Flow can ask whether to allow links, and does not start after that prompt.
        return status(error = "Wispr Flow did not start. If it asked for permission, choose Allow and click the mic again.")
    }

    private fun stop(app: Path, onState: ((Status) -> Unit)?): Status {
        if (synchronized(lock) { state } != "recording") return status()
        openLink(app, "stop-hands-free")
        // The watcher may have seen the dictation end while the link was opening.
        synchronized(lock) { if (state == "recording" && !disposed) { state = "processing"; watch(onState) } }
        return status()
    }

    /** Follows Flow until it finishes, including when the user stops or cancels it there. Holds the lock. */
    private fun watch(onState: ((Status) -> Unit)?) {
        val generation = ++watchGeneration
        val deadline = runtime.nanoTime() + TimeUnit.MILLISECONDS.toNanos(WATCH_LIMIT_MS)
        fun schedule() { scheduler.schedule({
            val dictating = isDictating()
            val ended = synchronized(lock) {
                if (generation != watchGeneration) return@schedule
                if (dictating != false && runtime.nanoTime() < deadline) { schedule(); return@schedule }
                finish()
                status()
            }
            onState?.invoke(ended)
        }, watchIntervalMs, TimeUnit.MILLISECONDS) }
        schedule()
    }

    private fun finish() = synchronized(lock) { watchGeneration++; state = "idle" }

    private fun status(available: Boolean = true, running: Boolean = true, error: String? = null) =
        synchronized(lock) { Status(available, running, error, state, ++revision) }

    private fun findApp(): Path? = listOf(Path.of("/Applications/Wispr Flow.app"), Path.of(runtime.home, "Applications/Wispr Flow.app"))
        .firstOrNull { runCatching { runtime.isDirectory(it) }.getOrDefault(false) }

    private fun isRunning(app: Path): Boolean {
        // Flow's helper has the same process name, so match the main executable's path.
        val executable = "$app/Contents/MacOS/Wispr Flow".replace(Regex("[.*+?^\${}()|\\[\\]\\\\]")) { "\\${it.value}" }
        val exit = runtime.run(listOf("/usr/bin/pgrep", "-u", runtime.userId(), "-f", "^$executable"))
        check(exit in 0..1) { "Wispr Flow process inspection exited with code $exit." }
        return exit == 0
    }

    private fun openLink(app: Path, link: String) {
        // Flow pastes into the app in front, so keep the IDE there.
        val exit = runtime.run(listOf("/usr/bin/open", "-g", "-a", app.toString(), "wispr-flow://$link"))
        check(exit == 0) { "Opening the Wispr Flow link exited with code $exit." }
    }

    /**
     * Null means unreadable, for example while Flow is replacing the file. The file also holds
     * account details. Keep only this flag and never log the contents.
     */
    private fun isDictating(): Boolean? = runCatching {
        val config = runtime.readConfig(Path.of(runtime.home, "Library/Application Support/Wispr Flow/config.json"))
        JsonParser.parseString(config).asObjectOrNull().obj("prefs")?.get("activeDictationSession")?.let { !it.isJsonNull }
    }.getOrNull()

    override fun close() { disposed = true; finish(); scheduler.shutdownNow() }

    internal open class Runtime(os: String = System.getProperty("os.name"), val home: String = System.getProperty("user.home")) {
        val mac = os.lowercase().contains("mac")
        open fun nanoTime(): Long = System.nanoTime()
        open fun sleep(ms: Long) = Thread.sleep(ms)
        open fun isDirectory(path: Path) = Files.isDirectory(path)
        open fun readConfig(path: Path): String = Files.readString(path)
        open fun userId(): String = com.sun.security.auth.module.UnixSystem().uid.toString()
        /** Returns the exit code. The output is not needed. */
        open fun run(command: List<String>): Int {
            val process = ProcessBuilder(command).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start()
            process.outputStream.close()
            try {
                check(process.waitFor(PROCESS_TIMEOUT_MS, TimeUnit.MILLISECONDS)) { "The command timed out." }
                return process.exitValue()
            } finally { if (process.isAlive) process.destroyForcibly() }
        }
    }

    private companion object {
        const val PROCESS_TIMEOUT_MS = 2_000L
        const val START_TIMEOUT_MS = 5_000L
        const val START_POLL_MS = 100L
        /** Flow ends hands-free dictation by itself after about 20 minutes. */
        const val WATCH_LIMIT_MS = 25 * 60_000L
    }
}
