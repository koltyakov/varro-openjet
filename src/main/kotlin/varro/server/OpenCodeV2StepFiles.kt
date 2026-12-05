package varro.server

import com.google.gson.JsonObject
import varro.protocol.*

/** Reconstructs shell-edit cards from the same evidence in live events and saved messages. */
internal class OpenCodeV2StepFiles {
    companion object {
        const val TOOL = "varro_step_files"
        private val shells = setOf("bash", "shell", "terminal", "exec", "command")
        private val generated = Regex("""(?:^|/)(?:node_modules|\.venv|venv|\.tox|__pycache__)(?:/|$)""")
        private val editTools = setOf("apply_patch", "edit", "write", "create", "delete", "rename", "patch", "file_edit",
            "file_write", "file_create", "update_file", "replace", "insert", "apply_edit", "apply_diff", "remove", "unlink",
            "rm", "file_delete", "file_remove", "move", "mv", "file_move", "file_rename")
        private val changeKind = Regex("""\b(move|moved|rename|renamed|delete|deleted|remove|removed|unlink|create|created|add|added|edit|edited|update|updated|modify|modified|write|wrote|replace|insert|patch)\b""", RegexOption.IGNORE_CASE)
        private val operationKeys = listOf("operation", "action", "changeType", "change_type", "status", "type")
        private val primary = listOf("file_path", "filePath", "filepath", "relativePath", "path", "file", "filename")
        private val from = listOf("from_path", "fromPath", "old_path", "oldPath", "source_path", "sourcePath", "source", "src")
        private val to = listOf("to_path", "toPath", "new_path", "newPath", "movePath", "move_path", "target_path", "targetPath",
            "destination_path", "destinationPath", "destination", "dest")
        private val patchHeader = Regex("""(?m)^\*\*\* (?:Add File|Update File|Delete File|Move to):[ \t]*(.+)$""")
        private val cd = Regex("""(?:^|[;&|(\n])\s*cd\s+(?:"([^"${'$'}`\n]+)"|'([^'\n]+)'|([^\s;&|()"'${'$'}`~]+))""")
        private val pathChar = Regex("""[\p{L}\p{N}_.\-/\\@~%+${'$'}}]""")
        private val suffix = Regex("""^(?:[\p{L}\p{N}_\-/\\~]|\.[\p{L}\p{N}_])""")
        fun eligible(message: JsonObject) = message.str("type") == "assistant" && message.obj("model").str("providerID") == "claude-agent" &&
            message.obj("time").long("completed") != null && message.obj("snapshot").arr("files").orEmpty().any() &&
            message.arr("content").orEmpty().any { it.asObjectOrNull().let { part -> part.str("type") == "tool" && name(part.str("name")) in shells } }

        private fun name(value: String?) = value.orEmpty().trim().lowercase().substringAfterLast('.')
        private fun resolve(directory: String, path: String): String {
            val normalized = path.replace('\\', '/')
            if (WorkspacePaths.isAbsolute(normalized)) return normalized
            val segments = directory.replace('\\', '/').trimEnd('/').split('/').toMutableList()
            for (segment in normalized.split('/')) when (segment) {
                "", "." -> Unit
                ".." -> if (segments.size > 1) segments.removeLast()
                else -> segments.add(segment)
            }
            val resolved = segments.joinToString("/").ifEmpty { "/" }
            return if (resolved.length == 2 && resolved[1] == ':') "$resolved/" else resolved
        }
    }

    private class Bounded<K, V>(val limit: Int) : LinkedHashMap<K, V>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<K, V>?) = size > limit
    }
    private class Step(val start: String?) { val tools = Bounded<String, Tool>(256) }
    private data class Tool(val name: String, var input: JsonObject? = null, var metadata: JsonObject? = null, var completed: Boolean = false) {
        fun reportedPaths(): List<String> {
            if (!completed) return emptyList()
            val patch = name in setOf("apply_patch", "patch")
            val paths = mutableListOf<String>()
            for (file in metadata.arr("files").orEmpty().take(64)) {
                val entry = file.asObjectOrNull()
                val path = entry.text("relativePath") ?: primary.firstNotNullOfOrNull { entry.text(it) }
                val source = from.firstNotNullOfOrNull { entry.text(it) } ?: entry.text("filePath") ?: entry.text("filepath")
                val target = to.firstNotNullOfOrNull { entry.text(it) }
                val kind = changeKind.find(operationKeys.firstNotNullOfOrNull { entry.text(it) }.orEmpty())?.value?.lowercase()
                if (kind in setOf("move", "moved", "rename", "renamed") || kind == null && source != null && target != null) {
                    paths.addAll(listOfNotNull(source, target ?: path))
                } else if (kind != null || patch) (path ?: source)?.let(paths::add)
            }
            if (patch) {
                val text = listOf("patchText", "patch_text", "patch").firstNotNullOfOrNull { input.str(it) }.orEmpty().take(1024 * 1024)
                patchHeader.findAll(text).take(128).forEach { paths.add(it.groupValues[1].trim().trim('`', '\'', '"')) }
            }
            if (paths.isNotEmpty()) return paths
            val source = JsonObject()
            for (record in listOf(metadata.obj("filediff"), metadata, input)) record?.entrySet()?.forEach { source.add(it.key, it.value) }
            val path = primary.firstNotNullOfOrNull { source.text(it) }
            val sourcePath = from.firstNotNullOfOrNull { source.text(it) }
            val targetPath = to.firstNotNullOfOrNull { source.text(it) }
            val kind = changeKind.find(operationKeys.firstNotNullOfOrNull { source.text(it) }.orEmpty()) ?: changeKind.find(name)
            return when {
                sourcePath != null && targetPath != null || kind?.value?.lowercase() in setOf("move", "moved", "rename", "renamed") ->
                    listOfNotNull(sourcePath ?: path, targetPath ?: path)
                kind != null || name in editTools -> listOfNotNull(path ?: targetPath ?: sourcePath)
                else -> emptyList()
            }
        }
    }

    private val sessions = Bounded<String, SessionPlacement>(4096)
    private val messages = Bounded<String, SessionPlacement>(4096)
    private val active = Bounded<String, Step>(256)
    @Synchronized fun reset() { sessions.clear(); messages.clear(); active.clear() }
    @Synchronized fun remember(id: String, placement: SessionPlacement) { sessions[id] = placement }
    @Synchronized fun session(id: String) = sessions[id]
    @Synchronized fun message(id: String?) = messages[id]

    @Synchronized fun observe(type: String, data: JsonObject, created: Long?): JsonObject? {
        val session = data.str("sessionID")
        when (type) {
            "server.connected" -> { sessions.clear(); active.clear() }
            "session.deleted", "session.moved" -> sessions.remove(session)
        }
        val id = data.text("assistantMessageID") ?: return null
        if (type == "session.step.started" && data.obj("model").str("providerID") == "claude-agent")
            active[id] = Step(data.str("snapshot"))
        val step = active[id] ?: return null
        if (type == "session.step.ended" || type == "session.step.failed") {
            active.remove(id)
            val placement = sessions[session] ?: return null
            if (session == null || created == null) return null
            messages[id] = placement
            return part(id, session, created, placement, step.tools.values, data.arr("files")?.strings().orEmpty(), step.start, data.str("snapshot"))
        }
        val call = data.text("id") ?: return null
        when (type) {
            "session.tool.input.started" -> step.tools[call] = Tool(name(data.str("name")))
            "session.tool.called" -> step.tools[call]?.input = data.obj("input")
            "session.tool.success" -> step.tools[call]?.apply { metadata = data.obj("metadata"); completed = true }
        }
        return null
    }

    fun add(projected: JsonObject, native: JsonObject, session: String, placement: SessionPlacement?) {
        if (placement == null || !eligible(native)) return
        val id = native.text("id") ?: return
        synchronized(this) { messages[id] = placement }
        val tools = native.arr("content").orEmpty().mapNotNull {
            val content = it.asObjectOrNull()
            val state = content.obj("state")
            if (content.str("type") != "tool" || state.str("status") == "streaming") null
            else Tool(name(content.str("name")), state.obj("input"), state.obj("metadata"), state.str("status") == "completed")
        }
        val snapshot = native.obj("snapshot")
        val part = part(id, session, native.obj("time").long("completed")!!, placement, tools,
            snapshot.arr("files")!!.strings(), snapshot.str("start"), snapshot.str("end")) ?: return
        val parts = projected.arr("parts")!!.asList()
        parts.add(parts.indexOfLast { it.asObjectOrNull().str("type") == "tool" } + 1, part)
    }

    private class Command(command: String, directory: String) {
        private val windows = directory.getOrNull(1) == ':'
        private val text = if (windows) command.replace('\\', '/').lowercase() else command.replace("\\ ", " ")
        private val folders = buildList {
            add(directory)
            for (match in cd.findAll(command)) add(resolve(last(), match.groupValues.drop(1).first(String::isNotEmpty)))
        }
        fun names(path: String): Boolean {
            val candidates = sequenceOf(path) + folders.asSequence().mapNotNull { WorkspacePaths.relativeWithin(path, it) }.filter { it != "." }
            return candidates.any { contains(if (windows) it.lowercase() else it) }
        }
        private fun contains(path: String): Boolean {
            var index = text.indexOf(path)
            while (index >= 0) {
                val before = text.substring(maxOf(0, index - 7), index)
                val end = index + path.length
                if (!suffix.containsMatchIn(text.substring(end, minOf(text.length, end + 2))) &&
                    (before.isEmpty() || !pathChar.matches(before.last().toString()) ||
                        before.endsWith("./") && (before.length == 2 || !pathChar.matches(before[before.length - 3].toString())) ||
                        before.endsWith("--- a/") || before.endsWith("+++ b/"))) return true
                index = text.indexOf(path, index + 1)
            }
            return false
        }
    }

    private fun part(id: String, session: String, time: Long, placement: SessionPlacement, tools: Collection<Tool>,
                     files: List<String>, start: String?, end: String?): JsonObject? {
        val commands = tools.filter { it.name in shells }.mapNotNull { tool ->
            tool.input.str("command")?.let { Command(it.take(256 * 1024), resolve(placement.directory, tool.input.str("workdir").orEmpty())) }
        }
        if (commands.isEmpty()) return null
        val reported = tools.filterNot { it.name in shells }.flatMap { it.reportedPaths() }.flatMap {
            listOf(resolve(placement.directory, it), resolve(placement.checkout, it))
        }.toSet()
        val matched = mutableListOf<JsonObject>()
        val others = mutableListOf<JsonObject>()
        var otherCount = 0
        for (file in files.distinct()) {
            if (file.isEmpty() || generated.containsMatchIn(file.replace('\\', '/'))) continue
            val path = resolve(placement.checkout, file)
            if (path in reported) continue
            if (commands.any { it.names(path) }) {
                if (matched.size < 65) matched.add(Json.obj("path" to path))
            } else {
                otherCount++
                if (others.size < 64) others.add(Json.obj("path" to path))
            }
        }
        if (matched.isEmpty() && others.isEmpty()) return null
        val filesInfo = Json.obj("matched" to matched, "others" to others, "otherCount" to otherCount)
        if (start != null && end != null) filesInfo.add("snapshot", Json.obj("start" to start, "end" to end,
            "checkout" to placement.checkout, "projectID" to placement.project))
        return Json.obj("id" to "$id:step-files", "callID" to "$id:step-files", "messageID" to id, "sessionID" to session,
            "tool" to TOOL, "type" to "tool", "state" to Json.obj("status" to "completed", "input" to Json.obj(),
                "output" to "", "title" to "", "time" to Json.obj("start" to time, "end" to time), "metadata" to Json.obj("stepFiles" to filesInfo)))
    }
}
