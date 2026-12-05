package varro.host

import com.google.gson.JsonObject
import varro.host.SessionStepFiles.Step
import varro.protocol.*
import varro.server.WorkspacePaths
import java.nio.file.Path
import java.security.MessageDigest
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

/** Compare recorded trees only; the current working tree may contain unrelated changes. */
internal object StepSnapshots {
    private data class Store(val project: String, val checkout: String)
    private data class Tree(val id: String, val at: Long)
    private class Scope(var first: Tree? = null, var last: Tree? = null)
    private class File(val path: String) {
        val stores = mutableSetOf<Store?>()
        val scopes = mutableSetOf<Scope>()
        var from = Long.MAX_VALUE
        var through = Long.MIN_VALUE
        var known = false
    }
    data class Result(val files: List<JsonObject>, val covered: JsonObject?, val compared: List<JsonObject>, val omitted: Boolean)
    private data class Comparison(val file: File, val first: Tree, val last: Tree, val relative: String)
    private fun store(step: Step) = step.location?.let { location -> location.project?.let { Store(it, location.checkout) } }

    fun read(root: List<Step>, visible: List<Step>, uncertain: List<Step>, dataDirectory: Path?): Result {
        val scopes = mutableMapOf<Store, MutableMap<String, Scope>>()
        val files = linkedMapOf<String, File>()
        fun add(step: Step, accounted: Boolean) {
            val store = store(step)
            val scope = store?.let { scopes.getOrPut(it) { mutableMapOf() }.getOrPut(WorkspacePaths.normalizeIdentity(step.location!!.directory)!!) { Scope() } }
            if (scope != null) {
                if (step.before != null && step.start < (scope.first?.at ?: Long.MAX_VALUE)) scope.first = Tree(step.before, step.start)
                if (accounted && step.after != null && step.end != null && step.end >= (scope.last?.at ?: Long.MIN_VALUE)) scope.last = Tree(step.after, step.end)
            }
            for (path in step.files.orEmpty()) {
                val file = files.getOrPut(WorkspacePaths.normalizeIdentity(path) ?: path) { File(path) }
                file.stores.add(store)
                if (scope != null) file.scopes.add(scope)
                file.from = minOf(file.from, step.start)
                file.through = maxOf(file.through, step.end ?: Long.MAX_VALUE)
                file.known = file.known || accounted && path !in step.guessed
            }
        }
        visible.forEach { add(it, true) }
        uncertain.forEach { add(it, false) }
        val changes = mutableListOf<JsonObject>()
        var omitted = false
        fun pathOnly(file: File) { if (file.known) changes.add(Json.obj("path" to file.path)) else omitted = true }
        val comparisons = mutableMapOf<Store, MutableList<Comparison>>()
        for ((key, file) in files) {
            val store = file.stores.singleOrNull()
            val relative = store?.let { WorkspacePaths.relativeWithin(file.path, it.checkout) }?.takeUnless { it == "." || ".." in it.split('/') }
            val covering = mutableListOf<Scope>()
            var ancestor = key
            while (ancestor.contains('/')) {
                ancestor = ancestor.substringBeforeLast('/')
                (scopes[store]?.get(ancestor) ?: scopes[store]?.get("$ancestor/"))?.let(covering::add)
            }
            val candidates = covering.ifEmpty { file.scopes.toList() }
            val first = candidates.mapNotNull { it.first }.minByOrNull { it.at }
            val last = candidates.mapNotNull { it.last }.maxByOrNull { it.at }
            if (store == null || relative == null || first == null || last == null || file.from < first.at || file.through > last.at) pathOnly(file)
            else comparisons.getOrPut(store) { mutableListOf() }.add(Comparison(file, first, last, relative))
        }
        val readable = mutableSetOf<Store>()
        val compared = mutableListOf<Comparison>()
        val deadline = System.nanoTime() + 8_000_000_000L
        for (store in scopes.keys) {
            val pairs = comparisons[store].orEmpty()
            val different = pairs.filter { it.first.id != it.last.id }
            compared.addAll(pairs.filter { it.first.id == it.last.id })
            val result = if (dataDirectory == null) null else runCatching { compare(store, dataDirectory, different, deadline) }.getOrNull()
            if (result == null) different.forEach { pathOnly(it.file) }
            else { readable.add(store); changes.addAll(result); compared.addAll(different) }
        }
        fun complete(s: Step) = s.before != null && s.after != null && s.end != null && (s.files != null || s.before == s.after) && store(s) in readable
        val ranges = SessionStepFiles.ranges(root, ::complete)
        val directories = ranges.mapNotNull { it.asObjectOrNull().text("directory") }.distinct()
        val scratch = listOf(System.getProperty("java.io.tmpdir"), "/tmp", "/private/tmp").map { it.replace('\\', '/').trimEnd('/') }.distinct()
        val covered = if (ranges.size() == 0) null else Json.obj("through" to ranges.maxOf { it.asJsonObject.long("through")!! },
            "directories" to (directories + scratch).distinct(), "ranges" to ranges, "scratch" to scratch)
        // Count overlapping steps by their sorted starts and ends. Scanning the whole transcript
        // for every path makes a single large shell change quadratic.
        class Intervals(steps: List<Step>) {
            val starts = steps.map { it.start }.sorted()
            val ends = steps.map { it.end ?: Long.MAX_VALUE }.sorted()
            fun count(from: Long, through: Long): Int {
                fun before(values: List<Long>, time: Long, inclusive: Boolean): Int {
                    var low = 0
                    var high = values.size
                    while (low < high) {
                        val mid = (low + high) ushr 1
                        if (values[mid] < time || inclusive && values[mid] == time) low = mid + 1 else high = mid
                    }
                    return low
                }
                return before(starts, through, true) - before(ends, from, false)
            }
        }
        val all = Intervals(root)
        val byDirectory = root.filter(::complete).groupBy { WorkspacePaths.normalizeIdentity(it.location?.directory) }
            .mapValues { Intervals(it.value) }
        val gaps = compared.filter { pair ->
            var uncovered = all.count(pair.first.at, pair.last.at)
            var path = WorkspacePaths.normalizeIdentity(pair.file.path).orEmpty()
            while (uncovered > 0 && path.contains('/')) {
                path = path.substringBeforeLast('/')
                uncovered -= (byDirectory[path] ?: byDirectory["$path/"])?.count(pair.first.at, pair.last.at) ?: 0
            }
            uncovered > 0
        }.take(501).map { Json.obj("path" to it.file.path, "from" to it.first.at, "through" to it.last.at) }
        return Result(changes, covered, gaps, omitted)
    }

    private val detailSlots = java.util.concurrent.Semaphore(4, true)

    /** Only the expanded card reads patches. Missing or remote snapshots still show their paths. */
    fun details(original: JsonObject, dataDirectory: Path?): JsonObject {
        val part = original.deepCopy()
        val files = part.obj("state").obj("metadata").obj("stepFiles") ?: return part
        val snapshot = files.remove("snapshot").asObjectOrNull() ?: return part
        val checkout = snapshot.text("checkout") ?: return part
        val project = snapshot.text("projectID") ?: return part
        val first = Tree(snapshot.text("start") ?: return part, 0)
        val last = Tree(snapshot.text("end") ?: return part, 0)
        if (dataDirectory == null) return part
        val pairs = listOf("matched", "others").flatMap { group -> files.arr(group)?.asList().orEmpty().mapNotNull {
            val path = it.asObjectOrNull().text("path") ?: return@mapNotNull null
            val relative = WorkspacePaths.relativeWithin(path, checkout) ?: return@mapNotNull null
            if (relative == "." || ".." in relative.split('/')) null else Comparison(File(path), first, last, relative)
        } }
        detailSlots.acquire()
        val changes = try {
            compare(Store(project, checkout), dataDirectory, pairs, System.nanoTime() + 8_000_000_000L, patches = true)
        } catch (_: Exception) {
            return part
        } finally { detailSlots.release() }
        val byPath = changes.associateBy { it.str("path") }
        for (group in listOf("matched", "others")) files.arr(group)?.asList()?.replaceAll { byPath[it.asObjectOrNull().str("path")] ?: it }
        return part
    }

    private fun compare(store: Store, dataDirectory: Path, pairs: List<Comparison>, deadline: Long, patches: Boolean = false): List<JsonObject> {
        if (pairs.isEmpty()) return emptyList()
        require(store.project.matches(Regex("[A-Za-z0-9_-]+")))
        val checkout = FutureTask { Path.of(store.checkout).toRealPath().toString() }
        Thread.ofVirtual().start(checkout)
        val real = try { checkout.get(deadline - System.nanoTime(), TimeUnit.NANOSECONDS) } finally { checkout.cancel(true) }
        val hash = java.util.HexFormat.of().formatHex(MessageDigest.getInstance("SHA-1").digest(real.toByteArray()))
        val repo = dataDirectory.resolve("snapshot").resolve(store.project).resolve(hash)
        val result = mutableListOf<JsonObject>()
        var patchBudget = 1024 * 1024
        for ((trees, entries) in pairs.groupBy { it.first.id to it.last.id }) {
            require(listOf(trees.first, trees.second).all { it.matches(Regex("[0-9a-f]{40,64}")) })
            val byPath = entries.associateBy { it.relative }
            val paths = byPath.keys.iterator()
            while (paths.hasNext()) {
                val chunk = mutableListOf<String>()
                var size = 0
                while (size < 12_000 && paths.hasNext()) paths.next().let { chunk.add(it); size += it.length + 3 }
                fun diff(vararg flags: String): String {
                    val maxBytes = 8 * 1024 * 1024
                    val remaining = minOf(5_000_000_000L, deadline - System.nanoTime())
                    check(remaining > 0)
                    val builder = ProcessBuilder(listOf("git", "--git-dir=$repo", "--literal-pathspecs", "diff-tree", "-r", "--no-renames",
                        "--no-ext-diff", "--no-textconv", "--no-color") + flags + listOf(trees.first, trees.second, "--") + chunk)
                    builder.environment().keys.removeIf { it.startsWith("GIT_", true) }
                    builder.environment()["GIT_OPTIONAL_LOCKS"] = "0"
                    val process = builder.redirectError(ProcessBuilder.Redirect.DISCARD).start()
                    val output = FutureTask { process.inputStream.use { it.readNBytes(maxBytes + 1) } }
                    Thread.ofVirtual().start(output)
                    try {
                        val bytes = output.get(remaining, TimeUnit.NANOSECONDS)
                        check(bytes.size <= maxBytes && process.waitFor(deadline - System.nanoTime(), TimeUnit.NANOSECONDS) && process.exitValue() == 0)
                        return bytes.toString(Charsets.UTF_8)
                    } finally { process.destroyForcibly(); output.cancel(true) }
                }
                val requested = chunk.toSet()
                val tokens = diff("-z", "--raw", "--numstat").split('\u0000').iterator()
                val changed = linkedMapOf<String, JsonObject>()
                while (tokens.hasNext()) {
                    val token = tokens.next()
                    if (token.startsWith(':')) {
                        val path = tokens.next()
                        if (path in requested) changed[path] = Json.obj("path" to byPath.getValue(path).file.path,
                            "status" to when (token.last()) { 'A' -> "added"; 'D' -> "removed"; else -> "edited" })
                    } else {
                        val counts = token.split('\t', limit = 3)
                        if (counts.size == 3) changed[counts[2]]?.let { file ->
                            counts[0].toLongOrNull()?.let { file.addProperty("additions", it) }
                            counts[1].toLongOrNull()?.let { file.addProperty("deletions", it) }
                        }
                    }
                }
                if (patches && changed.isNotEmpty() && patchBudget > 0) {
                    val text = runCatching { diff("-p") }.getOrNull()
                    if (text != null) {
                        val offsets = Regex("(?m)^diff --git ").findAll(text).map { it.range.first }.toList() + text.length
                        if (offsets.size == changed.size + 1) changed.values.forEachIndexed { index, file ->
                            val patch = text.substring(offsets[index], offsets[index + 1])
                            val bytes = patch.toByteArray().size
                            if (bytes <= minOf(patchBudget, 256 * 1024) && "\n@@ " in patch) {
                                file.addProperty("patch", patch)
                                patchBudget -= bytes
                            }
                        }
                    }
                }
                result.addAll(changed.values)
            }
        }
        return result
    }
}
