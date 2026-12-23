package varro.host

import com.google.gson.JsonObject
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import com.intellij.openapi.wm.IdeFrame
import com.intellij.openapi.wm.WindowManager
import com.intellij.util.concurrency.AppExecutorUtil
import varro.protocol.Json
import java.awt.AWTEvent
import java.awt.KeyboardFocusManager
import java.awt.Toolkit
import java.awt.event.AWTEventListener
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

/**
 * Whether someone is using the IDE, the JetBrains counterpart of VS Code's `window.state`.
 *
 * Views leave replies unread while nobody is there to see them. The webview also counts its own
 * input, which AWT does not see, so reporting an inactive IDE while someone uses a chat is safe.
 */
@Service(Service.Level.APP)
class ViewAttention : Disposable {
    private val listeners = CopyOnWriteArrayList<() -> Unit>()
    private val activity = RecentActivity(System::nanoTime, TimeUnit.MILLISECONDS.toNanos(ACTIVE_MS))
    private val input = AWTEventListener { if (activity.touch()) changed() }
    private val window = java.beans.PropertyChangeListener { changed() }
    private val timer = AppExecutorUtil.getAppScheduledExecutorService().scheduleWithFixedDelay({
        if (activity.expire()) ApplicationManager.getApplication().invokeLater { changed() }
    }, 5, 5, TimeUnit.SECONDS)

    init {
        Toolkit.getDefaultToolkit().addAWTEventListener(input, AWTEvent.KEY_EVENT_MASK or AWTEvent.MOUSE_EVENT_MASK or
            AWTEvent.MOUSE_MOTION_EVENT_MASK or AWTEvent.MOUSE_WHEEL_EVENT_MASK)
        // Switching between project windows need not deactivate the application.
        KeyboardFocusManager.getCurrentKeyboardFocusManager().addPropertyChangeListener("activeWindow", window)
    }

    val isActive: Boolean get() = activity.isActive()

    /** Runs [listener] on the EDT after the active window or recent activity changes. */
    fun listen(parent: Disposable, listener: () -> Unit) {
        listeners.add(listener)
        com.intellij.openapi.util.Disposer.register(parent, Disposable { listeners.remove(listener) })
    }

    private fun changed() = listeners.forEach { it() }

    override fun dispose() {
        timer.cancel(false)
        listeners.clear()
        Toolkit.getDefaultToolkit().removeAWTEventListener(input)
        KeyboardFocusManager.getCurrentKeyboardFocusManager().removePropertyChangeListener("activeWindow", window)
    }

    companion object {
        /** Matches how long the webview counts its own input. */
        private const val ACTIVE_MS = 60_000L

        fun getInstance(): ViewAttention = service()

        /** Whether a window of [project], including a detached editor or a dialog, is the active window. */
        fun isWindowActive(project: Project): Boolean {
            val component = WindowManager.getInstance().getIdeFrame(project)?.component
            val frame = component?.let(javax.swing.SwingUtilities::getWindowAncestor)
            var active = KeyboardFocusManager.getCurrentKeyboardFocusManager().activeWindow
            while (active != null) {
                if (active === frame || (active as? IdeFrame)?.project === project) return true
                active = active.owner
            }
            return false
        }

        /** A chat document with focus is in use even where the native browser takes focus from its AWT window. */
        fun payload(ready: Boolean, visible: Boolean, windowActive: Boolean, chatFocused: Boolean, active: Boolean): JsonObject? =
            if (!ready) null else Json.obj("present" to (visible && (windowActive || chatFocused)), "active" to active)
    }
}

/** Reports only the transitions between recent use and none. */
internal class RecentActivity(private val now: () -> Long, private val window: Long) {
    private var last = now()
    private var active = true

    @Synchronized fun touch(): Boolean {
        last = now()
        return !active.also { active = true }
    }

    @Synchronized fun expire(): Boolean {
        if (!active || now() - last < window) return false
        active = false
        return true
    }

    @Synchronized fun isActive(): Boolean = active
}
