package varro.host

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import varro.protocol.*
import varro.server.OpenCodeResponse
import varro.server.RequestOptions
import varro.server.WorkspacePaths
import java.net.URLEncoder
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/** Native automations remain server-owned. This service only lists and controls existing jobs. */
internal class Schedules(
    private val request: (String, String, JsonElement?, RequestOptions) -> OpenCodeResponse,
    private val running: () -> Boolean,
    private val apiVersion: () -> Int,
    private val connection: () -> Any,
    private val visible: () -> Boolean,
    private val executor: ScheduledExecutorService,
    private val changed: (Snapshot) -> Unit,
) : AutoCloseable {
    data class Connection(val epoch: Long, val key: Any)
    data class Snapshot(
        val availability: String = "unknown", val reason: String? = null,
        val schedules: List<JsonObject> = emptyList(), val error: String? = null,
        val runNow: Boolean = true, val loading: Boolean = false,
        val source: Connection? = null,
    )
    @Volatile var state = Snapshot()
        private set
    @Volatile var panelVisible = false
        private set
    private var readGeneration = 0L
    @Volatile private var connectionEpoch = 0L
    private var loading = false
    private var missing = false
    @Volatile private var closed = false
    private var timer: ScheduledFuture<*>? = null

    @Synchronized fun statusChanged() {
        if (closed) return
        connectionEpoch++
        readGeneration++
        loading = false
        missing = false
        timer?.cancel(false)
        state = Snapshot(if (running()) "unknown" else "unavailable",
            if (running()) null else "OpenCode is not running.")
        changed(state)
        if (running()) refresh()
    }

    @Synchronized fun setPanelVisible(value: Boolean) {
        panelVisible = value
        if (value) refresh() else schedule()
    }

    @Synchronized fun refresh() {
        if (closed || loading) return
        timer?.cancel(false)
        if (!running() || apiVersion() != 2 || missing) {
            state = Snapshot("unavailable", when {
                !running() -> "OpenCode is not running."
                apiVersion() != 2 -> "Schedules need an OpenCode V2 server."
                else -> "Update OpenCode to 2.3.1 or newer to use schedules."
            })
            changed(state)
            return
        }
        loading = true
        val current = readGeneration
        val source = Connection(connectionEpoch, connection())
        state = state.copy(loading = true)
        changed(state)
        executor.execute {
            val result = runCatching {
                val body = request("GET", PATH, null, options()).data.asObjectOrNull()?.get("data")
                parse(body) ?: error("OpenCode returned an invalid automation list")
            }
            synchronized(this) {
                if (current != readGeneration || !isCurrent(source)) return@execute
                loading = false
                result.fold({ rows ->
                    state = state.copy(availability = "available", reason = null, schedules = rows, error = null, loading = false, source = source)
                }, { failure ->
                    val message = failure.message.orEmpty()
                    when {
                        message.startsWith("404 ") -> {
                            missing = true
                            state = Snapshot("unavailable", "Update OpenCode to 2.3.1 or newer to use schedules.")
                        }
                        message.startsWith("403 ") -> state = Snapshot("unavailable", message.removePrefix("403 "))
                        else -> state = state.copy(error = message, loading = false)
                    }
                })
                changed(state)
                schedule()
            }
        }
    }

    fun isCurrent(source: Connection) = !closed && running() && apiVersion() == 2 &&
        source.epoch == connectionEpoch && source.key == connection()

    /** The displayed row, confirmation, fresh status read and mutation must share a server. */
    fun control(id: String, action: String, source: Connection) {
        require(action in setOf("pause", "resume", "run", "delete") && id.isNotBlank() && id.length <= 512)
        if (!isCurrent(source)) return
        val encoded = URLEncoder.encode(id, Charsets.UTF_8)
        val options = options().copy(isCancelled = { !isCurrent(source) })
        try {
            val current = request("GET", "$PATH/$encoded", null, options).data.asObjectOrNull().obj("data")
                ?.let { parse(Json.array(listOf(it)))?.singleOrNull() } ?: error("This schedule no longer exists.")
            require(current.str("id") == id) { "The schedule changed." }
            when (action) {
                "delete" -> require(canDelete(current)) { "Pause this schedule before deleting it." }
                "run" -> require(canRun(current, state.runNow)) { "Only active timer schedules that are not running can run now." }
                "pause" -> require(current.str("status") == "active") { "This schedule is not active." }
                "resume" -> require(current.str("status") == "paused") { "This schedule is not paused." }
            }
            options.checkCancelled()
            request(if (action == "delete") "DELETE" else "POST",
                "$PATH/$encoded" + if (action == "delete") "" else "/$action",
                if (action == "delete") null else Json.obj(), options)
        } catch (failure: Exception) {
            synchronized(this) {
                if (!isCurrent(source)) return
                if (action == "run" && failure.message?.startsWith("404 ") == true &&
                    !failure.message.orEmpty().contains("automation not found", true)) {
                    state = state.copy(runNow = false)
                    changed(state)
                    error("Run now needs OpenCode 2.4.5 or newer.")
                }
            }
            if (!(action == "delete" && failure.message?.startsWith("404 ") == true &&
                failure.message.orEmpty().contains("automation not found", true))) throw failure
        } finally {
            synchronized(this) {
                if (isCurrent(source)) { readGeneration++; loading = false; refresh() }
            }
        }
    }

    fun summary(folders: List<String>): JsonObject? {
        val snapshot = state
        if (snapshot.availability != "available") return null
        val rows = snapshot.schedules.filter { row ->
            row.str("status") == "active" && folders.any { WorkspacePaths.relativeWithin(row.str("directory"), it) != null }
        }
        return if (rows.isEmpty()) null else Json.obj("count" to rows.size, "running" to rows.count { it.bool("running") == true })
    }

    @Synchronized private fun schedule() {
        timer?.cancel(false)
        if (closed || loading || !running() || apiVersion() != 2 || missing) return
        val delay = if (panelVisible) {
            if (state.schedules.any { it.bool("running") == true }) 1_500L else 5_000L
        } else 30_000L
        timer = executor.schedule({
            if (panelVisible || visible()) refresh() else synchronized(this) { schedule() }
        }, delay, TimeUnit.MILLISECONDS)
    }

    @Synchronized override fun close() { closed = true; readGeneration++; timer?.cancel(false) }

    companion object {
        const val PATH = "/api/experimental/automation"
        fun lastRunLabel(row: JsonObject) = when (val outcome = row.str("lastOutcome")) {
            "fired" -> "Ran"
            "late" -> "Ran late"
            "disabled" -> "Skipped (turned off)"
            else -> outcome?.replaceFirstChar { it.uppercase() }.orEmpty()
        }

        fun canDelete(row: JsonObject) = row.str("status") in setOf("paused", "done") && row.bool("running") != true
        fun canRun(row: JsonObject, supported: Boolean) = supported && row.str("status") == "active" &&
            row.obj("trigger").str("type") != "event" && row.bool("running") != true
        private fun options() = RequestOptions(unscoped = true, maxResponseBytes = 4 * 1024 * 1024)
        fun parse(value: JsonElement?): List<JsonObject>? = value?.takeIf { it.isJsonArray }?.asJsonArray?.mapNotNull { item ->
            val row = item.asObjectOrNull() ?: return@mapNotNull null
            val trigger = row.obj("trigger")
            val action = row.obj("action")
            val validTrigger = when (trigger.str("type")) {
                "at" -> trigger.str("at") != null
                "every" -> trigger.str("every") != null
                "cron" -> trigger.str("cron") != null
                "event" -> trigger.str("server") != null && trigger.str("event") != null
                else -> false
            }
            val validAction = when (action.str("type")) {
                "prompt" -> action.str("prompt") != null
                "code" -> action.str("code") != null
                "shell" -> action.str("command") != null
                else -> false
            }
            if (row.text("id") == null || row.str("directory") == null || row.str("status") !in setOf("active", "paused", "done") ||
                !validTrigger || !validAction || row.obj("time").num("created")?.isFinite() != true ||
                row.obj("time").num("updated")?.isFinite() != true) null
            else row.deepCopy().apply {
                // Do not pass unknown server fields into the view.
                keySet().retainAll(setOf("id", "name", "directory", "sessionID", "tz", "trigger", "action", "status",
                    "running", "runCount", "nextDueAt", "lastRunAt", "lastOutcome", "lastOutput", "expires", "time"))
                str("lastOutput")?.takeIf { it.length > 65536 }?.let { addProperty("lastOutput", it.take(65536) + "\n…") }
            }
        }
    }
}
