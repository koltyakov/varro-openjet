package varro.host

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.concurrent.Executor

class NotificationWindowsTest {
    @get:Rule val temporary = TemporaryFolder()
    private val storage get() = temporary.root.toPath().resolve("windows")
    private val alive = mutableSetOf(1L, 2L)
    private fun window(pid: Long, executor: Executor = Executor { it.run() }) = NotificationWindows(storage, executor, pid) { it in alive }
    private fun names() = storage.toFile().list().orEmpty().toList()

    @Test fun `an open destination window has first claim and its own window still announces`() {
        val origin = window(1)
        val destination = window(2)
        assertTrue(origin.deliveryFilter("http://a")("/dest"))
        origin.select("http://a", "/origin")
        destination.select("http://a", "/dest")
        val include = origin.deliveryFilter("http://a")
        assertFalse(include("/dest"))
        assertTrue(include(null) && include("/other"))
        assertTrue(destination.deliveryFilter("http://a")("/dest"))
        assertTrue("Another server's window", origin.deliveryFilter("http://b")("/dest"))
        assertTrue(names().none { "dest" in it || "http" in it })

        destination.select("http://a", null)
        assertTrue(origin.deliveryFilter("http://a")("/dest"))
        assertEquals(1, names().size)
    }

    @Test fun `a crashed window loses its claim and foreign entries stay`() {
        window(2).select("http://a", "/dest")
        storage.resolve("notes").toFile().mkdir()
        alive.remove(2)
        assertTrue(window(1).deliveryFilter("http://a")("/dest"))
        assertEquals(listOf("notes"), names())
    }

    @Test fun `only the latest selection leaves a marker`() {
        val tasks = mutableListOf<Runnable>()
        val window = window(1) { tasks += it }
        window.select("http://a", "/one")
        window.select("http://a", "/one")
        window.select("http://a", "/two")
        assertEquals(2, tasks.size)
        tasks.forEach { it.run() }
        assertEquals(1, names().size)
        assertFalse(window(2).deliveryFilter("http://a")("/two"))
    }
}
