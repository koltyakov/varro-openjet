package varro.host

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import varro.protocol.*
import varro.server.*
import varro.host.quota.elements
import java.nio.file.Path

/** Both database and HTTP readers feed newest-first native records into the same rewind and placement logic. */
internal object SessionStepFiles {
    data class Step(val start: Long, val end: Long?, val location: SessionPlacement?, val before: String?, val after: String?,
                    val files: List<String>?, val uncertain: Boolean, val guessed: Set<String> = emptySet())
    data class Record(val id: String, val parent: String?, val created: Long?, val steps: List<Step>, val spawned: Set<String>,
                      val reports: Map<String, List<Long>>, val ends: List<Long>, val prompts: List<Long>, val busy: Long?,
                      val rewind: Long?, val ranShell: Boolean, val moved: Boolean, val unread: Boolean, val truncated: Boolean)

    private val terminal = setOf("bash", "shell", "terminal", "exec", "command")
    private val generated = Regex("""(?:^|/)(?:node_modules|\.venv|venv|\.tox|__pycache__)(?:/|$)""")
    private val report = Regex("""^<background-result [^>]*?\b(ses_\w+)""")
    private fun behind(id: String, boundary: String): Boolean {
        val first = SessionPlacement.copied.matchEntire(id)
        val second = SessionPlacement.copied.matchEntire(boundary)
        if (first != null && second != null && first.groupValues[1] == second.groupValues[1]) {
            return first.groupValues[2].toBigInteger() >= second.groupValues[2].toBigInteger()
        }
        return id >= boundary
    }

    fun parse(session: JsonObject, rows: List<JsonObject>, native: Boolean, complete: Boolean,
              forkPlacement: SessionPlacement? = null, uncertainFork: Boolean = false, truncatedInput: Boolean = false): Record {
        val placements = SessionPlacement.locate(rows, SessionPlacement.parse(session), forkPlacement)
        val steps = mutableListOf<Step>()
        val spawned = mutableSetOf<String>()
        val reports = mutableMapOf<String, MutableList<Long>>()
        val ends = mutableListOf<Long>()
        val prompts = mutableListOf<Long>()
        var ranShell = false
        var truncated = truncatedInput
        var rewind: Long? = null
        val boundary = session.obj("revert").text("messageID")
        val cut = boundary?.let { rows.indexOfFirst { row -> row.str("id") == it } } ?: -1
        for ((index, row) in rows.withIndex()) {
            val id = row.text("id") ?: continue
            val at = row.obj("time").long("created") ?: continue
            val type = row.str("type")
            if (boundary != null && (if (cut >= 0) index <= cut else behind(id, boundary))) {
                if (type == "assistant") rewind = minOf(rewind ?: at, at)
                continue
            }
            when (type) {
                "idle" -> ends.add(at)
                "user" -> prompts.add(at)
                "shell" -> ranShell = true
                "synthetic" -> report.find(row.str("text").orEmpty())?.groupValues?.get(1)?.let {
                    spawned.add(it); reports.getOrPut(it) { mutableListOf() }.add(at)
                }
                "assistant" -> {
                    val location = placements[id].takeIf { native }
                    val snapshot = row.obj("snapshot")
                    val guessed = mutableSetOf<String>()
                    val uncertain = uncertainFork && SessionPlacement.copied.matches(id) && forkPlacement == null
                    val files = snapshot.arr("files")?.strings()?.mapNotNull { file ->
                        val name = file.replace('\\', '/')
                        if (name.isBlank() || generated.containsMatchIn(name)) return@mapNotNull null
                        if (WorkspacePaths.isAbsolute(name)) return@mapNotNull name
                        if (location == null || name.split('/').contains("..")) { truncated = true; return@mapNotNull null }
                        (location.checkout.trimEnd('/') + "/" + name).also { if (uncertain) guessed.add(it) }
                    }
                    steps.add(Step(at, row.obj("time").long("completed"), location, snapshot.str("start"), snapshot.str("end"), files,
                        uncertain, guessed))
                }
            }
            for (part in row.elements("content").mapNotNull { it.asObjectOrNull() }) {
                if (part.str("type") != "tool") continue
                val metadata = part.obj("state").obj("metadata")
                val tools = metadata.elements("toolCalls").map { it.asObjectOrNull().str("tool") } + (part.str("name") ?: part.str("tool"))
                if (tools.any { it?.trim()?.lowercase()?.substringAfterLast('.') in terminal }) ranShell = true
                (metadata.text("sessionID") ?: metadata.text("sessionId"))?.let(spawned::add)
            }
        }
        val time = session.obj("time")
        return Record(session.text("id")!!, session.text("parentID"), time.long("created"), steps.asReversed(), spawned, reports,
            ends.sorted(), prompts.sorted(), time.long("busy")?.takeIf { it > (time.long("idle") ?: Long.MIN_VALUE) },
            rewind, ranShell, rows.any { it.str("type") == "location-switched" } || uncertainFork || forkPlacement != null, !complete, truncated)
    }

    fun legacy(row: JsonObject): JsonObject {
        val info = row.obj("info") ?: error("Missing message info")
        val parts = row.elements("parts").mapNotNull { it.asObjectOrNull() }
        return Json.obj("id" to info.get("id"), "type" to info.get("role"), "time" to info.get("time"),
            "content" to parts.filter { it.str("type") == "tool" },
            "snapshot" to Json.obj("files" to parts.filter { it.str("type") == "patch" }.flatMap { it.arr("files")?.strings().orEmpty() }))
    }

    fun combine(root: Record, records: List<Record>, store: Path?, incomplete: Boolean): JsonObject {
        val visible = mutableMapOf(root.id to root)
        val uncertain = mutableListOf<Step>()
        val rejectedStarts = mutableMapOf<String, List<Long>>()
        var truncated = incomplete
        // Readers supply parents before their children. Only visible parent work can account for a child.
        for (child in records) {
            val parent = visible[child.parent] ?: continue
            val auto = child.id.startsWith("ses_aut_")
            val at = child.created
            if (!auto && at != null && child.id !in parent.spawned && parent.steps.none { at >= it.start && at <= (it.end ?: Long.MAX_VALUE) }) {
                if (parent.rewind != null && at >= parent.rewind) continue
                if (!parent.unread || parent.steps.isEmpty() && parent.rewind != null) { truncated = true; continue }
            }
            val parentStarts = parent.steps.map { it.start }
            fun preceding(times: List<Long>, at: Long): Int = times.binarySearch(at).let { if (it < 0) -it - 2 else it }
            fun atOrAfter(times: List<Long>, at: Long): Long? = times.binarySearch(at).let { times.getOrNull(if (it < 0) -it - 1 else it) }
            val reports = parent.reports[child.id].orEmpty().filter { report ->
                val next = parentStarts.getOrNull(preceding(parentStarts, report) + 1) ?: Long.MAX_VALUE
                val rejected = atOrAfter(rejectedStarts[parent.id].orEmpty(), report)
                rejected == null || rejected >= next
            }.sorted()
            val childStarts = child.steps.map { it.start }
            val excluded = mutableListOf<Long>()
            val kept = if (auto) child.steps else child.steps.filter { step ->
                val end = step.end ?: Long.MAX_VALUE
                val runEnd = atOrAfter(child.ends, end)
                val next = if (runEnd == null) atOrAfter(child.prompts, end) else childStarts.getOrNull(preceding(childStarts, runEnd) + 1)
                val containing = parent.steps.getOrNull(preceding(parentStarts, step.start))
                val accounted = when {
                    parent.rewind != null && step.start >= parent.rewind -> false
                    parent.rewind != null && end <= parent.rewind -> true
                    parent.unread && step.start < (parent.steps.firstOrNull()?.start ?: Long.MAX_VALUE) -> true
                    containing != null && end <= (containing.end ?: Long.MAX_VALUE) -> true
                    child.busy != null && step.start >= child.busy -> true
                    parent.busy != null && (runEnd ?: end) >= parent.busy -> true
                    else -> atOrAfter(reports, runEnd ?: end)?.let { it <= (next ?: Long.MAX_VALUE) } == true
                }
                if (!accounted) { uncertain.add(step); excluded.add(step.start) }
                accounted
            }
            visible[child.id] = child.copy(steps = kept)
            rejectedStarts[child.id] = excluded
        }
        truncated = truncated || visible.values.any { it.unread || it.truncated }
        val applies = visible.size > 1 || root.ranShell || truncated
        val result = Json.obj("applies" to applies, "files" to JsonArray())
        if (root.moved) result.add("placements", ranges(root.steps) { true })
        if (!applies) return result
        val snapshots = StepSnapshots.read(root.steps, visible.values.flatMap { it.steps }, uncertain, store)
        val files = snapshots.files
        truncated = truncated || snapshots.omitted || files.size > 500
        if (!truncated) {
            val shared = visible.values.filter { it.id != root.id }.flatMap { it.steps }.flatMap { it.files.orEmpty() }
                .mapTo(mutableSetOf(), WorkspacePaths::normalizeIdentity)
            val own = mutableMapOf<String?, MutableSet<Long>>()
            for (step in root.steps) for (path in step.files.orEmpty()) own.getOrPut(WorkspacePaths.normalizeIdentity(path)) { linkedSetOf() }.add(step.start)
            for (file in files.filterNot { it.has("status") }) {
                val key = WorkspacePaths.normalizeIdentity(file.str("path"))
                own[key]?.takeIf { key !in shared && it.size <= 100 }?.let { file.add("ownSteps", Json.array(it)) }
            }
        }
        result.add("files", Json.array(files.take(500)))
        snapshots.covered?.let { result.add("covered", it) }
        if (snapshots.compared.isNotEmpty()) result.add("compared", Json.array(snapshots.compared.take(500)))
        if (truncated || snapshots.compared.size > 500) result.addProperty("truncated", true)
        return result
    }

    fun ranges(steps: List<Step>, include: (Step) -> Boolean): JsonArray {
        val rows = JsonArray()
        var previous: JsonObject? = null
        for (step in steps) {
            if (!include(step)) { previous = null; continue }
            val directory = step.location?.directory?.takeUnless { step.uncertain }
            val end = step.end ?: step.start
            if (previous != null && previous.str("directory") == directory) previous.addProperty("through", maxOf(previous.long("through")!!, end))
            else {
                previous = Json.obj("from" to step.start, "through" to end).apply { directory?.let { addProperty("directory", it) } }
                rows.add(previous)
            }
        }
        return rows
    }
}
