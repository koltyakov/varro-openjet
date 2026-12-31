package varro.actions

import com.intellij.openapi.actionSystem.ActionPlaces
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.IdeActions
import com.intellij.openapi.actionSystem.KeyboardShortcut
import com.intellij.openapi.actionSystem.PlatformCoreDataKeys
import com.intellij.openapi.actionSystem.Shortcut
import com.intellij.openapi.actionSystem.ShortcutSet
import com.intellij.openapi.keymap.KeymapManager
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import varro.host.VarroProjectService
import varro.host.DatabaseContextSource
import varro.host.SessionHistoryDirection
import varro.host.WebviewHost

/**
 * IDE commands around the chat surface.
 *
 * Port of `src/extension/commands.ts`. Each `varro.*` VS Code command maps to an
 * action here; the keymap entries live in `plugin.xml`.
 */
abstract class VarroAction : AnAction(), DumbAware {

    final override fun actionPerformed(event: AnActionEvent) {
        val project = event.project ?: return
        perform(project, VarroProjectService.getInstance(project), event)
    }

    protected abstract fun perform(project: Project, service: VarroProjectService, event: AnActionEvent)

    override fun update(event: AnActionEvent) {
        event.presentation.isEnabled = event.project != null
    }

    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT
}

/** `varro.chat.focus` - reveal the tool window and focus the composer. */
class FocusChatAction : VarroAction() {
    override fun perform(project: Project, service: VarroProjectService, event: AnActionEvent) =
        service.focusInput()
}

/**
 * `varro.chat.toggleDictation`. The IDE uses the same keys for Extract Method on Windows and Linux, so
 * the shortcut applies only while a chat has focus. Menus and Find Action always offer it.
 */
class ToggleDictationAction : VarroAction() {
    override fun perform(project: Project, service: VarroProjectService, event: AnActionEvent) = service.toggleDictation()

    override fun update(event: AnActionEvent) {
        event.presentation.isEnabled = event.project != null &&
            (event.place != ActionPlaces.KEYBOARD_SHORTCUT || event.project
                ?.getServiceIfCreated(VarroProjectService::class.java)
                ?.isChatComponent(event.getData(PlatformCoreDataKeys.CONTEXT_COMPONENT)) == true)
    }

    override fun getActionUpdateThread() = ActionUpdateThread.EDT
}

/** `varro.chat.newSession` */
class NewSessionAction : VarroAction() {
    override fun perform(project: Project, service: VarroProjectService, event: AnActionEvent) =
        service.newSession()
}

/** `varro.chat.searchSessions` */
class SearchSessionsAction : VarroAction() {
    override fun perform(project: Project, service: VarroProjectService, event: AnActionEvent) =
        service.searchSessions()
}

/** `varro.chat.abort` - stop the active run. */
class AbortAction : VarroAction() {
    override fun perform(project: Project, service: VarroProjectService, event: AnActionEvent) =
        service.abort()
}

/** `varro.chat.previousSession` */
class PreviousSessionAction : VarroAction() {
    override fun perform(project: Project, service: VarroProjectService, event: AnActionEvent) =
        service.switchSession("previous")
}

/** `varro.chat.nextSession` */
class NextSessionAction : VarroAction() {
    override fun perform(project: Project, service: VarroProjectService, event: AnActionEvent) =
        service.switchSession("next")
}

/** `varro.chat.navigateBack` / `varro.chat.navigateForward` - browser-style session history. */
abstract class NavigateSessionHistoryAction(private val direction: SessionHistoryDirection) : VarroAction() {
    override fun perform(project: Project, service: VarroProjectService, event: AnActionEvent) =
        service.navigateHistory(direction)

    override fun update(event: AnActionEvent) {
        // Without a chat surface there is no history, so do not create the service here.
        event.presentation.isEnabled = event.project
            ?.getServiceIfCreated(VarroProjectService::class.java)
            ?.canNavigateHistory(direction) == true
    }
}

class NavigateBackAction : NavigateSessionHistoryAction(SessionHistoryDirection.BACK)

class NavigateForwardAction : NavigateSessionHistoryAction(SessionHistoryDirection.FORWARD)

/**
 * The IDE's Back and Forward keyboard shortcuts move through session history
 * while the tool window chat has focus. Upstream binds VS Code's Go Back keys
 * to the sidebar the same way. A disabled binding leaves the key to the IDE's
 * own navigation, as upstream's `varro:canNavigateBack` context does.
 */
class ChatHistoryShortcut private constructor(
    private val service: VarroProjectService,
    private val host: WebviewHost,
    private val direction: SessionHistoryDirection,
) : AnAction(), DumbAware {

    override fun actionPerformed(event: AnActionEvent) = service.navigateHistory(direction, host)

    override fun update(event: AnActionEvent) {
        event.presentation.isEnabled = service.canNavigateHistory(direction, host)
    }

    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT

    /** Reads the active keymap on each lookup so keymap edits apply without reopening the tool window. */
    private class KeyboardShortcutsOf(private val actionId: String) : ShortcutSet {
        override fun getShortcuts(): Array<Shortcut> =
            KeymapManager.getInstance()?.activeKeymap?.getShortcuts(actionId)
                ?.filterIsInstance<KeyboardShortcut>()?.toTypedArray<Shortcut>()
                ?: Shortcut.EMPTY_ARRAY
    }

    companion object {
        /** Mouse shortcuts are excluded: the webview handles its side buttons itself. */
        fun install(service: VarroProjectService, host: WebviewHost) {
            for ((direction, actionId) in listOf(
                SessionHistoryDirection.BACK to IdeActions.ACTION_GOTO_BACK,
                SessionHistoryDirection.FORWARD to IdeActions.ACTION_GOTO_FORWARD,
            )) {
                ChatHistoryShortcut(service, host, direction)
                    .registerCustomShortcutSet(KeyboardShortcutsOf(actionId), host.component, host)
            }
        }
    }
}

/**
 * Cmd+Up moves to the start of the draft, as in other macOS text fields. The default keymap gives
 * the key to **Jump to Navigation Bar**, and the IDE handles its shortcuts before the page sees them.
 * A disabled binding leaves the key to the IDE, so this one applies only while a composer has focus.
 */
class DraftStartShortcut private constructor(
    private val isComposerFocused: () -> Boolean,
    private val moveToStart: () -> Unit,
) : AnAction(), DumbAware {

    override fun actionPerformed(event: AnActionEvent) = moveToStart()

    override fun update(event: AnActionEvent) {
        event.presentation.isEnabled = isComposerFocused()
    }

    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT

    companion object {
        fun install(
            component: javax.swing.JComponent,
            parent: com.intellij.openapi.Disposable,
            isComposerFocused: () -> Boolean,
            isMac: Boolean = com.intellij.openapi.util.SystemInfo.isMac,
            moveToStart: () -> Unit,
        ) {
            if (!isMac) return
            DraftStartShortcut(isComposerFocused, moveToStart).registerCustomShortcutSet(
                com.intellij.openapi.actionSystem.CustomShortcutSet(
                    javax.swing.KeyStroke.getKeyStroke(java.awt.event.KeyEvent.VK_UP, java.awt.event.InputEvent.META_DOWN_MASK)),
                component, parent)
        }
    }
}

/** `varro.server.restart` */
class RestartServerAction : VarroAction() {
    // Restart runs preflight HTTP checks, process discovery and a graceful stop,
    // which can take seconds; actions are invoked on the EDT.
    override fun perform(project: Project, service: VarroProjectService, event: AnActionEvent) {
        object : com.intellij.openapi.progress.Task.Backgroundable(project, "Restarting OpenCode", false) {
            override fun run(indicator: com.intellij.openapi.progress.ProgressIndicator) {
                if (!project.isDisposed) service.restartServer(force = false)
            }
        }.queue()
    }
}

/**
 * `varro.chat.addToContext` / `varro.chat.addSelectionToContext`.
 *
 * Attaches files and selections, or a detached database snapshot, before
 * focusing the composer.
 */
class AddToContextAction : VarroAction() {
    override fun perform(project: Project, service: VarroProjectService, event: AnActionEvent) {
        val database = project.getService(DatabaseContextSource::class.java)?.capture(event.dataContext)
        if (database != null) service.addDatabaseContext(database)
        else service.addToContext(event.getData(CommonDataKeys.VIRTUAL_FILE_ARRAY)?.toList().orEmpty())
    }

    override fun getActionUpdateThread() = ActionUpdateThread.EDT

    override fun update(event: AnActionEvent) {
        // Offered wherever there is a file to talk about, with or without a selection.
        event.presentation.isEnabled =
            event.project != null && (event.getData(CommonDataKeys.VIRTUAL_FILE) != null ||
                event.project?.getService(DatabaseContextSource::class.java)?.isAvailable(event.dataContext) == true)
    }
}

/** Opens the JCEF developer tools for the chat webview. */
class OpenDevToolsAction : VarroAction() {
    override fun perform(project: Project, service: VarroProjectService, event: AnActionEvent) {
        service.showToolWindow()
        service.openDevTools()
    }
}

class OpenSettingsAction : VarroAction() {
    override fun perform(project: Project, service: VarroProjectService, event: AnActionEvent) { service.openSettings() }
}

class AboutAction : VarroAction() {
    override fun perform(project: Project, service: VarroProjectService, event: AnActionEvent) = service.showAbout()
}

class OpenSchedulesAction : VarroAction() {
    override fun perform(project: Project, service: VarroProjectService, event: AnActionEvent) = service.openSchedules()
}

class StopOutdatedServiceAction : VarroAction() {
    override fun perform(project: Project, service: VarroProjectService, event: AnActionEvent) = service.stopOutdatedService()
}

class ForgetTrustedServersAction : VarroAction() {
    override fun perform(project: Project, service: VarroProjectService, event: AnActionEvent) = service.forgetTrustedServers()

    override fun update(event: AnActionEvent) {
        event.presentation.isEnabled = event.project?.getService(varro.store.VarroStore::class.java)?.trustedServers?.isNotEmpty() == true
    }
}

class UsageAction : VarroAction() {
    override fun perform(project: Project, service: VarroProjectService, event: AnActionEvent) = service.generateUsageReport()
}

/** `varro.chat.openOpenCodeConfig` */
/** Port of `varro.chat.openSkillSettings`. */
class OpenSkillSettingsAction : VarroAction() {
    override fun perform(project: Project, service: VarroProjectService, event: AnActionEvent) = service.openSkillSettings()
}

/** Port of `varro.chat.openMcpSettings`. */
class OpenMcpSettingsAction : VarroAction() {
    override fun perform(project: Project, service: VarroProjectService, event: AnActionEvent) = service.openMcpSettings()
}

class OpenOpenCodeConfigAction : VarroAction() {
    override fun perform(project: Project, service: VarroProjectService, event: AnActionEvent) =
        service.openGlobalOpenCodeConfig()
}

class ExportUsageCsvAction : VarroAction() {
    override fun perform(project: Project, service: VarroProjectService, event: AnActionEvent) = service.exportUsageCsv()
}

class DeleteOldSessionsAction : VarroAction() {
    override fun perform(project: Project, service: VarroProjectService, event: AnActionEvent) = service.deleteOldSessions()
}

class CompactDatabaseAction : VarroAction() {
    override fun perform(project: Project, service: VarroProjectService, event: AnActionEvent) = service.compactDatabase()
}

class ImportLegacySessionAction : VarroAction() {
    override fun perform(project: Project, service: VarroProjectService, event: AnActionEvent) = service.importLegacySession()
}

class NewEditorAction : VarroAction() {
    override fun perform(project: Project, service: VarroProjectService, event: AnActionEvent) { service.openEditor() }
}

class NewWindowAction : VarroAction() {
    override fun perform(project: Project, service: VarroProjectService, event: AnActionEvent) {
        service.openEditor(inWindow = true)
    }
}

class ToggleFileDiffsAction : com.intellij.openapi.actionSystem.ToggleAction(), DumbAware {
    override fun isSelected(event: AnActionEvent) = varro.settings.VarroSettings.getInstance().chatShowFileDiffs
    override fun setSelected(event: AnActionEvent, state: Boolean) {
        event.project?.let { VarroProjectService.getInstance(it).setShowFileDiffs(state) }
    }
    override fun getActionUpdateThread() = ActionUpdateThread.BGT
}
