package varro.host

import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import varro.host.HandyIntegration.Action
import varro.host.HandyIntegration.Status
import java.nio.file.Path
import java.util.concurrent.Executor
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** The runtime is faked throughout, so no test can open a link in an installed Wispr Flow. */
class WisprIntegrationTest {
    private class Runtime(os: String = "Mac OS X") : WisprIntegration.Runtime(os, "/fixture/home") {
        val commands: MutableList<List<String>> = java.util.Collections.synchronizedList(mutableListOf())
        var inspected = 0
        @Volatile var installed = true
        @Volatile var processExit = 0
        @Volatile var dictating = false
        @Volatile var acceptsLinks = true
        @Volatile var config: String? = null
        @Volatile var reads = 0
        @Volatile private var time = 0L
        override fun nanoTime() = time
        override fun sleep(ms: Long) { time += TimeUnit.MILLISECONDS.toNanos(ms) }
        override fun isDirectory(path: Path): Boolean { inspected++; return installed }
        override fun userId() = "501"
        override fun readConfig(path: Path): String {
            assertEquals(Path.of("/fixture/home/Library/Application Support/Wispr Flow/config.json"), path)
            reads++
            return config ?: "{\"email\":\"private\",\"prefs\":{\"activeDictationSession\":${if (dictating) "{\"uuid\":\"1\"}" else "null"}}}"
        }
        override fun run(command: List<String>): Int {
            commands += command
            if (command.first() == "/usr/bin/pgrep") return processExit
            if (acceptsLinks && command.last().endsWith("start-hands-free")) dictating = true
            return 0
        }
        val links get() = commands.filter { it.first() == "/usr/bin/open" }.map { it.last() }
    }
    private val opened = mutableListOf<WisprIntegration>()
    private fun integration(runtime: Runtime, local: Boolean = true) =
        WisprIntegration(runtime, { local }, Executor { it.run() }, 10).also(opened::add)
    @After fun close() = opened.forEach { it.close() }

    @Test fun `does no work on remote hosts other platforms or after disposal`() {
        val mac = Runtime(); val windows = Runtime("Windows 11")
        assertFalse(integration(mac, local = false).request(Action.START).join().available)
        assertFalse(integration(mac).apply { close() }.request(Action.START).join().available)
        assertFalse(integration(windows).request(Action.START).join().available)
        for (runtime in listOf(mac, windows)) { assertEquals(0, runtime.inspected); assertTrue(runtime.commands.isEmpty()) }
    }

    @Test fun `never launches Flow when it is missing or closed`() {
        val runtime = Runtime().apply { installed = false }
        val flow = integration(runtime)
        assertFalse(flow.request(Action.STATUS).join().available)
        assertTrue(runtime.commands.isEmpty())
        runtime.installed = true; runtime.processExit = 1
        val start = flow.request(Action.START).join()
        assertTrue(start.available); assertFalse(start.running); assertTrue(start.error!!.contains("Open Wispr Flow"))
        assertEquals(listOf("/usr/bin/pgrep", "-u", "501", "-f", "^/Applications/Wispr Flow\\.app/Contents/MacOS/Wispr Flow"), runtime.commands.last())
        runtime.processExit = 2
        assertTrue(flow.request(Action.START).join().error!!.contains("exited with code 2"))
        assertTrue(runtime.links.isEmpty())
    }

    @Test fun `opens links in the background and follows a dictation until it is pasted`() {
        val runtime = Runtime(); val flow = integration(runtime)
        val onStart = LinkedBlockingQueue<Status>(); val onStop = LinkedBlockingQueue<Status>()
        assertEquals("recording", flow.request(Action.START, onStart::add).join().state)
        assertEquals(listOf("/usr/bin/open", "-g", "-a", "/Applications/Wispr Flow.app", "wispr-flow://start-hands-free"), runtime.commands.last())
        assertEquals("processing", flow.request(Action.STOP, onStop::add).join().state)
        assertEquals(listOf("wispr-flow://start-hands-free", "wispr-flow://stop-hands-free"), runtime.links)
        assertNull(onStop.poll(60, TimeUnit.MILLISECONDS))
        runtime.dictating = false
        assertEquals("idle", onStop.poll(5, TimeUnit.SECONDS)!!.state)
        assertNull(onStop.poll(60, TimeUnit.MILLISECONDS))
        assertTrue(onStart.isEmpty())
    }

    @Test fun `reports a dictation that the user ends in Flow and does not stop it twice`() {
        val runtime = Runtime(); val flow = integration(runtime)
        val updates = LinkedBlockingQueue<Status>()
        flow.request(Action.START, updates::add).join()
        // A partly written settings file is not evidence that the dictation ended.
        runtime.config = "{\"prefs\":{\"activeDictationSession\":null"
        val reads = runtime.reads
        eventually { runtime.reads > reads + 2 }
        assertTrue(updates.isEmpty())
        runtime.dictating = false; runtime.config = null
        assertEquals("idle", updates.poll(5, TimeUnit.SECONDS)!!.state)
        assertEquals("idle", flow.request(Action.STOP).join().state)
        assertEquals(listOf("wispr-flow://start-hands-free"), runtime.links)
    }

    @Test fun `explains a start that Flow did not accept and leaves dictation in other apps alone`() {
        val refused = Runtime().apply { acceptsLinks = false }
        integration(refused).request(Action.START).join().let { assertEquals("idle", it.state); assertTrue(it.error!!.contains("choose Allow")) }
        val busy = Runtime().apply { dictating = true }
        val flow = integration(busy)
        assertEquals("idle", flow.request(Action.STATUS).join().state)
        flow.request(Action.START).join().let { assertEquals("idle", it.state); assertTrue(it.error!!.contains("busy")) }
        assertTrue(busy.links.isEmpty())
    }

    @Test fun `cannot cancel and keeps showing the recording`() {
        val runtime = Runtime(); val flow = integration(runtime)
        flow.request(Action.START).join()
        flow.request(Action.CANCEL).join().let { assertEquals("recording", it.state); assertTrue(it.error!!.contains("Cancel this dictation")) }
        assertEquals(listOf("wispr-flow://start-hands-free"), runtime.links)
    }
}

internal fun eventually(message: String = "Condition was not met in time", condition: () -> Boolean) {
    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
    while (!condition()) { if (System.nanoTime() > deadline) fail(message); Thread.sleep(5) }
}
