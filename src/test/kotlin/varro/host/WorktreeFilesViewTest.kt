package varro.host

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path

class WorktreeFilesViewTest {
    @get:Rule val temporary = TemporaryFolder()

    private fun names(files: List<WorktreeFile>) = files.map { it.toString() }
    private fun WorktreeTree.Node.names() = children().toList().map { (it as WorktreeTree.Node).file.toString() }

    @Test fun `folders come first and Git metadata stays hidden`() {
        val root = temporary.root.toPath()
        for (file in listOf(".git", "b.txt", "A.txt", ".env")) Files.writeString(root.resolve(file), "")
        for (folder in listOf("src", "docs")) Files.createDirectory(root.resolve(folder))
        val files = WorktreeTree.read(root)
        assertEquals(listOf("docs", "src", ".env", "A.txt", "b.txt"), names(files))
        assertEquals(listOf(true, true, false, false, false), files.map { it.directory })
        assertThrows(NoSuchFileException::class.java) { WorktreeTree.read(root.resolve("missing")) }
    }

    @Test fun `only changes in listed folders request a refresh`() {
        val root = temporary.root.toPath()
        val source = Files.createDirectory(root.resolve("src"))
        fun age(folder: Path) = Files.setLastModifiedTime(folder, java.nio.file.attribute.FileTime.fromMillis(1_000))
        age(source); age(root)
        val folders = ListedFolders()
        folders.read(root)
        assertFalse(folders.changed())
        Files.writeString(source.resolve("Main.kt"), "")
        assertFalse(folders.changed())
        age(source)
        folders.read(source)
        Files.writeString(source.resolve("Other.kt"), "")
        assertTrue(folders.changed())
        folders.read(source)
        assertFalse(folders.changed())
        // A removed folder counts once, then leaves with its parent's next listing.
        source.toFile().deleteRecursively()
        assertTrue(folders.changed())
        assertThrows(NoSuchFileException::class.java) { folders.read(source) }
        folders.read(root)
        assertFalse(folders.changed())
    }

    @Test fun `refreshing keeps open folders and lists only opened ones`() {
        val root = Path.of("/tree")
        val tree = WorktreeTree(root)
        fun file(name: String, directory: Boolean = false) = WorktreeFile(root.resolve(name), directory)
        assertTrue(tree.listed().isEmpty())
        tree.update(tree.root, listOf(file("docs", true), file("src", true), file("a.txt")))
        val src = tree.root.getChildAt(1) as WorktreeTree.Node
        tree.update(src, listOf(file("src/Main.kt")))
        assertEquals(listOf(tree.root, src), tree.listed())

        tree.update(tree.root, listOf(file("lib", true), file("src", true), file("a.txt"), file("b.txt")))
        assertEquals(listOf("lib", "src", "a.txt", "b.txt"), tree.root.names())
        assertSame(src, tree.root.getChildAt(1))
        assertEquals(listOf("Main.kt"), src.names())
        // Unread folders stay expandable, and files never are.
        assertFalse(tree.model.isLeaf(tree.root.getChildAt(0)))
        assertTrue(tree.model.isLeaf(tree.root.getChildAt(2)))

        // A folder replaced by a file of the same name is a different entry.
        tree.update(tree.root, listOf(file("src")))
        assertEquals(listOf("src"), tree.root.names())
        assertEquals(listOf(tree.root), tree.listed())
    }
}
