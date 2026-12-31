package varro.host

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.ui.dsl.builder.panel
import varro.server.ConnectionConsent
import varro.server.OpenCodeServer.ConnectionRequest
import varro.server.ServerAccount
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicReference
import javax.swing.Action

/** Asks before Varro connects to an OpenCode server that may belong to someone else. */
internal class ServerConnectionPrompt(private val project: Project) {
    /** Waits for the answer off the EDT. The dialog closes by itself once [isObsolete]. */
    fun ask(request: ConnectionRequest, isObsolete: () -> Boolean): ConnectionConsent {
        val application = ApplicationManager.getApplication()
        if (application.isHeadlessEnvironment) return ConnectionConsent.CANCEL
        val answer = CompletableFuture<ConnectionConsent>()
        val shown = AtomicReference<ServerConnectionDialog?>()
        fun show() {
            if (answer.isDone || project.isDisposed || isObsolete()) { answer.complete(ConnectionConsent.CANCEL); return }
            val dialog = ServerConnectionDialog(project, request)
            shown.set(dialog)
            dialog.show()
            answer.complete(dialog.consent)
        }
        if (application.isDispatchThread) { show(); return answer.join() }
        application.invokeLater(::show, ModalityState.nonModal())
        try {
            while (true) {
                try { return answer.get(100, TimeUnit.MILLISECONDS) }
                catch (_: TimeoutException) { if (project.isDisposed || isObsolete()) return ConnectionConsent.CANCEL }
            }
        } finally {
            if (answer.complete(ConnectionConsent.CANCEL)) application.invokeLater({
                shown.get()?.takeIf { it.isShowing }?.close(DialogWrapper.CANCEL_EXIT_CODE)
            }, ModalityState.any())
        }
    }

    companion object {
        /** The address gets its own line, so a narrow layout cannot cut off the port. */
        fun question(request: ConnectionRequest): String =
            if (request.account.kind == ServerAccount.Kind.DIFFERENT_USER) "The OpenCode server at ${request.url} runs as another OS user."
            else if (request.account.timedOut) "Varro ran out of time checking which OS user runs the OpenCode server at<br>${request.url}."
            else "Varro cannot verify which OS user runs the OpenCode server at<br>${request.url}."

        fun risk(request: ConnectionRequest): String =
            when {
                request.account.timedOut -> "This can happen on a busy computer. "
                request.account.kind == ServerAccount.Kind.UNKNOWN -> "This is expected for a server in Docker on Linux. "
                else -> ""
            } + RISK

        private const val RISK = "Connect only if you trust this server. It can read your prompts and attached files, and its tools run under its own account. " +
            "A password does not prove who runs it."

        /** What the saved choice covers, or how to make it available. */
        fun memory(request: ConnectionRequest): String = when {
            request.account.timedOut -> "Varro can save your choice only after this check succeeds."
            !request.canRemember -> "To save your choice, set this port in Settings | Tools | Varro and reopen the project."
            request.account.kind == ServerAccount.Kind.DIFFERENT_USER ->
                "$ALWAYS also accepts later servers at this address that run as the same OS user. $UNDO"
            else -> "$ALWAYS also accepts later servers at this address whose owner Varro cannot verify, which can include other users. $UNDO"
        }

        fun content(request: ConnectionRequest) = panel {
            row { text(question(request), WIDTH).bold() }
            row { text(risk(request), WIDTH) }
            row { comment(memory(request), WIDTH) }
        }

        private const val WIDTH = 70
        const val ALWAYS_LABEL = "Always connect in this workspace"
        private const val ALWAYS = "\"$ALWAYS_LABEL\""
        private const val UNDO = "To undo it, choose Tools | Varro | Forget Trusted Servers."
    }
}

private class ServerConnectionDialog(project: Project, private val request: ConnectionRequest) : DialogWrapper(project, false) {
    var consent = ConnectionConsent.CANCEL
        private set

    init {
        title = "Connect to OpenCode server?"
        isResizable = false
        init()
    }

    override fun createCenterPanel() = ServerConnectionPrompt.content(request)

    override fun createActions(): Array<Action> = listOfNotNull(
        answer("Check again", ConnectionConsent.CHECK_AGAIN).takeIf { request.account.timedOut },
        answer("Connect", ConnectionConsent.CONNECT),
        answer(ServerConnectionPrompt.ALWAYS_LABEL, ConnectionConsent.TRUST).takeIf { request.canRemember },
        answer("Start my own server", ConnectionConsent.OWN_SERVER).takeIf { request.canStartOwn },
        // Enter must not approve a connection.
        cancelAction.apply { putValue(DEFAULT_ACTION, true); putValue(FOCUSED_ACTION, true) },
    ).toTypedArray()

    private fun answer(label: String, value: ConnectionConsent): Action = object : DialogWrapperAction(label) {
        override fun doAction(event: java.awt.event.ActionEvent) {
            consent = value
            close(OK_EXIT_CODE)
        }
    }
}
