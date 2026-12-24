package varro.host

import com.google.gson.JsonElement
import com.intellij.openapi.util.io.NioFiles
import varro.protocol.asArrayOrNull
import varro.protocol.asObjectOrNull
import varro.protocol.str
import varro.protocol.text
import java.awt.Desktop
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path

/**
 * Confirms and deletes a skill from the paths OpenCode itself reports, never from a path sent by
 * a page. Port of upstream `skill-deletion.ts`.
 */
internal class SkillDeletion(
    private val roots: List<Path>,
    private val home: Path = Path.of(System.getProperty("user.home")),
    private val trash: (Path) -> Unit = ::moveToTrash,
    private val confirm: (title: String, message: String, action: String) -> Boolean,
) {
    private data class Skill(val id: String, val path: String)
    data class Target(val path: Path, val folder: Boolean)

    /** False when the user cancels. */
    fun delete(id: String, response: JsonElement?): Boolean {
        val skills = response.asArrayOrNull()?.toList().orEmpty().mapNotNull { value ->
            // V2 skills have an ID and path; V1 skills are identified by name and location.
            val skill = value.asObjectOrNull()
            Skill(skill.text("id") ?: skill.text("name") ?: return@mapNotNull null,
                skill.str("path") ?: skill.str("location") ?: return@mapNotNull null)
        }
        val skill = skills.firstOrNull { it.id == id } ?: error("Skill $id is no longer available. Reopen Skill settings.")
        // Built-in and MCP skills report virtual locations such as skill:// or <built-in>.
        val path = local(skill.path) ?: error("Skill $id has no local file. A plugin, an MCP server, or OpenCode adds it.")
        check(!DOWNLOADED.containsMatchIn(skill.path)) {
            "OpenCode downloads skill $id automatically. Remove its URL or plugin from your OpenCode config instead."
        }
        val target = target(path, skills.mapNotNull { local(it.path) }.filter { it != path })
        check(Files.exists(target.path, LinkOption.NOFOLLOW_LINKS)) { "Skill $id no longer exists at ${target.path}." }
        if (!confirm("Delete Skill", "Delete the skill \"$id\"?\n\nMoves this ${if (target.folder) "folder and everything in it" else "file"} " +
            "to the Trash:\n${target.path}", "Move to Trash")) return false
        try { trash(target.path) }
        catch (failure: Exception) {
            // Not every system has a Trash. Deleting for good needs its own confirmation.
            if (!confirm("Delete Skill Permanently", "Could not move the skill \"$id\" to the Trash. Delete it permanently?\n\n" +
                "${target.path}\n\nThis cannot be undone.\n\n${failure.message ?: failure}", "Delete Permanently")) return false
            // Links inside the folder are removed without following them.
            NioFiles.deleteRecursively(target.path)
        }
        return true
    }

    /**
     * The skill's folder, or only its Markdown file when that folder holds more than this skill:
     * a flat `skills/name.md`, a skills root, or a folder around a project, the home folder, or
     * another skill.
     */
    fun target(path: Path, others: List<Path>): Target {
        val folder = path.parent
        val dedicated = folder?.fileName != null && path.fileName.toString() == "SKILL.md" &&
            folder.fileName.toString().lowercase() !in setOf("skill", "skills") &&
            (roots + home + others).none { varro.server.WorkspacePaths.relativeWithin(it.toString(), folder.toString()) != null }
        return if (dedicated) Target(folder, true) else Target(path, false)
    }

    private fun local(path: String): Path? = runCatching { Path.of(path) }.getOrNull()?.takeIf { it.isAbsolute }?.normalize()

    companion object {
        private val DOWNLOADED = Regex("[\\\\/](?:\\.cache|caches?)[\\\\/]opencode[\\\\/]", RegexOption.IGNORE_CASE)

        private fun moveToTrash(path: Path) {
            check(Desktop.isDesktopSupported() && Desktop.getDesktop().isSupported(Desktop.Action.MOVE_TO_TRASH)) {
                "This system does not provide a Trash."
            }
            check(Desktop.getDesktop().moveToTrash(path.toFile())) { "The system did not move it." }
        }
    }
}
