package varro.server

import com.intellij.openapi.diagnostic.logger
import varro.host.ProjectPermissionConfig
import varro.protocol.Json
import varro.protocol.asObjectOrNull
import varro.protocol.obj
import varro.store.JsonJournal
import java.nio.file.Files
import java.nio.file.Path

/** Process-owned config, never written into the user's global or project configuration. */
internal class AskAgentConfig(
    private val environment: Map<String, String>,
    private val workspaceCwd: () -> String?,
    private val home: Path = Path.of(System.getProperty("user.home")),
    private val tempDirectory: Path = Path.of(System.getProperty("java.io.tmpdir")),
) : AutoCloseable {
    private val log = logger<AskAgentConfig>()
    private var path: Path? = null
    private var content: String? = null
    private var v2 = false
    private val webSearch = WebSearchPreference(environment, workspaceCwd, home)
    internal val ownedPath: Path? @Synchronized get() = path
    @Synchronized fun shouldRestoreAsk(): Boolean = environment["OPENCODE_CONFIG"].isNullOrBlank() && !hasConfiguredAsk()

    @Synchronized fun prepare(enabled: Boolean, v2: Boolean = false): Map<String, String> {
        close()
        this.v2 = v2
        if (!environment["OPENCODE_CONFIG"].isNullOrBlank()) {
            log.info("Preserving caller-provided OPENCODE_CONFIG; Varro's Ask agent is not injected")
            return emptyMap()
        }
        // Keep a file even when disabled, so enabling Ask does not require a server restart.
        val directory = Files.createTempDirectory(tempDirectory, "varro-opencode-config-")
        path = directory.resolve("opencode.json")
        try {
            rewrite(enabled)
            return mapOf("OPENCODE_CONFIG" to path.toString())
        } catch (failure: Exception) {
            close()
            throw failure
        }
    }

    /** Returns true only when the running server needs to reload its config. */
    @Synchronized fun rewrite(enabled: Boolean): Boolean {
        val file = path ?: return false
        val config = Json.obj()
        // V2 owns its rejection behavior and ignores this legacy option.
        if (!v2) config.add("experimental", Json.obj("continue_loop_on_deny" to true))
        if (enabled && !hasConfiguredAsk()) config.add("agent", Json.obj("ask" to definition()))
        if (v2 && webSearch.useRandomDefault()) config.add("websearch", Json.obj("provider" to "random"))
        val next = Json.stringify(config)
        check(!Files.isSymbolicLink(file) && !Files.isSymbolicLink(file.parent)) { "Managed runtime configuration was replaced by a symbolic link" }
        if (next == content && Files.isRegularFile(file, java.nio.file.LinkOption.NOFOLLOW_LINKS)) return false
        JsonJournal(file).write(config)
        content = next
        return true
    }

    private fun hasConfiguredAsk(): Boolean {
        environment["OPENCODE_CONFIG_CONTENT"]?.takeIf(String::isNotBlank)?.let {
            if (containsAsk(it)) return true
        }
        val global = environment["XDG_CONFIG_HOME"]?.takeIf(String::isNotBlank)?.let(Path::of)
            ?.resolve("opencode") ?: home.resolve(".config/opencode")
        val directories = linkedSetOf(global)
        val agentDirectories = linkedSetOf(global)
        environment["OPENCODE_CONFIG_DIR"]?.takeIf(String::isNotBlank)?.let {
            directories.add(Path.of(it))
            agentDirectories.add(Path.of(it))
        }
        var workspace = workspaceCwd()?.let { Path.of(it).toAbsolutePath().normalize() }
        while (workspace != null) {
            directories.add(workspace)
            directories.add(workspace.resolve(".opencode"))
            agentDirectories.add(workspace.resolve(".opencode"))
            if (Files.exists(workspace.resolve(".git"))) break
            workspace = workspace.parent
        }
        return directories.any { directory ->
            try {
                val names = if (directory == global) listOf("config.json", "opencode.json", "opencode.jsonc")
                    else listOf("opencode.json", "opencode.jsonc")
                names.any { name ->
                    val file = directory.resolve(name)
                    Files.exists(file) && containsAsk(Files.readString(file))
                } || directory in agentDirectories && listOf("agent", "agents").any { name ->
                    val agents = directory.resolve(name)
                    Files.isDirectory(agents) && Files.newDirectoryStream(agents).use { entries ->
                        entries.any { it.fileName.toString().equals("ask.md", ignoreCase = true) }
                    }
                }
            } catch (failure: Exception) {
                log.warn("Could not inspect OpenCode config for an existing Ask agent in $directory", failure)
                true
            }
        }
    }

    @Synchronized override fun close() {
        val file = path ?: return
        Files.deleteIfExists(file)
        Files.deleteIfExists(file.parent.resolve("owner.json"))
        Files.deleteIfExists(file.parent)
        path = null
        content = null
    }

    companion object {
        private fun containsAsk(raw: String): Boolean = runCatching {
            val config = Json.parseOrNull(ProjectPermissionConfig.stripJsonComments(raw)).asObjectOrNull()
            config == null || listOf("agent", "agents").any { key -> config.obj(key)?.keySet()?.any { it.equals("ask", ignoreCase = true) } == true }
        }.getOrDefault(true)

        internal fun definition() = Json.obj(
            // Not "read-only": the web requests that Ask may send can change remote data.
            "description" to "Answers questions and investigates the codebase without changing it",
            "mode" to "primary",
            "prompt" to "Answer questions about the codebase using read-only investigation. Explain findings directly and cite relevant files and lines. Do not modify files, run shell commands, delegate work, or perform external side effects. If the user asks you to edit or implement something, do not make changes. Suggest switching to the Build agent. When the user gives a URL and there is no webfetch tool, read the page with fetch() inside the execute tool instead of a browser or web search.",
            "permission" to Json.obj(
                "*" to "deny", "read" to "allow", "glob" to "allow", "grep" to "allow",
                "list" to "allow", "lsp" to "allow", "skill" to "allow", "webfetch" to "allow",
                "websearch" to "allow",
                // OpenCode 2.7.0 replaced the webfetch tool with fetch() inside Code Mode. Every call a script
                // makes still needs its own permission, so commands, edits and the OpenCode API stay denied.
                "execute" to "allow",
                // OpenCode tells the model not to call execute when no Code Mode tool is permitted. This
                // read-only search of the model catalog keeps one available, so fetch() gets used.
                "opencode_models" to "allow",
                // Varro recognizes this agent by its rules in this order, also when VS Code started the server.
                "question" to "allow",
            ),
        )
    }
}
