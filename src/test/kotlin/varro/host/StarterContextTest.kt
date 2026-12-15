package varro.host

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import varro.protocol.*

class StarterContextTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun `only workspace roots expose markers and nullable branch fields survive the bridge`() {
        val root = temporary.newFolder()
        val roots = listOf(root.path)
        assertNull(StarterContext.select(Json.obj("path" to root.parent), roots))
        assertNull(StarterContext.select(Json.obj("path" to root.path, "watchId" to -1), roots))
        root.resolve("README.md").createNewFile()
        val selection = StarterContext.select(Json.obj("path" to root.path, "watchId" to 9), roots)!!
        val empty = selection.snapshot(false)
        assertEquals(true, empty.bool("empty"))
        val wire = Json.parse(Json.stringifyMessage(Json.message("starters/update", empty))).asJsonObject.obj("payload")!!
        assertTrue(wire.get("branch").isJsonNull && wire.get("defaultBranch").isJsonNull)
        assertEquals(9, wire.int("watchId"))
        root.resolve("secret.txt").createNewFile()
        root.resolve("build.gradle.kts").createNewFile()
        val project = selection.snapshot(false)
        assertEquals(false, project.bool("empty"))
        assertEquals(listOf("build.gradle.kts"), project.arr("manifests")!!.strings())
        assertFalse(project.toString().contains("secret"))
    }

    @Test fun `git changes are scoped to a nested root and never probe the requested file`() {
        val repo = temporary.newFolder()
        fun git(vararg args: String) {
            val child = ProcessBuilder(listOf("git") + args).directory(repo)
                .apply { environment().keys.removeIf { it.startsWith("GIT_", true) } }.start()
            assertEquals(child.errorStream.bufferedReader().readText(), 0, child.waitFor())
        }
        git("init", "-b", "topic")
        val folder = repo.resolve("app").apply { mkdir() }
        val file = folder.resolve("with space.kt").apply { writeText("a") }
        git("add", "app")
        repo.resolve("other").createNewFile()
        fun select(path: String) = StarterContext.select(Json.obj("path" to folder.path, "filePath" to path), listOf(folder.path))!!
        val selection = select(file.path)
        assertEquals(false, selection.snapshot(false).bool("changed"))
        val staged = selection.snapshot(true)
        assertEquals("topic", staged.str("branch"))
        assertEquals("staged", staged.str("changeKind"))
        assertEquals("changed", staged.str("fileStatus"))
        file.appendText("b")
        val mixed = select(repo.resolve("other").path).snapshot(true)
        assertEquals("mixed", mixed.str("changeKind"))
        assertFalse(mixed.has("fileStatus"))
    }
}
