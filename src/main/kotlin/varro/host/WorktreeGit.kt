package varro.host

import java.nio.file.Path
import java.util.concurrent.CancellationException

/** One uncommitted path, relative to the folder it was read from. [previous] is a renamed file's old path. */
internal data class WorktreeChange(val code: String, val path: String, val previous: String? = null) {
    /** Conflicts with one deleted side (DU, UD) normally keep the other version on disk. */
    val deleted: Boolean get() = code == "D " || code == "DD" || (code[1] == 'D' && code != "UD")
    val added: Boolean get() = code == "??" || 'A' in code
}

/** The files offered by Find File. [changed] maps a listed path to its "New" or "Modified" label. */
internal class WorktreeListing(val files: List<String>, val changed: Map<String, String>)

/** Reads a worktree outside the open project straight from Git, which the IDE's own index does not cover. */
internal object WorktreeGit {
    private const val MAX_LIST_BYTES = 64 * 1024 * 1024

    /** Null when Git cannot list the folder. Ignored files are left out. */
    fun list(root: Path, check: () -> Unit = {}): WorktreeListing? {
        val names = attempt {
            WalkthroughGit.git(root.toString(), check, MAX_LIST_BYTES, "ls-files", "--cached", "--others", "--exclude-standard", "-z", "--", ".")
        } ?: return null
        // Status only adds the changed group, so a failed read still lists the files.
        val changes = attempt { changes(root, check) }.orEmpty()
        // An unstaged rename leaves its old path in the index.
        val deleted = changes.filter { it.deleted && it.code != "D " }.mapTo(hashSetOf()) { it.path } +
            changes.filter { it.code[1] == 'R' }.mapNotNull { it.previous }
        val files = names.splitToSequence('\u0000').filter { it.isNotEmpty() && !it.endsWith('/') && it !in deleted }
            .distinct().sortedWith(ORDER).toList()
        val present = files.toHashSet()
        return WorktreeListing(files, changes.filter { !it.deleted && it.path in present }
            .sortedWith(compareBy(ORDER) { it.path }).associate { it.path to if (it.added) "New" else "Modified" })
    }

    fun changes(root: Path, check: () -> Unit = {}): List<WorktreeChange> {
        // Status names paths from the top of the checkout, while listings are relative to the folder.
        val prefix = WalkthroughGit.git(root.toString(), check, 64 * 1024, "rev-parse", "--show-prefix").removeSuffix("\n")
        return parse(WalkthroughGit.git(root.toString(), check, MAX_LIST_BYTES, "--no-optional-locks", "status", "--porcelain=v1", "-z",
            "--untracked-files=all", "--", "."), prefix)
    }

    /** A file's committed contents, or null when `HEAD` does not have it. */
    fun committed(root: Path, path: String, check: () -> Unit = {}): ByteArray? =
        attempt { WalkthroughGit.gitBytes(root.toString(), check, WalkthroughGit.MAX_DIFF_BYTES, "show", "HEAD:./$path") }

    fun parse(output: String, prefix: String = ""): List<WorktreeChange> {
        val records = output.split('\u0000')
        val changes = mutableListOf<WorktreeChange>()
        var index = 0
        while (index < records.size) {
            val record = records[index++]
            if (record.length < 4) continue
            val code = record.take(2)
            val previous = if ('R' in code || 'C' in code) records.getOrNull(index++)?.removePrefix(prefix) else null
            val path = record.substring(3).removePrefix(prefix)
            if (path.isEmpty() || path.endsWith('/')) continue
            changes += WorktreeChange(code, path, previous)
        }
        return changes
    }

    private val ORDER = String.CASE_INSENSITIVE_ORDER.then(naturalOrder())

    private fun <T> attempt(read: () -> T): T? = try { read() }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { null }
}
