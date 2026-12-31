package varro.host

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import varro.server.OpenCodeServer.ConnectionRequest
import varro.server.ServerAccount
import java.awt.Component
import java.awt.Container
import java.awt.Font
import java.awt.font.FontRenderContext
import java.awt.geom.AffineTransform
import javax.swing.JEditorPane
import javax.swing.SwingUtilities

class ServerConnectionPromptTest {
    private val port = 65535
    private val requests = ServerAccount.Kind.entries.filter { it != ServerAccount.Kind.SAME_USER }
        .map { ConnectionRequest(ServerAccount(it), "http://127.0.0.1:$port", canRemember = true, canStartOwn = false) } +
        ConnectionRequest(ServerAccount.TIMED_OUT, "http://127.0.0.1:$port", canRemember = false, canStartOwn = false)

    private fun question(request: ConnectionRequest): JEditorPane {
        val content = ServerConnectionPrompt.content(request)
        content.size = content.preferredSize
        fun layout(component: Component) { if (component is Container) { component.doLayout(); component.components.forEach(::layout) } }
        layout(content)
        fun find(component: Component): List<JEditorPane> =
            if (component is JEditorPane) listOf(component) else (component as? Container)?.components.orEmpty().flatMap(::find)
        return find(content).first { port.toString() in it.text }
    }

    /** A monitor with another scale has other glyph widths than the ones the prompt was laid out with. */
    @Test fun `the whole address fits at every display scale`() = SwingUtilities.invokeAndWait {
        for (request in requests) {
            val pane = question(request)
            assertTrue(pane.font.isBold)
            val lines = ServerConnectionPrompt.question(request).split("<br>")
            for (scale in listOf(1.0, 1.25, 1.5, 2.0)) for (fractional in listOf(false, true)) {
                val context = FontRenderContext(AffineTransform.getScaleInstance(scale, scale), true, fractional)
                for (line in lines) {
                    val width = pane.font.getStringBounds(line, context).width
                    assertTrue("$line needs $width of ${pane.width} at $scale", width <= pane.width)
                }
            }
        }
    }

    @Test fun `a slow lookup is not described as an unknown owner`() {
        val slow = requests.last()
        assertTrue("ran out of time" in ServerConnectionPrompt.question(slow))
        assertTrue("busy computer" in ServerConnectionPrompt.risk(slow))
        assertTrue("Always" !in ServerConnectionPrompt.memory(slow) && "Settings" !in ServerConnectionPrompt.memory(slow))
    }

    @Test fun `an unverified server's address has its own line`() {
        val unknown = requests.single { it.account == ServerAccount.UNKNOWN }
        assertEquals("http://127.0.0.1:$port.", ServerConnectionPrompt.question(unknown).substringAfter("<br>"))
        val pane = arrayOfNulls<JEditorPane>(1)
        SwingUtilities.invokeAndWait { pane[0] = question(unknown) }
        assertTrue(pane[0]!!.height >= 2 * pane[0]!!.getFontMetrics(pane[0]!!.font.deriveFont(Font.BOLD)).ascent)
    }
}
