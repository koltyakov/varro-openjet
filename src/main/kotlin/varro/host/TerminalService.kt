package varro.host

import com.google.gson.JsonObject
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.guessProjectDir
import varro.protocol.Json
import java.util.concurrent.atomic.AtomicReference

/**
 * Runs OpenCode setup commands in the IDE terminal and tracks terminal selection.
 *
 * Port of the terminal parts of `context-provider.ts` and
 * `sidebar-provider-actions.ts`.
 *
 * The command allowlist is the important part. Upstream restricts
 * `terminal/run` to commands Varro itself authors - the auth flows plus the
 * install and update commands offered by the server-status recovery states - so
 * a compromised webview cannot run arbitrary shell text in the user's terminal.
 * That restriction is reproduced exactly here.
 */
class TerminalService(private val project: Project) {

    private val log = logger<TerminalService>()

    /** Last captured terminal selection, offered to the composer as context. */
    private val selection = AtomicReference<JsonObject?>(null)

    fun currentSelection(): JsonObject? = selection.get()

    fun setSelection(text: String, terminalName: String) {
        selection.set(
            if (text.isBlank()) null else Json.obj("text" to text, "terminalName" to terminalName),
        )
    }

    fun clearSelection() = selection.set(null)

    fun showInstallTerminal(onClosed: () -> Unit) {
        ApplicationManager.getApplication().invokeLater {
            if (project.isDisposed) return@invokeLater
            val terminal = com.intellij.openapi.wm.ToolWindowManager.getInstance(project).getToolWindow("Terminal")
            val manager = terminal?.contentManager
            val tab = manager?.contents?.lastOrNull { it.displayName == "OpenCode Install" }
            if (tab == null) onClosed() else {
                manager.setSelectedContent(tab)
                terminal.activate(null)
            }
        }
    }

    /** Read open terminal buffers on the EDT. Unsupported terminal engines leave the paste as text. */
    fun matchCopiedText(text: String): JsonObject? = runCatching {
        val manager = org.jetbrains.plugins.terminal.TerminalToolWindowManager.getInstance(project)
        manager.terminalWidgets.sortedByDescending { it.hasFocus() }.firstOrNull { widget ->
            runCatching { matchesOutput(text, widget.getText().takeLast(256 * 1024).toString()) }.getOrDefault(false)
        }?.let { widget ->
            Json.obj("type" to "terminal", "selection" to Json.obj(
                "text" to text, "terminalName" to widget.terminalTitle.buildTitle(),
            ))
        }
    }.getOrNull()

    /**
     * Runs a command the *webview* asked for. Only the allowlist below is
     * accepted, so a compromised webview cannot put arbitrary shell text in front
     * of the user.
     */
    fun run(command: String, title: String) {
        if (command !in ALLOWED_COMMANDS) {
            log.warn("Refusing to run a terminal command outside the allowlist: $command")
            return
        }
        runTrusted(command, title)
    }

    /**
     * Runs a command the *host* composed from validated inputs, such as handing a
     * session to the OpenCode TUI. The allowlist does not apply because the
     * command text never came from the webview - but every caller is still
     * responsible for validating whatever it interpolates.
     */
    fun runTrusted(command: String, title: String) {
        ApplicationManager.getApplication().invokeLater {
            val workingDirectory = project.guessProjectDir()?.path ?: project.basePath
            val opened = runCatching {
                val manager = org.jetbrains.plugins.terminal.TerminalToolWindowManager.getInstance(project)
                // Keep the public legacy API for 252 support. The equivalent
                // createNewSession(String, String, List, boolean, boolean) overload
                // exists in 252-262 but is @ApiStatus.Internal. The documented
                // reworked-terminal API starts in 253, so it cannot replace this
                // call across our supported range. The verifier reports deprecation.
                @Suppress("DEPRECATION")
                val widget = manager.createShellWidget(workingDirectory, title, true, true)
                widget.sendCommandToExecute(command)
                true
            }.getOrElse { failure ->
                log.warn("Failed to open the IDE terminal for `$command`", failure)
                false
            }

            if (!opened) {
                // The terminal plugin is optional and can be disabled. Copying the
                // command is a usable fallback: the user can paste it anywhere.
                com.intellij.openapi.ide.CopyPasteManager.getInstance()
                    .setContents(java.awt.datatransfer.StringSelection(command))
                com.intellij.notification.NotificationGroupManager.getInstance()
                    .getNotificationGroup(VarroProjectService.NOTIFICATION_GROUP)
                    .createNotification(
                        "Varro",
                        "The IDE terminal is unavailable. `$command` was copied to the clipboard.",
                        com.intellij.notification.NotificationType.INFORMATION,
                    )
                    .notify(project)
            }
        }
    }

    /** Opens a focused shell in [directory] and reports failure to the caller. */
    fun openIn(directory: String) {
        check(isAvailable()) { "The IDE terminal is unavailable. Enable the Terminal plugin and try again." }
        check(java.nio.file.Files.isDirectory(java.nio.file.Path.of(directory))) { "The conversation's folder is not available on this computer." }
        ApplicationManager.getApplication().invokeAndWait {
            check(!project.isDisposed) { "Project is closed" }
            val title = java.nio.file.Path.of(directory).fileName?.toString() ?: directory
            // See runTrusted for why this uses the legacy API.
            @Suppress("DEPRECATION")
            org.jetbrains.plugins.terminal.TerminalToolWindowManager.getInstance(project).createShellWidget(directory, title, true, true)
        }
    }

    companion object {
        /** The terminal plugin is optional and can be disabled. */
        fun isAvailable(): Boolean = runCatching {
            Class.forName("org.jetbrains.plugins.terminal.TerminalToolWindowManager", false, TerminalService::class.java.classLoader)
        }.isSuccess

        internal fun matchesOutput(text: String, output: String): Boolean {
            val lines = text.split(Regex("\r\n|\r|\n")).map(String::trim).filter(String::isNotEmpty)
            if (lines.isEmpty()) return false
            val normalized = output.split(Regex("\r\n|\r|\n")).map(String::trimEnd)
            return if (lines.size == 1) normalized.any { it.trim() == lines.single() }
            else lines.all { line -> normalized.any { it.contains(line) } }
        }

        /**
         * Commands the webview may ask for. Mirrors upstream's
         * `ALLOWED_TERMINAL_COMMANDS`: provider authentication plus the documented
         * install and upgrade paths surfaced by the server-status recovery UI.
         */
        val ALLOWED_COMMANDS: Set<String> = setOf(
            "npm i -g --allow-scripts=@opencode/cli @opencode/cli",
            "npm i -g --allow-scripts=opencode-ai opencode-ai",
            "pnpm add -g --allow-build=@opencode/cli @opencode/cli@latest",
            "bun add -g --trust @opencode/cli@latest",
            "brew upgrade anomalyco/tap/opencode-v2",
            "brew upgrade opencode",
            "curl -fsSL https://opencode.ai/v2/install | bash",
            "npm install -g --allow-scripts=@opencode/cli @opencode/cli@latest",
            "pnpm add -g @opencode/cli@latest",
            "bun add -g @opencode/cli@latest",
            "yarn global add @opencode/cli@latest",
            "opencode auth login",
            "claude auth login",
            "opencode auth",
            "opencode providers logout",
            "opencode upgrade",
            "npm install -g --allow-scripts=opencode-ai opencode-ai@latest",
            "pnpm add -g opencode-ai@latest",
            "bun add -g opencode-ai@latest",
            "yarn global add opencode-ai@latest",
            "brew upgrade sst/tap/opencode",
            "brew install sst/tap/opencode",
            "scoop update opencode",
            "choco upgrade opencode",
            "curl -fsSL https://opencode.ai/install | bash",
        )
    }
}
