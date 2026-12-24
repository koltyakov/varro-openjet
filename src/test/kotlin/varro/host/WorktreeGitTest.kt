package varro.host

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files
import java.nio.file.Path

class WorktreeGitTest {
    @get:Rule val temporary = TemporaryFolder()
    private val root: Path by lazy { temporary.newFolder("tree").toPath() }
    private fun git(vararg command: String) {
        val process = ProcessBuilder(listOf("git", "-c", "user.name=Test", "-c", "user.email=test@example.com", "-c", "commit.gpgsign=false") + command)
            .directory(root.toFile()).redirectErrorStream(true)
        process.environment().putAll(mapOf("GIT_CONFIG_GLOBAL" to "/dev/null", "GIT_CONFIG_NOSYSTEM" to "1"))
        val running = process.start()
        val output = running.inputStream.readAllBytes().toString(Charsets.UTF_8)
        assertEquals(output, 0, running.waitFor())
    }
    private fun write(path: String, text: String) { root.resolve(path).also { Files.createDirectories(it.parent) }.let { Files.writeString(it, text) } }

    @Test fun `listing puts current changes apart and leaves out ignored and deleted files`() {
        git("init", "-q")
        write(".gitignore", "build/\n"); write("src/Kept.kt", "kept"); write("src/Edited.kt", "before"); write("src/Gone.kt", "gone")
        write("src/Старый.kt", "renamed contents\n".repeat(20)); write("staged gone.txt", "staged")
        git("add", "."); git("commit", "-qm", "base")
        write("src/Edited.kt", "after"); write("src/new file.kt", "new"); write("build/out.txt", "ignored")
        Files.delete(root.resolve("src/Gone.kt")); git("rm", "-q", "staged gone.txt"); git("mv", "src/Старый.kt", "src/Renamed.kt")

        val listing = WorktreeGit.list(root)!!
        assertEquals(listOf(".gitignore", "src/Edited.kt", "src/Kept.kt", "src/new file.kt", "src/Renamed.kt"), listing.files)
        assertEquals(mapOf("src/Edited.kt" to "Modified", "src/new file.kt" to "New", "src/Renamed.kt" to "Modified"), listing.changed)

        val changes = WorktreeGit.changes(root).associateBy { it.path }
        assertEquals("src/Старый.kt", changes.getValue("src/Renamed.kt").previous)
        assertTrue(changes.getValue("src/Gone.kt").deleted && changes.getValue("staged gone.txt").deleted)
        assertEquals("before", WorktreeGit.committed(root, "src/Edited.kt")!!.toString(Charsets.UTF_8))
        assertNull(WorktreeGit.committed(root, "src/new file.kt"))

        // A folder below the top of its checkout uses its own relative paths throughout.
        val nested = root.resolve("src")
        assertEquals(setOf("Edited.kt", "new file.kt", "Renamed.kt"), WorktreeGit.list(nested)!!.changed.keys)
        assertEquals("before", WorktreeGit.committed(nested, "Edited.kt")!!.toString(Charsets.UTF_8))
        assertNull(WorktreeGit.list(temporary.newFolder("plain").toPath()))
    }

    @Test fun `status records keep rename sources conflicts and restored files apart`() {
        val changes = WorktreeGit.parse(" R new.kt\u0000old.kt\u0000D  back.kt\u0000?? back.kt\u0000UD ours.kt\u0000DD both.kt\u0000AM added.kt\u0000?? module/\u0000")
        assertEquals(listOf("new.kt", "back.kt", "back.kt", "ours.kt", "both.kt", "added.kt"), changes.map { it.path })
        assertEquals("old.kt", changes.first().previous)
        assertEquals(listOf(false, true, false, false, true, false), changes.map { it.deleted })
        assertEquals(listOf(false, false, true, false, false, true), changes.map { it.added })
    }

    @Test fun `changed files rank above better matches elsewhere`() {
        val listing = WorktreeListing(listOf("docs/main.md", "main.kt", "src/domain.kt"), mapOf("src/domain.kt" to "Modified"))
        assertEquals(listOf("src/domain.kt", "docs/main.md", "main.kt"), WorktreeFilePicker.rank(listing, " "))
        assertEquals(listOf("src/domain.kt", "docs/main.md", "main.kt"), WorktreeFilePicker.rank(listing, "main"))
        assertTrue(WorktreeFilePicker.rank(listing, "absent").isEmpty())
        val large = WorktreeListing(List(5_000) { "file$it.kt" }, emptyMap())
        assertEquals(WorktreeFilePicker.LIMIT, WorktreeFilePicker.rank(large, "file").size)
    }
}
