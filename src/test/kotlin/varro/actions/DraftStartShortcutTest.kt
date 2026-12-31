package varro.actions

import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DataContext
import com.intellij.openapi.actionSystem.KeyboardShortcut
import com.intellij.openapi.actionSystem.Presentation
import com.intellij.openapi.actionSystem.ex.ActionUtil
import com.intellij.openapi.util.Disposer
import org.junit.Assert.*
import org.junit.Test
import javax.swing.JPanel
import javax.swing.KeyStroke

class DraftStartShortcutTest {
    @Test fun `macOS binds only Cmd+Up on the chat and claims it only while a composer has focus`() {
        val chat = JPanel()
        val view = Disposer.newDisposable()
        var focused = false
        var moves = 0
        DraftStartShortcut.install(chat, view, { focused }, isMac = true) { moves++ }
        val action = ActionUtil.getActions(chat).single()
        assertEquals(listOf(KeyboardShortcut(KeyStroke.getKeyStroke("meta UP"), null)), action.shortcutSet.shortcuts.toList())
        fun updated() = event().also(action::update)

        assertFalse("Left to the IDE", updated().presentation.isEnabled)
        focused = true
        assertTrue(updated().presentation.isEnabled)
        action.actionPerformed(updated())
        assertEquals(1, moves)
        focused = false
        assertFalse(updated().presentation.isEnabled)

        Disposer.dispose(view)
        assertTrue("A closed chat keeps no shortcut", ActionUtil.getActions(chat).isEmpty())
    }

    /** Creating an event needs an action manager, which only a running IDE has. This action never uses it. */
    private fun event(): AnActionEvent {
        val unsafe = Class.forName("sun.misc.Unsafe").getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null) as sun.misc.Unsafe
        val manager = unsafe.allocateInstance(com.intellij.openapi.actionSystem.impl.ActionManagerImpl::class.java)
        @Suppress("DEPRECATION", "removal")
        return AnActionEvent(null, DataContext.EMPTY_CONTEXT, "", Presentation(), manager as com.intellij.openapi.actionSystem.ActionManager, 0)
    }

    @Test fun `other systems keep their shortcuts`() {
        val chat = JPanel()
        val view = Disposer.newDisposable()
        DraftStartShortcut.install(chat, view, { true }, isMac = false) { fail() }
        assertTrue(ActionUtil.getActions(chat).isEmpty())
        Disposer.dispose(view)
    }
}
