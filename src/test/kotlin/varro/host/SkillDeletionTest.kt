package varro.host

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import varro.protocol.Json
import java.nio.file.Files
import java.nio.file.Path

class SkillDeletionTest {
    @get:Rule val temporary = TemporaryFolder()
    private val base by lazy { temporary.root.toPath().toRealPath() }
    private fun skill(path: String): Path = base.resolve(path).also { Files.createDirectories(it.parent); Files.writeString(it, "skill") }
    private fun listed(vararg skills: Pair<String, Any>) = Json.toElement(skills.map { (id, path) -> Json.obj("id" to id, "path" to path.toString()) })
    private val asked = mutableListOf<String>()
    private val trashed = mutableListOf<Path>()
    private fun deletion(answers: List<Boolean> = listOf(true), roots: List<Path> = emptyList(), trash: (Path) -> Unit = { trashed.add(it) }): SkillDeletion {
        val replies = answers.iterator()
        return SkillDeletion(roots, base.resolve("home"), trash) { _, message, _ -> asked += message; replies.next() }
    }

    @Test fun `a dedicated folder is moved to the Trash only after confirmation`() {
        val review = skill("skills/review/SKILL.md")
        assertFalse(deletion(listOf(false)).delete("review", listed("review" to review)))
        assertTrue(trashed.isEmpty())
        assertTrue(deletion().delete("review", listed("review" to review)))
        assertEquals(listOf(review.parent), trashed)
        assertTrue(asked.all { it.contains(review.parent.toString()) && it.contains("folder and everything in it") })
    }

    @Test fun `only the file is deleted when its folder holds more than the skill`() {
        val flat = skill("skills/notes.md")
        val root = skill("other/skills/SKILL.md")
        val outer = skill("pack/SKILL.md"); val inner = skill("pack/inner/SKILL.md")
        val project = skill("work/SKILL.md"); Files.createDirectories(base.resolve("work/app"))
        val deletion = deletion(roots = listOf(base.resolve("work/app")))
        assertEquals(SkillDeletion.Target(flat, false), deletion.target(flat, emptyList()))
        assertEquals(SkillDeletion.Target(root, false), deletion.target(root, emptyList()))
        assertEquals(SkillDeletion.Target(outer, false), deletion.target(outer, listOf(inner)))
        assertEquals(SkillDeletion.Target(inner.parent, true), deletion.target(inner, listOf(outer)))
        assertEquals(SkillDeletion.Target(project, false), deletion.target(project, emptyList()))
        assertEquals(SkillDeletion.Target(skill("SKILL.md"), false), deletion.target(base.resolve("SKILL.md"), emptyList()))
    }

    @Test fun `virtual downloaded unknown and missing skills are refused before asking`() {
        for ((path, reason) in listOf("skill://docs/review" to "no local file", "<built-in>" to "no local file",
            base.resolve(".cache/opencode/skills/review/SKILL.md").toString() to "downloads", base.resolve("gone/SKILL.md").toString() to "no longer exists")) {
            val failure = assertThrows(IllegalStateException::class.java) { deletion().delete("review", listed("review" to path)) }
            assertTrue(failure.message, failure.message!!.contains(reason))
        }
        assertThrows(IllegalStateException::class.java) { deletion().delete("absent", listed("review" to skill("a/SKILL.md"))) }
        assertTrue(asked.isEmpty() && trashed.isEmpty())
    }

    @Test fun `permanent deletion needs its own confirmation and does not follow links`() {
        val review = skill("skills/review/SKILL.md")
        val outside = skill("outside/keep.txt")
        Files.createSymbolicLink(review.resolveSibling("link"), outside.parent)
        val legacy = Json.toElement(listOf(Json.obj("name" to "review", "location" to review.toString())))
        assertFalse(deletion(listOf(true, false)) { error("no Trash here") }.delete("review", legacy))
        assertTrue(Files.exists(review))
        assertTrue(asked.last().contains("cannot be undone") && asked.last().contains("no Trash here"))
        assertTrue(deletion(listOf(true, true)) { error("no Trash here") }.delete("review", legacy))
        assertFalse(Files.exists(review.parent))
        assertTrue(Files.exists(outside))
    }
}
