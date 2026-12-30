package varro.host

import com.google.gson.JsonElement
import com.google.gson.JsonNull
import com.google.gson.JsonObject
import varro.protocol.Json
import varro.protocol.arr
import varro.protocol.asObjectOrNull
import varro.protocol.bool
import varro.protocol.hasNonNull
import varro.protocol.long
import varro.protocol.num
import varro.protocol.obj
import varro.protocol.str
import varro.protocol.strings

/** Port of Varro's session-summary.ts. Token totals exclude cache reads. */
internal object SessionSummary {
    data class History(val messages: List<JsonObject>, val descendants: List<Descendant> = emptyList(),
        val contextCharacters: JsonObject? = null, val contextInputTokens: Double? = null,
        /** A size limit dropped at least one subagent's messages. Its token snapshot is still counted. */
        val subagentHistoryLimited: Boolean = false)
    data class Descendant(val tokens: JsonObject?, val messages: List<JsonObject>,
        val contextCharacters: JsonObject? = null, val contextInputTokens: Double? = null)

    val fileKeys = listOf("relativePath", "file", "path", "filePath", "filepath", "filename")
    private val changeTools = setOf(
        "patch", "apply_patch", "edit", "write", "create", "file_edit", "file_write", "file_create",
        "update_file", "replace", "insert", "apply_edit", "apply_diff", "delete", "remove",
        "unlink", "rm", "file_delete", "file_remove", "move", "mv", "rename", "file_move", "file_rename",
    )
    private val generated = Regex("(?:^|/)(?:node_modules|\\.venv|venv|\\.tox|__pycache__)(?:/|$)")
    private val drive = Regex("^[A-Za-z]:/")

    fun summarize(history: History, diffs: JsonElement? = null, metadata: JsonObject? = null): JsonObject {
        val edits = edits(history.messages, history.descendants.map { it.messages }, diffs)
        val session = messageTokens(history.messages)
        val subagents = emptyUsage()
        history.descendants.forEach { descendant ->
            val snapshot = tokenUsage(descendant.tokens)
            addUsage(subagents, if (snapshot.getValue("total") > 0) snapshot else messageTokens(descendant.messages))
        }
        edits.addProperty("tokens", spent(session) + spent(subagents))
        if (history.subagentHistoryLimited) edits.addProperty("historyLimit", "subagent")
        else edits.add("tokenBreakdown", Json.obj(
            "session" to usageWithCost(session, messageCost(history.messages)),
            "subagents" to usageWithCost(subagents, history.descendants.sumOf { messageCost(it.messages) }),
            "subagentCount" to history.descendants.size,
        ))
        duration(history.messages, SessionPauses.read(metadata)).entrySet().forEach { (key, value) -> edits.add(key, value) }
        history.messages.mapNotNull { it.obj("info") }.lastOrNull {
            it.str("role") == "assistant" && it.str("mode") != "subagent" &&
                it.str("providerID") != null && it.str("modelID") != null
        }?.let { info ->
            edits.add("model", Json.obj("providerID" to info.str("providerID"), "modelID" to info.str("modelID")).apply {
                info.str("variant")?.takeIf { it.isNotEmpty() }?.let { addProperty("variant", it) }
            })
        }
        models(listOf(history.messages) + history.descendants.map { it.messages })
            .takeIf { it.isNotEmpty() }?.let { edits.add("models", Json.array(it)) }
        if (history.messages.any { it.obj("info").obj("summary").bool("diffsOmitted") == true }) {
            edits.addProperty("historyStatsUnavailable", true)
            edits.remove("tokenBreakdown")
        }
        if (history.subagentHistoryLimited) return edits
        val contexts = listOf(history.contextCharacters to history.contextInputTokens) +
            history.descendants.map { it.contextCharacters to it.contextInputTokens }
        val breakdown = contextBreakdown(contexts)
        if (breakdown.isNotEmpty()) edits.add("nestedContextBreakdown", Json.array(breakdown))
        return edits
    }

    /** Descendant usage cannot complete a missing root, but file counts from the diff are independent of it. */
    fun rootLimited(diffs: JsonElement?): JsonObject = edits(null, emptyList(), diffs).apply {
        addProperty("historyLimit", "session")
        addProperty("historyStatsUnavailable", true)
        addProperty("tokens", 0)
        addProperty("durationMs", 0)
        add("activeStartedAt", JsonNull.INSTANCE)
    }

    /** Distinct models with recorded usage in the session and its nested sessions. */
    private fun models(lists: List<List<JsonObject>>): List<JsonObject> {
        val models = linkedMapOf<String, JsonObject>()
        for (info in lists.flatten().mapNotNull { it.obj("info") }) {
            if (info.str("role") != "assistant") continue
            val providerID = info.str("providerID") ?: info.obj("model").str("providerID")
            val modelID = info.str("modelID") ?: info.obj("model").str("modelID")
            if (providerID.isNullOrEmpty() || modelID.isNullOrEmpty()) continue
            if (tokenUsage(info.obj("tokens")).getValue("total") <= 0) continue
            models["$providerID/$modelID"] = Json.obj("providerID" to providerID, "modelID" to modelID)
        }
        return models.values.toList()
    }

    /** Counts come from bounded native rows before transcript text and tool output are dropped. */
    private fun contextBreakdown(contexts: List<Pair<JsonObject?, Double?>>): List<JsonObject> {
        val keys = listOf("system", "user", "assistant", "tool")
        val totals = (keys + "other").associateWithTo(linkedMapOf()) { 0.0 }
        for ((characters, input) in contexts) {
            if (characters == null || input == null || !input.isFinite() || input <= 0) continue
            val estimated = keys.associateWith { kotlin.math.ceil((characters.num(it) ?: 0.0) / 4) }
            val sum = estimated.values.sum()
            val scale = if (sum > input) input / sum else 1.0
            val tokens = estimated.mapValues { kotlin.math.floor(it.value * scale) }
            tokens.forEach { (key, value) -> totals[key] = totals.getValue(key) + value }
            totals["other"] = totals.getValue("other") + (input - tokens.values.sum()).coerceAtLeast(0.0)
        }
        val total = totals.values.sum()
        return if (total <= 0) emptyList() else totals.filterValues { it > 0 }.map { (key, tokens) ->
            Json.obj("key" to key, "tokens" to tokens.toLong(), "percent" to kotlin.math.floor(tokens / total * 1000 + 0.5) / 10)
        }
    }

    private fun diffRecords(value: JsonElement?): List<JsonObject> = when {
        value == null -> emptyList()
        value.isJsonArray -> value.asJsonArray.mapNotNull { it.asObjectOrNull() }
        value.isJsonObject -> value.asJsonObject.let { record ->
            when {
                isDiff(record) -> listOf(record)
                record.arr("diffs") != null -> diffRecords(record.get("diffs"))
                else -> record.entrySet().mapNotNull { it.value.asObjectOrNull() }
            }
        }
        else -> emptyList()
    }

    private fun count(record: JsonObject?, key: String): Long? = record.num(key)
        ?.takeIf { it.isFinite() && it >= 0 && it <= 9_007_199_254_740_991.0 && it % 1 == 0.0 }?.toLong()

    private fun isDiff(record: JsonObject) = record.str("file") != null ||
        listOf("additions", "deletions", "added", "removed").any { count(record, it) != null }

    private class Totals {
        private val relative = mutableSetOf<String>()
        private val absolute = mutableSetOf<String>()
        private val suffixes = mutableSetOf<String>()
        private var files = 0
        private var additions = 0L
        private var deletions = 0L
        var valid = 0
            private set

        fun hasFile(file: String) = if (isAbsolute(file)) file in absolute || suffixes(file).any { it in relative }
            else file in relative || file in suffixes

        fun add(diff: JsonObject) {
            if (!isDiff(diff)) return
            val file = diff.str("file")?.let(::normalizeFile)
            if (file != null && generated.containsMatchIn(file)) return
            valid++
            if (!file.isNullOrEmpty() && !hasFile(file)) {
                files++
                if (isAbsolute(file)) { absolute.add(file); suffixes.addAll(suffixes(file)) } else relative.add(file)
            }
            additions += count(diff, "additions") ?: count(diff, "added") ?: 0
            deletions += count(diff, "deletions") ?: count(diff, "removed") ?: 0
        }

        fun result() = Json.obj("files" to (if (files > 0) files else valid), "additions" to additions, "deletions" to deletions)
    }

    private fun normalizeFile(file: String) = file.replace('\\', '/').removePrefix("./")
    private fun isAbsolute(file: String) = file.startsWith('/') || drive.containsMatchIn(file)
    private fun suffixes(file: String) = file.indices.filter { file[it] == '/' }.map { file.substring(it + 1) }.filter { it.isNotEmpty() }

    /** [messages] is null when the root history was too large to read. */
    private fun edits(messages: List<JsonObject>?, descendants: List<List<JsonObject>>, snapshot: JsonElement?): JsonObject {
        val totals = Totals()
        diffRecords(snapshot).forEach(totals::add)
        // A root snapshot can include subagent changes. Exclude its paths before adding
        // any history edits so repeated edits to a new path still contribute line counts.
        val hasSnapshot = totals.valid > 0
        val edits = mutableListOf<JsonObject>()
        var truncated = messages == null
        if (!hasSnapshot && messages != null && collectEdits(messages, edits)) truncated = true
        for (history in descendants) if (collectEdits(history, edits)) truncated = true
        val additional = if (hasSnapshot) edits.filter { edit -> edit.str("file")?.let { !totals.hasFile(normalizeFile(it)) } ?: true } else edits
        additional.forEach(totals::add)
        return totals.result().apply { if (truncated && totals.valid == 0) addProperty("filesTruncated", true) }
    }

    /** Whether a projected part can contribute edits, so readers can drop the rest. */
    fun canEdit(part: JsonObject): Boolean = part.str("type") == "patch" || part.str("type") == "tool" &&
        (part.obj("state").obj("metadata").arr("files") != null || isChangeTool(part.str("tool")))

    private fun isChangeTool(tool: String?) = tool != null && tool.trim().lowercase().substringAfterLast('.') in changeTools

    private fun firstCount(source: JsonObject, vararg keys: String) = keys.firstNotNullOfOrNull { key -> source.get(key)?.takeUnless { it.isJsonNull } }

    /** Returns whether the server left out some of the edits. */
    private fun collectEdits(messages: List<JsonObject>, diffs: MutableList<JsonObject>): Boolean {
        var truncated = false
        for (message in messages) {
            val summary = message.obj("info").obj("summary")
            truncated = truncated || summary.bool("diffsOmitted") == true || summary.bool("diffsTruncated") == true
            diffs.addAll(diffRecords(summary?.get("diffs")))
            for (part in message.arr("parts")?.mapNotNull { it.asObjectOrNull() }.orEmpty()) {
                if (part.str("type") == "patch") {
                    part.arr("files")?.strings()?.filter { it.isNotEmpty() }?.forEach { diffs.add(Json.obj("file" to it)) }
                    continue
                }
                if (part.str("type") != "tool" || part.str("tool") == null) continue
                val state = part.obj("state")
                if (state.hasNonNull("status") && state.str("status") != "completed") continue
                val metadata = state.obj("metadata")
                val metadataFiles = metadata.arr("files")
                if (metadataFiles != null) {
                    metadataFiles.mapNotNull { it.asObjectOrNull() }.forEach { diff ->
                        fileKeys.take(4).firstNotNullOfOrNull { diff.str(it)?.takeIf(String::isNotEmpty) }?.let {
                            diffs.add(Json.obj("file" to it, "additions" to firstCount(diff, "additions", "linesAdded", "added"),
                                "deletions" to firstCount(diff, "deletions", "linesRemoved", "removed")))
                        }
                    }
                    continue
                }
                if (!isChangeTool(part.str("tool"))) continue
                val source = metadata?.deepCopy() ?: JsonObject()
                // Local projections write absent input fields as null, which must not hide the metadata.
                state.obj("input")?.entrySet()?.forEach { (key, value) -> if (!value.isJsonNull) source.add(key, value) }
                val file = fileKeys.firstNotNullOfOrNull { source.str(it)?.takeIf(String::isNotEmpty) } ?: continue
                diffs.add(Json.obj("file" to file, "additions" to firstCount(source, "additions", "linesAdded"),
                    "deletions" to firstCount(source, "deletions", "linesRemoved")))
            }
        }
        return truncated
    }

    private fun emptyUsage() = linkedMapOf("total" to 0L, "input" to 0L, "output" to 0L,
        "reasoning" to 0L, "cacheRead" to 0L, "cacheWrite" to 0L)

    private fun tokenUsage(tokens: JsonObject?): MutableMap<String, Long> = emptyUsage().apply {
        for (key in listOf("input", "output", "reasoning")) this[key] = count(tokens, key) ?: 0
        this["cacheRead"] = count(tokens.obj("cache"), "read") ?: 0
        this["cacheWrite"] = count(tokens.obj("cache"), "write") ?: 0
        this["total"] = count(tokens, "total")?.takeIf { it > 0 } ?: values.sum()
    }

    private fun messageTokens(messages: List<JsonObject>) = emptyUsage().apply {
        messages.mapNotNull { it.obj("info") }.filter { it.str("role") == "assistant" }
            .forEach { addUsage(this, tokenUsage(it.obj("tokens"))) }
    }

    private fun addUsage(target: MutableMap<String, Long>, source: Map<String, Long>) {
        source.forEach { (key, value) -> target[key] = target.getValue(key) + value }
    }

    private fun spent(usage: Map<String, Long>) = (usage.getValue("total") - usage.getValue("cacheRead")).coerceAtLeast(0)

    private fun messageCost(messages: List<JsonObject>): Double = messages.mapNotNull { it.obj("info") }
        .filter { it.str("role") == "assistant" }
        .sumOf { it.num("cost")?.takeIf { cost -> cost.isFinite() && cost > 0 } ?: 0.0 }

    private fun usageWithCost(usage: Map<String, Long>, cost: Double): JsonObject = JsonObject().apply {
        usage.forEach { (key, value) -> addProperty(key, value) }
        if (cost > 0) addProperty("cost", cost)
    }

    private fun duration(messages: List<JsonObject>, pauses: Map<String, Long>): JsonObject {
        var total = 0L
        var prompt: Long? = null
        var firstAssistant: Long? = null
        var completed: Long? = null
        var lastCompleted = false
        fun flush() {
            val start = prompt ?: firstAssistant
            if (lastCompleted && completed != null && start != null) total += (completed!! - start).coerceAtLeast(0)
            prompt = null; firstAssistant = null; completed = null; lastCompleted = false
        }
        for (message in messages) {
            val info = message.obj("info")
            val pausedAt = pauses[info.str("id")]
            if (info.str("role") != "assistant") {
                flush()
                if (info.str("role") == "user") prompt = info.obj("time").long("created")
                if (pausedAt != null && prompt != null) {
                    total += (pausedAt - prompt!!).coerceAtLeast(0)
                    flush()
                }
                continue
            }
            if (info.str("mode") == "subagent") continue
            if (firstAssistant == null) firstAssistant = info.obj("time").long("created")
            val end = info.obj("time").long("completed")
            lastCompleted = end != null
            if (end != null) completed = maxOf(completed ?: end, end)
            if (pausedAt != null) {
                completed = SessionPauses.completedAt(prompt ?: firstAssistant ?: pausedAt,
                    if (lastCompleted) completed else null, pausedAt)
                lastCompleted = true
                flush()
            }
        }
        val active = if (lastCompleted) null else prompt ?: firstAssistant
        flush()
        return Json.obj("durationMs" to total, "activeStartedAt" to active)
    }
}
