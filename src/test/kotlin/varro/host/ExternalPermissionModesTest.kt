package varro.host

import com.google.gson.JsonObject
import org.junit.Assert.*
import org.junit.Test
import varro.protocol.*
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class ExternalPermissionModesTest {
    private var setting = "inherit"
    private var inherited = "full"
    private var owner: Any? = 1
    private var known: String? = null
    private var hidden = false
    private val creations = SessionCreations()
    private val installed = mutableListOf<Pair<String, String>>()
    private var canonical = session()
    private val tasks = mutableListOf<Runnable>()
    private val modes = ExternalPermissionModes({ setting }, { inherited }, { known }, { owner }, { hidden }, creations,
        Executor { tasks += it }) { id, mode, _, verify -> verify(canonical).also { if (it) installed += id to mode } }

    private fun session(vararg fields: Pair<String, Any?>) = Json.obj("id" to "ses_new", "directory" to "/repo", *fields)
    private fun run() { tasks.toList().also { tasks.clear() }.forEach { it.run() } }
    private fun created(info: JsonObject = session()): List<Pair<String, String>> {
        installed.clear()
        modes.created(info, "/repo")
        run()
        return installed.toList()
    }

    @Test fun `a new outside chat takes the inherited or chosen mode`() {
        assertEquals(listOf("ses_new" to "full"), created())
        inherited = "default"
        assertTrue(created().isEmpty())
        setting = "auto"
        assertEquals(listOf("ses_new" to "auto"), created())
        setting = "default"
        assertTrue(created().isEmpty())
    }

    @Test fun `children forks helpers and configured chats keep their own permissions`() {
        val rule = Json.obj("permission" to "*", "pattern" to "*", "action" to "ask")
        for (configured in listOf(session("parentID" to "ses_root"), session("fork" to Json.obj("sessionID" to "ses_root")),
            session("time" to Json.obj("archived" to 5)), session("metadata" to Json.obj("varro" to Json.obj())),
            session("metadata" to Json.obj("varroInternal" to "commit-message")), session("metadata" to "text"),
            session("permission" to listOf(rule)), session("permissions" to listOf(rule)))) {
            assertTrue(created(configured).isEmpty())
            // The event left it out, but the server's record has it.
            canonical = configured
            assertTrue(created().isEmpty())
            canonical = session()
        }
        assertEquals(1, created(session("metadata" to Json.obj("other" to 1), "permission" to emptyList<Any>())).size)
    }

    @Test fun `the source mode is taken when the chat appears and later changes cancel it`() {
        modes.created(session(), "/repo")
        inherited = "auto"
        run()
        assertEquals(listOf("ses_new" to "full"), installed)

        for (change in listOf({ owner = 2 }, { setting = "auto" }, { hidden = true }, { known = "auto" }, { canonical = session("directory" to "/moved") })) {
            installed.clear(); owner = 1; setting = "inherit"; hidden = false; known = null; canonical = session()
            modes.created(session(), "/repo")
            change()
            run()
            assertTrue(installed.isEmpty())
        }
        owner = null; hidden = false; known = null; canonical = session()
        assertTrue("No view can approve requests", created().isEmpty())
    }

    @Test fun `a chat that Varro is creating is recognized before its response arrives`() {
        val sent = CountDownLatch(1)
        val respond = CountDownLatch(1)
        val request = thread { creations.track { sent.countDown(); respond.await(5, TimeUnit.SECONDS); session() } }
        assertTrue(sent.await(5, TimeUnit.SECONDS))
        modes.created(session(), "/repo")
        val check = thread { run() }
        respond.countDown()
        check.join(5_000); request.join(5_000)
        assertTrue(installed.isEmpty())
        assertThrows(IllegalStateException::class.java) { creations.track<JsonObject> { error("offline") } }
        assertEquals(1, created().size)
    }
}
