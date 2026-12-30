package varro.server

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import varro.protocol.*
import java.util.concurrent.Callable
import java.util.concurrent.Executors

/** Reads the server-wide job registry and assigns work using native session ancestry. */
internal class OpenCodeV2BackgroundJobs(private val waitForStop: (Long) -> Unit = Thread::sleep) {
    private var version: String? = null
    private var unavailable = false
    private var generation = 0L

    @Synchronized fun setServerVersion(value: String?) {
        val next = value?.let { Regex("\\d+\\.\\d+\\.\\d+(?:-[0-9A-Za-z.-]+)?").find(it)?.value }
        if (next != version) { unavailable = false; generation++ }
        version = next
    }
    @Synchronized fun reconnect() { unavailable = false; generation++ }
    @Synchronized fun reset() { version = null; reconnect() }

    fun read(load: (String) -> JsonElement, directory: String?): Map<String, List<JsonObject>>? {
        val current = synchronized(this) {
            val release = version ?: return null
            val comparison = OpenCodeCli.compareVersions(release, "2.2.6")
            if (unavailable || comparison < 0 || (comparison == 0 && '-' in release)) return null
            generation
        }
        val response = try { load("/api/experimental/job") } catch (failure: Exception) {
            if (!failure.message.orEmpty().startsWith("404 ")) throw failure
            synchronized(this) { if (current == generation) unavailable = true }
            return null
        }
        val jobs = parse(response)
        val sessions = mutableMapOf<String, JsonObject?>()
        fun session(id: String): JsonObject? {
            if (sessions.containsKey(id)) return sessions[id]
            val info = try { load("/api/session/${OpenCodeV2Adapter.encode(id)}").asObjectOrNull() } catch (failure: Exception) {
                if (!failure.message.orEmpty().startsWith("404 ")) throw failure
                sessions[id] = null
                return null
            }
            require(info.str("id") == id && info.obj("location").text("directory") != null &&
                (!info!!.has("parentID") || info.get("parentID").let { it.isJsonPrimitive && it.asJsonPrimitive.isString })) {
                "Invalid OpenCode v2 background-job session"
            }
            sessions[id] = info
            return info
        }
        val grouped = mutableMapOf<String, MutableList<JsonObject>>()
        for (job in jobs.filter { it.str("status") != "cancelled" }) {
            var id = job.str("sessionID")
            val seen = mutableSetOf<String>()
            while (id != null && seen.add(id)) {
                val info = session(id) ?: break
                if (directory == null || WorkspacePaths.isSame(info.obj("location").str("directory")!!, directory))
                    grouped.getOrPut(id) { mutableListOf() }.add(job)
                id = info.str("parentID")
            }
        }
        return grouped
    }

    /** Null means that only shell deletion is available. */
    private fun listRunningJobs(sessionID: String, scope: String, load: (String) -> JsonElement): List<JsonObject>? {
        synchronized(this) {
            val release = version ?: return null
            val comparison = OpenCodeCli.compareVersions(release, "2.4.0")
            if (unavailable || comparison < 0 || (comparison == 0 && '-' in release)) return null
        }
        val target = "/api/experimental/job?sessionID=${OpenCodeV2Adapter.encode(sessionID)}&$scope&status=running"
        return try { parse(load(target)).filter { it.str("status") == "running" } } catch (failure: Exception) {
            if (failure.message.orEmpty().startsWith("404 ")) return null
            throw failure
        }
    }

    /** Explicit process stops include services, notify the agent and never interrupt the chat. */
    fun cancelShellJob(sessionID: String, shellID: String, load: (String) -> JsonElement, post: (String) -> Unit): Boolean {
        val job = listRunningJobs(sessionID, "kind=shell", load)?.firstOrNull {
            it.str("kind") == "shell" && it.str("sessionID") == sessionID && it.str("shellID") == shellID
        } ?: return false
        return unlessMissing { post("/api/experimental/job/${OpenCodeV2Adapter.encode(job.str("id")!!)}/cancel") }
    }

    private inline fun unlessMissing(action: () -> Unit): Boolean = try {
        action()
        true
    } catch (failure: Exception) {
        if (!failure.message.orEmpty().startsWith("404 ")) throw failure
        false
    }

    /** Shell identity survives the disappearance of the native job. */
    private data class Work(val name: String, val job: String?, val shell: String?) {
        val id get() = shell ?: job!!
    }

    private fun listStoppableWork(sessionID: String, jobs: List<JsonObject>?, tracked: OpenCodeV2BackgroundWork,
        services: (String) -> JsonObject): List<Work> {
        val choices = mutableMapOf<String, JsonObject>()
        fun service(owner: String, shell: String, persistent: Boolean = false) =
            choices.getOrPut(owner) { services(owner) }.isShellService(shell, persistent)
        val listed = mutableSetOf<String>()
        val running = mutableListOf<Work>()
        for (job in jobs.orEmpty()) {
            val shell = job.str("shellID")?.takeIf { job.str("kind") == "shell" }
            if (shell != null) {
                listed.add(shell)
                if (service(job.str("sessionID")!!, shell, job.bool("persistent") == true)) continue
            }
            val id = job.str("id")!!
            running.add(Work(tracked.describeJob(job) ?: id, id, shell))
        }
        for (shell in tracked.shellIDs(sessionID)) {
            if (shell !in listed && !service(sessionID, shell)) running.add(Work(tracked.commandOf(shell) ?: shell, null, shell))
        }
        return running
    }

    private fun stopWork(work: Work, post: (String) -> Unit, deleteShell: (String) -> Unit) {
        // A non-quiet job cancellation sends "Cancelled" to the agent and wakes it back up.
        if (work.job != null) {
            val path = "/api/experimental/job/${OpenCodeV2Adapter.encode(work.job)}/cancel?quiet=true"
            if (unlessMissing { post(path) }) return
        }
        if (work.shell != null) unlessMissing { deleteShell(work.shell) }
    }

    fun stopSession(sessionID: String, tracked: OpenCodeV2BackgroundWork, services: (String) -> JsonObject,
        load: (String) -> JsonElement, post: (String) -> Unit, deleteShell: (String) -> Unit, continued: () -> Boolean) {
        fun interrupt() = runCatching {
            post("/api/session/${OpenCodeV2Adapter.encode(sessionID)}/interrupt?resume=false")
        }.exceptionOrNull()

        var interruptError = interrupt()
        val attempted = mutableSetOf<String>()
        var waited = false
        val surviving = mutableListOf<String>()
        var failure: Throwable? = null
        try {
            // One last command may have started between interruption and cancellation.
            for (pass in 0..3) {
                if (continued()) return
                val jobs = listRunningJobs(sessionID, "descendants=true", load)
                val running = listStoppableWork(sessionID, jobs, tracked, services)
                if (continued()) return
                val pending = running.filter { it.id !in attempted }
                // A deleted tracked shell can linger until its exit event arrives.
                val left = running.filter { it.job != null || it.id !in attempted }
                if (left.isEmpty()) break
                if (pass == 3 || (pending.isEmpty() && waited)) {
                    left.mapTo(surviving) { it.name }
                    break
                }
                if (pending.isEmpty()) {
                    waited = true
                    waitForStop(250)
                    continue
                }
                // Give sibling jobs a chance to stop even if one cancellation stalls. Bound
                // simultaneous HTTP requests when an overloaded session left a large job tree.
                val results = Executors.newFixedThreadPool(4, Thread.ofVirtual().factory()).use { executor ->
                    executor.invokeAll(pending.map { work ->
                        Callable { runCatching { if (!continued()) stopWork(work, post, deleteShell) } }
                    }).map { it.get() }
                }
                if (continued()) return
                interruptError = interrupt()
                for ((index, result) in results.withIndex()) {
                    val work = pending[index]
                    attempted.add(work.id)
                    result.onFailure { error ->
                        surviving.add(work.name)
                        if (failure == null) failure = error
                    }
                }
                if (failure != null || jobs == null) break
            }
        } catch (error: Exception) { failure = error }
        if (continued()) return
        interruptError?.let { throw it }
        if (surviving.isNotEmpty()) error("The agent was stopped, but this is still running: ${surviving.joinToString()}" +
            failure?.message?.let { " ($it)" }.orEmpty())
        failure?.let { error("The agent was stopped, but its commands could not be checked: ${it.message}") }
        tracked.clearSession(sessionID)
    }

    private fun parse(response: JsonElement): List<JsonObject> = OpenCodeV2Adapter.objects(response).onEach { job ->
        fun string(key: String) = job.get(key)?.let { it.isJsonPrimitive && it.asJsonPrimitive.isString } == true
        require(string("id") && string("sessionID") && job.str("status") in setOf("running", "completed", "error", "cancelled") &&
            job.obj("time").num("started")?.isFinite() == true && (!job.has("title") || string("title")) && when (job.str("kind")) {
                "shell" -> string("shellID") && string("command") && (!job.has("persistent") || job.bool("persistent") != null)
                "subagent" -> string("childSessionID") && string("agent") && string("description")
                "image" -> string("path") && string("model")
                "video" -> string("path")
                "codemode" -> true
                else -> false
            }) { "Invalid OpenCode v2 background job" }
    }
}
