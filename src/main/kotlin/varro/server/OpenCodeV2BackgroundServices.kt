package varro.server

import com.google.gson.JsonObject
import com.intellij.openapi.diagnostic.logger
import varro.protocol.*
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** Persistent shells outlive the turn unless the user explicitly chose to wait. */
internal fun JsonObject?.isShellService(id: String, persistent: Boolean): Boolean =
    bool(id) == true || (persistent && bool("manual:$id") != true)

/** Saved choices and cancellable reviews. Classification never delays status reads. */
internal class OpenCodeV2BackgroundServices(
    annotations: OpenCodeV2SessionState,
    private val work: OpenCodeV2BackgroundWork,
    private val classify: BackgroundClassifier?,
    private val changed: ((String, String?) -> Unit)?,
    private val probe: ((JsonObject, String?, JsonObject?, () -> Boolean) -> BackgroundProbe)?,
) {
    private val log = logger<OpenCodeV2BackgroundServices>()
    private val state = OpenCodeV2SessionState(annotations.directory.resolve("background-services"))
    private val judgments = mutableMapOf<String, AtomicBoolean>()
    private val timers = mutableMapOf<String, ScheduledFuture<*>>()
    private val seen = mutableSetOf<String>()
    private val reasons = mutableMapOf<String, String>()
    private var worker: ScheduledThreadPoolExecutor? = null

    private fun executor(): ScheduledThreadPoolExecutor = worker ?: ScheduledThreadPoolExecutor(4) { runnable ->
        Thread(runnable, "varro-background-process-review").apply { isDaemon = true }
    }.apply { removeOnCancelPolicy = true; worker = this }

    fun read(sessionID: String) = state.read(sessionID)

    @Synchronized fun stuckReason(sessionID: String) = work.shellIDs(sessionID).firstNotNullOfOrNull(reasons::get)

    @Synchronized fun review(shell: JsonObject, directory: String?, saved: JsonObject, persistent: Boolean) {
        val id = shell.str("id") ?: return
        val sessionID = shell.obj("metadata").str("sessionID") ?: return
        if (shell.str("status") != "running") return
        val manual = saved.bool("manual:$id") == true
        val service = saved.isShellService(id, persistent)
        val reason = saved.obj("stuck:$id").text("reason")
        if (service || reason == null) reasons.remove(id) else reasons[id] = reason
        if (service && (persistent || manual) || !manual && saved.bool(id) != null && saved.obj("review:$id") == null) {
            cancel(id)
            return
        }
        val classifier = classify ?: return
        if (id in judgments) return
        val now = System.currentTimeMillis()
        val started = shell.obj("time").long("started") ?: now
        val longJob = now - started >= 30 * 60_000
        val reviewNow = id !in seen && probe != null && !service && longJob
        val next = saved.obj("review:$id").long("next")
        if (!reviewNow && next != null && next > now) {
            seen.add(id)
            queue(id, sessionID, directory, next)
            return
        }
        if (judgments.size >= 4) { queue(id, sessionID, directory, now + 20_000); return }
        seen.add(id)
        timers.remove(id)?.cancel(false)
        val cancelled = AtomicBoolean(false)
        judgments[id] = cancelled
        executor().execute {
            try {
                val sample = probe?.takeUnless { service }?.let { inspect ->
                    runCatching { inspect(shell, directory, saved.obj("probe:$id"), cancelled::get) }.getOrDefault(BackgroundProbe(null))
                }
                val verdict = try {
                    if ((!manual || sample?.evidence != null) && !cancelled.get())
                        classifier(shell, directory, sample?.evidence, cancelled::get) else null
                } catch (failure: Exception) {
                    if (!cancelled.get()) log.warn("Background process classification failed; preserving its wait setting", failure)
                    null
                }
                val reviewed = System.currentTimeMillis()
                val scheduled = nextReviewAt(started, reviewed)
                val reviewAt = if (longJob && sample?.baseline == true)
                    minOf(scheduled, reviewed + BackgroundProbe.MIN_QUIET_MS) else scheduled
                val patch = Json.obj("review:$id" to Json.obj("next" to reviewAt))
                if (!manual && verdict != null) patch.addProperty(id, verdict.service)
                if (sample != null) patch.add("probe:$id", sample.sample)
                if ((!manual && (verdict?.service ?: service)) || sample?.active == true)
                    patch.add("stuck:$id", null)
                else if (sample?.evidence != null && verdict != null)
                    patch.add("stuck:$id", verdict.stuck?.let { Json.obj("reason" to it) })
                val notify = synchronized(this) {
                    if (cancelled.get() || !work.hasShell(id)) return@execute
                    // Recheck the choice under the shared file lock: another window may have detached this shell.
                    state.update(sessionID, patch, condition = { current ->
                        (current.bool("manual:$id") == true) == manual && (!manual || current.bool(id) == false)
                    }) {
                        if (cancelled.get()) throw java.util.concurrent.CancellationException()
                    }
                    val current = state.read(sessionID)
                    val previous = work.serviceCount(sessionID)
                    val previousReason = stuckReason(sessionID)
                    current.bool(id)?.let { work.setService(id, it) }
                    val updated = current.obj("stuck:$id").text("reason")
                    if (updated == null) reasons.remove(id) else reasons[id] = updated
                    if (!(current.bool("manual:$id") == true && current.bool(id) == true))
                        queue(id, sessionID, directory, reviewAt)
                    previous != work.serviceCount(sessionID) || previousReason != stuckReason(sessionID)
                }
                if (notify) changed?.invoke(sessionID, directory)
            } catch (failure: Exception) {
                if (!cancelled.get()) {
                    log.warn("Could not save background process judgment", failure)
                    queue(id, sessionID, directory, System.currentTimeMillis() + 60_000)
                }
            } finally {
                synchronized(this) { if (judgments[id] === cancelled) judgments.remove(id) }
            }
        }
    }

    @Synchronized fun setService(shell: JsonObject, sessionID: String, directory: String?, service: Boolean, checkCancelled: () -> Unit) {
        val id = shell.str("id") ?: error("Invalid background process ID")
        cancel(id)
        work.observe("shell.created", Json.obj("info" to shell), directory)
        try {
            val patch = Json.obj(id to service, "manual:$id" to true)
            if (service) { patch.add("stuck:$id", null); patch.add("probe:$id", null) }
            state.update(sessionID, patch, checkCancelled = checkCancelled)
        } catch (failure: Exception) {
            queue(id, sessionID, directory, System.currentTimeMillis() + 60_000)
            throw failure
        }
        work.setService(id, service)
        if (service) reasons.remove(id) else {
            val now = System.currentTimeMillis()
            val next = nextReviewAt(shell.obj("time").long("started") ?: now, now)
            queue(id, sessionID, directory, next)
        }
    }

    @Synchronized private fun queue(id: String, sessionID: String, directory: String?, next: Long) {
        if (classify == null || id in timers) return
        timers[id] = executor().schedule({
            synchronized(this) { timers.remove(id) }
            try { changed?.invoke(sessionID, directory) } catch (failure: Exception) {
                log.warn("Could not refresh background processes for review", failure)
                if (work.hasShell(id)) queue(id, sessionID, directory, System.currentTimeMillis() + 60_000)
            }
        }, maxOf(0L, next - System.currentTimeMillis()), TimeUnit.MILLISECONDS)
    }

    @Synchronized fun forget(id: String) {
        cancel(id)
        reasons.remove(id)
        seen.remove(id)
    }

    private fun cancel(id: String) {
        judgments.remove(id)?.set(true)
        timers.remove(id)?.cancel(false)
    }

    @Synchronized fun reset() {
        judgments.values.forEach { it.set(true) }; judgments.clear()
        timers.values.forEach { it.cancel(false) }; timers.clear(); seen.clear(); reasons.clear()
        worker?.shutdownNow(); worker = null
    }

    companion object {
        internal fun nextReviewAt(started: Long, now: Long): Long {
            val minutes = maxOf(0L, (now - started) / 60_000)
            val next = listOf(5L, 10L, 20L, 30L).firstOrNull { it > minutes } ?: (minutes / 30 + 1) * 30
            return started + next * 60_000
        }
    }
}
