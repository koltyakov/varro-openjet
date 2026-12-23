package varro.settings

import org.junit.Assert.assertEquals
import org.junit.Test

class DraftScopeTest {
    @Test fun `per-session drafts are opt in and persist across IDE restarts`() {
        val settings = VarroSettings()
        assertEquals("shared", settings.chatDraftScope)
        settings.chatDraftScope = "perSession"
        val restored = VarroSettings().apply { loadState(settings.getState()) }
        assertEquals("perSession", restored.chatDraftScope)
        restored.chatDraftScope = "window"
        assertEquals("shared", restored.chatDraftScope)
    }
}
