package varro.settings

import org.junit.Assert.assertEquals
import org.junit.Test

class BusySendModeTest {
    @Test fun `steering is opt in and persists across IDE restarts`() {
        val settings = VarroSettings()
        assertEquals("queue", settings.chatBusySendMode)
        settings.chatBusySendMode = "steer"
        val restored = VarroSettings().apply { loadState(settings.getState()) }
        assertEquals("steer", restored.chatBusySendMode)
        restored.chatBusySendMode = "interrupt"
        assertEquals("queue", restored.chatBusySendMode)
    }
}
