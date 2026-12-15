package varro.host

import com.google.gson.JsonObject
import com.intellij.ide.trustedProjects.TrustedProjects
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.openapi.vfs.newvfs.BulkFileListener
import com.intellij.openapi.vfs.newvfs.events.VFileEvent
import com.intellij.util.concurrency.AppExecutorUtil
import com.intellij.util.messages.MessageBusConnection
import varro.protocol.*
import varro.server.WorkspacePaths
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/** One subscription per empty chat. The renderer selects a known root, never a directory to read. */
internal class StarterWatch(private val project: Project, private val post: (JsonObject) -> Unit) : AutoCloseable {
    private var connection: MessageBusConnection? = null
    private var disposed = false
    private var pending: ScheduledFuture<*>? = null
    private var generation = 0L
    private var last: JsonObject? = null

    @Synchronized fun watch(payload: JsonObject?, roots: () -> List<String>) {
        if (disposed) return
        reset()
        val selection = StarterContext.select(payload, roots()) ?: return
        val subscription = ApplicationManager.getApplication().messageBus.connect()
        connection = subscription
        subscription.subscribe(VirtualFileManager.VFS_CHANGES, object : BulkFileListener {
            override fun after(events: List<VFileEvent>) {
                if (events.any { event ->
                    event.path.startsWith(selection.root + "/") ||
                        ("/.git/" in event.path && selection.root.startsWith(event.path.substringBefore("/.git/") + "/"))
                }) {
                    schedule(selection, subscription, roots, 150)
                }
            }
        })
        schedule(selection, subscription, roots, 0)
    }

    @Synchronized private fun schedule(selection: StarterContext, subscription: MessageBusConnection,
                                       roots: () -> List<String>, delay: Long) {
        if (connection !== subscription) return
        pending?.cancel(true)
        val version = ++generation
        pending = AppExecutorUtil.getAppScheduledExecutorService().schedule(scan@{
            if (project.isDisposed || selection.root !in roots()) return@scan
            val snapshot = selection.snapshot(TrustedProjects.isProjectTrusted(project))
            synchronized(this) {
                if (version != generation || snapshot == last || project.isDisposed) return@synchronized
                val discovery = last != null && last.text("branch") == null && snapshot.text("branch") != null
                last = snapshot
                post(if (discovery) snapshot.deepCopy().apply { addProperty("discovery", true) } else snapshot)
            }
        }, delay, TimeUnit.MILLISECONDS)
    }

    @Synchronized override fun close() {
        disposed = true
        reset()
    }

    @Synchronized fun reset() {
        generation++
        connection?.disconnect()
        connection = null
        pending?.cancel(true)
        pending = null
        last = null
    }
}

internal class StarterContext private constructor(val root: String, private val path: String, private val watchId: Long?,
                                                 private val file: String?) {
    fun snapshot(trusted: Boolean): JsonObject {
        val result = Json.obj("path" to path, "empty" to false, "changed" to false, "branch" to null, "defaultBranch" to null)
        watchId?.let { result.addProperty("watchId", it) }
        runCatching {
            val names = Files.newDirectoryStream(Path.of(root)).use { entries -> entries.map { it.fileName.toString() } }
            result.addProperty("empty", names.all(METADATA::matches))
            val markers = names.filter { it in MARKERS }.sorted()
            if (markers.isNotEmpty()) result.add("manifests", Json.array(markers))
        }
        if (trusted && !Thread.currentThread().isInterrupted) runCatching { gitSnapshot(result) }
        return result
    }

    private fun gitSnapshot(result: JsonObject) {
        val status = git("status", "--porcelain=v2", "--branch", "--no-renames", "-z", "-uall", "--", ".") ?: return
        val records = status.split('\u0000')
        val branch = records.firstOrNull { it.startsWith("# branch.head ") }?.removePrefix("# branch.head ")
            ?.takeUnless { it.startsWith('(') }
        result.addProperty("branch", branch)
        // Porcelain paths are relative to the repository, even for a nested workspace folder.
        val target = file?.let { name -> git("rev-parse", "--show-prefix")?.trimEnd('\r', '\n')?.plus(name) }
        var staged = false
        var unstaged = false
        var conflicts = false
        for (record in records) {
            val name = when {
                record.startsWith("1 ") -> {
                    staged = staged || record[2] != '.'
                    unstaged = unstaged || record[3] != '.'
                    record.split(' ', limit = 9).last()
                }
                record.startsWith("u ") -> { conflicts = true; record.split(' ', limit = 11).last() }
                record.startsWith("? ") -> { unstaged = true; record.drop(2) }
                else -> continue
            }
            if (target != null && WorkspacePaths.isSame("$root/$target", "$root/$name")) {
                result.addProperty("fileStatus", if (record.startsWith("u ")) "conflict" else "changed")
            }
        }
        result.addProperty("changed", staged || unstaged || conflicts)
        when {
            conflicts -> result.addProperty("changeKind", "conflicts")
            staged -> result.addProperty("changeKind", if (unstaged) "mixed" else "staged")
        }
        if (branch == null) return
        val remotes = git("remote")?.lines()?.filter(String::isNotBlank).orEmpty()
        val upstream = records.firstOrNull { it.startsWith("# branch.upstream ") }?.removePrefix("# branch.upstream ")
        val remote = remotes.firstOrNull { it == "origin" } ?: remotes.firstOrNull { upstream?.startsWith("$it/") == true }
            ?: remotes.firstOrNull() ?: return
        val prefix = "refs/remotes/$remote/"
        val head = git("symbolic-ref", "--quiet", "${prefix}HEAD")?.trim() ?: return
        if (head.startsWith(prefix)) result.addProperty("defaultBranch", head.removePrefix(prefix))
    }

    private fun git(vararg args: String): String? {
        val process = ProcessBuilder(listOf("git", "--no-optional-locks", "-c", "core.fsmonitor=false") + args)
            .directory(Path.of(root).toFile()).redirectError(ProcessBuilder.Redirect.DISCARD)
            .apply { environment().keys.removeIf { it.startsWith("GIT_", true) } }.start()
        val limit = 4 * 1024 * 1024
        val output = java.util.concurrent.FutureTask { process.inputStream.use { it.readNBytes(limit + 1) } }
        Thread.startVirtualThread(output)
        return try {
            if (!process.waitFor(2, TimeUnit.SECONDS) || process.exitValue() != 0) return null
            output.get(1, TimeUnit.SECONDS).takeIf { it.size <= limit }?.toString(Charsets.UTF_8)
        } finally {
            process.destroyForcibly()
            output.cancel(true)
        }
    }

    companion object {
        private val METADATA = Regex("""\.git|\.vscode|\.idea|\.DS_Store|Thumbs\.db|\.gitignore|\.gitattributes|\.editorconfig|(?:readme|licen[cs]e)(?:\..*)?""", RegexOption.IGNORE_CASE)
        private val MARKERS = setOf("package.json", "package-lock.json", "pnpm-lock.yaml", "bun.lock", "bun.lockb",
            "yarn.lock", "uv.lock", "pyproject.toml", "requirements.txt", "Cargo.toml", "go.mod", "Gemfile", "pom.xml",
            "build.gradle", "build.gradle.kts", "composer.json", "Package.swift", "pubspec.yaml", "CMakeLists.txt",
            "Makefile", "Dockerfile", "global.json")

        fun select(payload: JsonObject?, roots: List<String>): StarterContext? {
            val path = payload.text("path")?.takeIf { it.length <= 4096 } ?: return null
            val root = roots.firstOrNull { WorkspacePaths.isSame(it, path) } ?: return null
            val id = payload.num("watchId")
            if (payload!!.has("watchId") && (id == null || id !in 0.0..9007199254740991.0 || id % 1 != 0.0)) return null
            val file = payload.text("filePath")?.takeIf { it.length <= 4096 }
            if (payload.has("filePath") && file == null) return null
            return StarterContext(root, path, id?.toLong(), WorkspacePaths.relativeWithin(file, root))
        }
    }
}
