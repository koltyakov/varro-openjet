package varro.host

import org.junit.Assert.*
import org.junit.Test
import varro.protocol.Json

class ViewAttentionTest {
    @Test fun `attention follows readiness visibility window focus and activity`() {
        fun attention(ready: Boolean = true, visible: Boolean = true, window: Boolean = true, chat: Boolean = false, active: Boolean = true) =
            ViewAttention.payload(ready, visible, window, chat, active)
        fun expected(present: Boolean, active: Boolean) = Json.obj("present" to present, "active" to active)

        assertNull(attention(ready = false))
        assertEquals(expected(present = true, active = true), attention())
        assertEquals(expected(present = false, active = true), attention(visible = false))
        assertEquals(expected(present = true, active = false), attention(active = false))
        assertEquals(expected(present = false, active = false), attention(window = false, active = false))
        // A focused chat document counts where the native browser owns the focus, but never while hidden.
        assertEquals(expected(present = true, active = true), attention(window = false, chat = true))
        assertEquals(expected(present = false, active = true), attention(visible = false, chat = true))
    }

    @Test fun `activity expires after the window and reports each transition once`() {
        var now = 0L
        val activity = RecentActivity({ now }, 60)
        assertTrue(activity.isActive())
        now = 59
        assertFalse(activity.expire())
        assertFalse(activity.touch())
        now = 118
        assertFalse(activity.expire())
        now = 119
        assertTrue(activity.expire())
        assertFalse(activity.expire())
        assertFalse(activity.isActive())
        assertTrue(activity.touch())
        assertFalse(activity.touch())
        assertTrue(activity.isActive())
    }
}
