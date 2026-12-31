package varro.settings

import org.junit.Assert.assertEquals
import org.junit.Test

class ChatWidthTest {
    @Test fun `named widths survive a reload and unknown values fall back`() {
        val settings = VarroSettings()
        assertEquals("standard", settings.maxWidth())
        assertEquals("matchChat", settings.inputMaxWidth())
        for (width in listOf("narrow", "standard", "wide", "extraWide")) {
            settings.chatMaxWidth = width
            assertEquals(width, VarroSettings().apply { loadState(settings) }.maxWidth())
        }
        for (width in listOf("matchChat", "compact", "narrow", "standard", "wide")) {
            settings.chatInputMaxWidth = width
            assertEquals(width, VarroSettings().apply { loadState(settings) }.inputMaxWidth())
        }
        settings.chatMaxWidth = "960"
        settings.chatInputMaxWidth = "extraWide"
        assertEquals("standard", settings.maxWidth())
        assertEquals("matchChat", settings.inputMaxWidth())
    }
}
