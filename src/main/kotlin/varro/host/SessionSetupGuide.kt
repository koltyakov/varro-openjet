package varro.host

import com.google.gson.JsonObject
import varro.protocol.Json
import varro.protocol.obj
import varro.protocol.str
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap

/** All views of a project observe the same session create, list and reload responses. */
internal class SessionSetupGuides {
    private val guides = ConcurrentHashMap<Pair<String, String>, SessionSetupGuide>()

    fun observe(server: String, session: JsonObject) {
        val id = session.str("id") ?: return
        val metadata = session.obj("metadata") ?: return
        val guide = SessionSetupGuide.from(metadata)
        if (guide == null) guides.remove(server to id) else guides[server to id] = guide
    }

    fun prompt(server: String, id: String, directory: String?, globalDirectory: () -> Path): String =
        directory?.let { guides[server to id]?.prompt(it, globalDirectory) }.orEmpty()
}

/** Installation guidance for chats created by the MCP and skill settings panels. */
internal class SessionSetupGuide private constructor(private val kind: String, private val global: Boolean) {
    companion object {
        fun from(metadata: JsonObject?): SessionSetupGuide? {
            val setup = metadata.obj("varro").obj("setup")
            val kind = setup.str("kind") ?: return null
            val scope = setup.str("scope")
            if (kind !in setOf("mcp", "skill") || scope !in setOf("project", "global")) return null
            return SessionSetupGuide(kind, scope == "global")
        }
    }

    fun prompt(directory: String, globalDirectory: () -> Path): String {
        val scope = if (global) "globally, for every project that does not override it"
            else "for this project only (${Json.stringify(directory)})"
        val target = if (global) globalDirectory() else Path.of(directory)
        val instructions = if (kind == "mcp") {
            val config = if (global) "the global OpenCode config in ${Json.stringify(target.toString())} (opencode.jsonc, opencode.json, or config.json, whichever exists; create opencode.json if none does)"
                else "the project OpenCode config at the project root ${Json.stringify(directory)} (opencode.jsonc or opencode.json, whichever exists; create opencode.json if neither does)"
            listOf(
                "Session goal: the user started this chat from Varro's MCP settings to install a new MCP server $scope. Walk the user through the installation until the server is configured.",
                "Work out which server the user wants and how it runs: a local command or a remote URL, its arguments, environment variables, headers, and authentication.",
                """Install target: $config. Add the server under the MCP section, matching the structure already used in that file (for example mcp or mcp.servers). Local servers use {"type": "local", "command": [...], "environment": {...}}; remote servers use {"type": "remote", "url": "...", "headers": {...}}. Reference secrets as {env:NAME}.""",
                "Do not replace or remove existing MCP entries without the user confirming it. Preserve comments and formatting in JSONC files.",
            )
        } else {
            val skills = (if (global) target else target.resolve(".opencode")).resolve("skills")
            listOf(
                "Session goal: the user started this chat from Varro's skill settings to install a new agent skill $scope. Walk the user through the installation until the skill is in place.",
                "Work out what the skill should do and where it comes from: an existing skill in a repository or URL, or a new skill written from the description.",
                "Install target: ${Json.stringify(skills.toString())}, as <skill-name>/SKILL.md. A skill is a folder with a SKILL.md file that starts with YAML frontmatter containing name (lowercase and hyphenated, matching the folder name) and description (what the skill does and when to use it), followed by Markdown instructions. Supporting files can sit beside SKILL.md.",
                "Do not overwrite an existing skill with the same name without the user confirming it. Review third-party skill content before installing it and point out instructions or scripts that run commands or access the network.",
            )
        }
        val verification = if (kind == "mcp") "Tell the user the server appears in Varro's MCP settings and in the MCP picker, where servers that need OAuth are signed in."
            else "Tell the user the skill appears in Varro's skill settings, where it can be turned on or off."
        return (instructions + listOf(
            "If the request does not give enough context to install it correctly, ask concise questions before changing anything, and ask one round of questions at a time. Prefer the official documentation of what is being installed.",
            "Explain each step briefly before taking it. Ask before running installers, downloading third-party code, or changing anything outside the install target.",
            "Never write secret values such as tokens or passwords into files. Explain where the user should set them instead.",
            "When the installation is finished, summarize what changed, where, and how the user can verify it.",
            verification,
        )).joinToString("\n\n")
    }
}
