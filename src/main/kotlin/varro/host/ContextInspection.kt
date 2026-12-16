package varro.host

import com.google.gson.JsonObject
import varro.protocol.*
import varro.server.RequestOptions
import varro.server.WorkspacePaths
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

/** A single session on a single server connection. Raw prompt data stays in the native inspector. */
internal class ContextInspection(
    private val backend: RestProxy.Backend,
    val id: String,
    private val directory: String,
    private val allowed: (JsonObject) -> Boolean,
) {
    private val generation = backend.requestGeneration()
    private val url = backend.url()
    private val path = "/session/$id"

    fun current() = backend.isRunning() && backend.apiVersion == 2 &&
        generation == backend.requestGeneration() && url == backend.url()

    private fun options(cancelled: () -> Boolean, popup: Boolean = false) = RequestOptions(
        directory = directory, maxResponseBytes = (if (popup) 2L else 4L) * 1024 * 1024,
        deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(if (popup) 8 else 10),
        isCancelled = { cancelled() || !current() },
    )

    private fun read(suffix: String, options: RequestOptions): JsonObject {
        options.checkCancelled()
        // HTTP errors can contain private prompt content. Do not forward them to the proxy log.
        val data = try {
            backend.request("GET", path + suffix, options = options).data.asObjectOrNull()
        } catch (failure: Exception) {
            val status = failure.message?.substringBefore(' ')
            if (status in setOf("404", "405", "501")) error("$status Context unavailable")
            error("Context unavailable. Refresh to try again.")
        }
        options.checkCancelled()
        return data ?: error("Invalid session context")
    }

    private fun session(options: RequestOptions): JsonObject {
        val session = read("", options)
        require(session.str("id") == id && WorkspacePaths.isSame(session.str("directory"), directory) && allowed(session)) {
            "404 Session not found"
        }
        options.checkCancelled()
        return session
    }

    fun authorize(cancelled: () -> Boolean) { session(options(cancelled)) }

    fun usage(cancelled: () -> Boolean, popup: Boolean = false): Pair<String, Usage> {
        val options = options(cancelled, popup)
        val title = session(options).str("title").orEmpty()
        return title to snapshot(read("/context-usage", options), id)
    }

    fun parts(sequence: Long, reveal: Part?, cancelled: () -> Boolean): Index {
        val options = options(cancelled)
        session(options)
        return index(read("/context-raw?includePrompt=${reveal != null}", options), id, sequence, reveal)
    }

    fun file(label: String, cancelled: () -> Boolean): Path {
        authorize(cancelled)
        return workspaceFile(Path.of(directory), label) ?: error("File unavailable")
    }

    data class Item(val label: String, val tokens: Long)
    data class Bucket(val id: String, val label: String, val tokens: Long, val count: Long, val items: List<Item>)
    data class Usage(val sessionID: String, val throughSeq: Long, val measured: Long, val limit: Long,
        val compactionTrigger: Long?, val reserve: Long?, val estimatedTotal: Long, val buckets: List<Bucket>)
    data class Part(val index: Int, val role: String, val title: String, val tokens: Long, val wire: String,
        val identity: List<String?>?)
    data class Index(val throughSeq: Long, val source: String, val parts: List<Part>, val preview: String?)

    companion object {
        private val labels = mapOf(
            "files" to "Files", "shell" to "Shell output", "agents" to "Agents", "chat" to "Chat",
            "media" to "Media", "skills" to "Skills", "agents_global" to "Global instructions",
            "agents_local" to "Project instructions", "baseline" to "Baseline", "mcp" to "MCP",
            "cm_catalog" to "Tool definitions", "codemode" to "Code mode", "reasoning" to "Reasoning",
            "compaction" to "Compaction", "notices" to "Notices",
        )

        private fun JsonObject.count(key: String) = num(key)
            ?.takeIf { it in 0.0..9_007_199_254_740_991.0 && it % 1 == 0.0 }?.toLong()
            ?: error("Invalid context count")

        /** Match shared/context-inspector.ts. Even includeText=false can return private snippets. */
        fun snapshot(data: JsonObject, id: String): Usage {
            require(data.str("sessionID") == id) { "Invalid session context" }
            val window = data.obj("window") ?: error("Invalid context window")
            val buckets = (data.arr("buckets") ?: error("Invalid context categories")).take(64).map { value ->
                val bucket = value.asObjectOrNull() ?: error("Invalid context category")
                val key = bucket.text("id") ?: error("Invalid context category")
                val items = (bucket.arr("items") ?: error("Invalid context items")).take(8).mapIndexed { i, row ->
                    val item = row.asObjectOrNull() ?: error("Invalid context item")
                    val label = when (key) {
                        "chat" -> "Message ${i + 1}"
                        "reasoning" -> "Reasoning ${i + 1}"
                        else -> item.str("label").orEmpty().take(512)
                    }
                    Item(label, item.count("tokens"))
                }
                Bucket(key, labels[key] ?: key.take(64), bucket.count("tokens"), bucket.count("count"), items)
            }.filter { it.tokens > 0 }.sortedByDescending { it.tokens }
            return Usage(id, data.count("throughSeq"), if (window.hasNonNull("measured")) window.count("measured") else 0,
                window.count("limit"), if (window.has("compactionTrigger")) window.count("compactionTrigger") else null,
                if (window.has("reserve")) window.count("reserve") else null, data.count("estimatedTotal"), buckets)
        }

        fun index(data: JsonObject, id: String, sequence: Long, reveal: Part? = null): Index {
            val through = data.count("throughSeq")
            require(data.str("sessionID") == id && through >= sequence) { "Context changed" }
            val rows = data.arr("parts") ?: error("Invalid prompt index")
            val parts = rows.mapIndexed { i, value ->
                val row = value.asObjectOrNull() ?: error("Invalid prompt part")
                require(row.count("index") == i.toLong()) { "Invalid prompt order" }
                val ref = row.obj("ref")
                // Use the full identity, not the truncated display label or the position alone.
                val key = if (row.str("slot") in setOf("system", "tools"))
                    listOf(row.str("slot"), row.str("role"), row.str("wire"), row.str("title"), ref.str("source"), ref.str("name"))
                else null
                val title = if (key != null) row.str("title").orEmpty().take(250)
                    else ref.text("toolName")?.take(120) ?: if (row.str("category") == "reasoning") "Reasoning" else "Message"
                Part(i, row.str("role").orEmpty(), title, row.count("tokens"), row.str("wire").orEmpty().take(150), key)
            }
            val preview = reveal?.let {
                require(it.identity != null && parts.getOrNull(it.index)?.identity == it.identity) { "Prompt changed" }
                rows[it.index].asJsonObject.str("text")
            }
            return Index(through, if (data.str("source") == "live") "Live" else "Estimated", parts, preview)
        }

        fun workspaceFile(root: Path, label: String): Path? = runCatching {
            val path = root.resolve(label).normalize()
            require(root.isAbsolute && path.startsWith(root) && path != root)
            val real = path.toRealPath()
            real.takeIf { it.startsWith(root.toRealPath()) && Files.isRegularFile(it) }
        }.getOrNull()
    }
}
