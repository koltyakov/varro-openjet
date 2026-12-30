package varro.host

import com.google.gson.JsonObject
import org.junit.Assert.*
import org.junit.Test
import varro.protocol.*

class ConnectionNoticesTest {
    private val notices = ConnectionNotices<String>()
    private val posts = mutableListOf<Pair<String, JsonObject>>()
    private fun report(view: String, canShow: Boolean = true, reconnecting: Boolean = false, vararg requests: Pair<String, Int>) =
        assertTrue(notices.report(view, Json.obj("canShow" to canShow, "reconnecting" to reconnecting, "slowRequests" to
            requests.map { (path, at) -> Json.obj("method" to "GET", "path" to path, "startedAt" to at) })))
    private fun publish(vararg views: String): Map<String, JsonObject> {
        posts.clear()
        notices.publish(views.map { ConnectionNotices.OnScreen(it, it == "sidebar") }) { view, payload -> posts += view to payload }
        return posts.toMap()
    }

    @Test fun `the sidebar shows trouble for every view on screen`() {
        report("sidebar")
        report("editor", reconnecting = true, requests = arrayOf("/b" to 20, "/a" to 10, "/b" to 5))
        report("hidden", requests = arrayOf("/hidden" to 1))
        val sent = publish("sidebar", "editor")
        assertEquals(setOf("sidebar", "editor"), sent.keys)
        assertTrue(sent.values.all { it.bool("shownInSidebar") == true && it.bool("reconnecting") == true })
        // One entry per request, longest wait first, and only for the sidebar.
        assertEquals(listOf("/b" to 5, "/a" to 10), sent["sidebar"].arr("slowRequests")!!.map { it.asObjectOrNull().let { r -> r.str("path") to r.int("startedAt") } })
        assertEquals(0, sent["editor"].arr("slowRequests")!!.size())
        assertTrue("Unchanged notices are not sent again", publish("sidebar", "editor").isEmpty())
        // A covered sidebar cannot show them.
        report("sidebar", canShow = false)
        assertEquals(false, publish("sidebar", "editor")["editor"].bool("shownInSidebar"))
    }

    @Test fun `a closed notice returns only for new trouble and a reloaded view starts over`() {
        report("editor", reconnecting = true, requests = arrayOf("/a" to 1))
        assertTrue(notices.dismiss("reconnecting") && notices.dismiss("slow"))
        assertFalse(notices.dismiss("other") || notices.dismiss(null))
        assertEquals(listOf("reconnecting", "slow"), publish("editor")["editor"].arr("dismissed")!!.strings())
        report("editor", requests = arrayOf("/a" to 1))
        assertEquals(listOf("slow"), publish("editor")["editor"].arr("dismissed")!!.strings())
        notices.documentGone("editor")
        assertEquals(0, publish("editor")["editor"].arr("dismissed")!!.size())
    }

    @Test fun `malformed reports are ignored`() {
        val item = Json.obj("method" to "GET", "path" to "/a", "startedAt" to 1)
        fun payload(vararg items: Any) = Json.obj("canShow" to true, "reconnecting" to false, "slowRequests" to items.toList())
        assertNotNull(ConnectionNotices.parse(payload(item)))
        for (bad in listOf(null, Json.obj(), Json.obj("canShow" to "yes", "reconnecting" to false, "slowRequests" to emptyList<Any>()),
            payload("x"), payload(*Array(101) { item }), payload(Json.obj("method" to "G".repeat(17), "path" to "/a", "startedAt" to 1)),
            payload(Json.obj("method" to "GET", "path" to "/".repeat(4097), "startedAt" to 1)),
            payload(Json.obj("method" to "GET", "path" to "/a", "startedAt" to "1")))) assertFalse(notices.report("editor", bad))
    }
}
