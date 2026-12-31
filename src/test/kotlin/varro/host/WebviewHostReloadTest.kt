package varro.host

import com.google.gson.JsonObject
import com.intellij.openapi.project.Project
import com.intellij.ui.jcef.JBCefBrowser
import com.intellij.ui.jcef.JBCefBrowserBase
import org.cef.browser.CefBrowser
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import varro.protocol.*
import java.lang.reflect.Proxy
import java.util.Base64
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Runs the real [WebviewHost.reload] on a page that is already showing. Only the native browser is
 * fake: the constructors need a running JCEF, so the objects are allocated without them.
 */
class WebviewHostReloadTest {
    @get:Rule val temporary = TemporaryFolder()
    private val chat = "varro.inputDraft:[\"sidebar\",\"/repo\",\"ses_one\"]:session"

    @Test fun `reload loads the shown page again and returns the shared draft's images once it is ready`() =
        reloadRestoresImages(perSession = false, key = null)

    @Test fun `reload loads the shown page again and returns the open chat's images once it is ready`() =
        reloadRestoresImages(perSession = true, key = chat)

    private fun reloadRestoresImages(perSession: Boolean, key: String?) {
        val view = View()
        view.pageBecomesReady(perSession, key)
        assertTrue(view.host.isReady)
        assertTrue(view.isOnScreen())
        assertTrue(view.store.update("sidebar", Json.obj("images" to listOf(image)), view.host.drafts.key))
        view.delivered.clear()

        try { view.host.reload() } catch (failure: Throwable) {
            // JBCefBrowser.loadURL needs a running JCEF, and ignores the address it already shows.
            throw AssertionError("The shown page must be reloaded through CEF, not JBCefBrowser.loadURL", failure)
        }
        assertEquals(listOf("reload"), view.navigations)
        assertFalse(view.host.isReady)
        assertFalse("The replaced page no longer has a focused composer", view.composerFocused.get())
        assertFalse("A queued message must not act for the replaced page", view.isOnScreen())
        view.pageLoads(perSession, key)
        assertTrue("Nothing may reach a page that is still loading", view.delivered.isEmpty())

        view.pageSaysReady(perSession)
        assertTrue(view.host.isReady)
        assertEquals("The images must not make the page reload again", 0, view.resynchronized)
        val message = view.delivered.single()
        assertEquals("composer/images-sync", message.str("type"))
        assertEquals(key, message.str("draftKey"))
        // Not assertEquals, which would print both images.
        assertTrue("The images must return unchanged", Json.array(listOf(image)) == message.obj("payload")!!.arr("images"))
    }

    /** Larger than the queue of a loading page, which would reload again if it received this early. */
    private val image = ByteArray(4 * 1024 * 1024).let { bytes ->
        Json.obj("id" to "image-1", "mime" to "image/png", "filename" to "image-1.png", "size" to bytes.size,
            "url" to "data:image/png;base64,${Base64.getEncoder().encodeToString(bytes)}")
    }

    private inner class View {
        val navigations = mutableListOf<String>()
        val delivered = mutableListOf<JsonObject>()
        var resynchronized = 0
        val store = DraftImageStore(temporary.root.toPath().resolve("draft-images"))
        private val ready = AtomicBoolean(false)
        val composerFocused = AtomicBoolean(true)
        private val outbox = WebviewOutbox(
            schedule = { it() },
            send = { batch -> Json.parse(batch).asJsonArray.forEach { delivered += it.asJsonObject } },
            resynchronize = { resynchronized++ },
        )
        private val presence = ViewPresence { true }
        /** Belongs to a message that the page sent before its reload. */
        val isOnScreen = presence.current()
        val host: WebviewHost = allocate<WebviewHost>().also { host ->
            val cef = proxy<CefBrowser> { method ->
                if (method == "getURL") WebviewAssets.INDEX_URL else { navigations += method; null }
            }
            val browser = allocate<JBCefBrowser>()
            set(JBCefBrowserBase::class.java, browser, "myCefBrowser", cef)
            mapOf(
                "browser" to browser,
                "ready" to ready,
                "disposed" to AtomicBoolean(false),
                "composerFocused" to composerFocused,
                "outbound" to outbox,
                "presence" to presence,
                "onReadinessChanged" to {},
                "starters" to StarterWatch(proxy<Project> { null }) {},
                "drafts" to DraftAttachments({ host.post(it) }) { store.list("sidebar", it) },
            ).forEach { (name, value) -> set(WebviewHost::class.java, host, name, value) }
        }

        fun pageBecomesReady(perSession: Boolean, key: String?) {
            pageLoads(perSession, key)
            pageSaysReady(perSession)
        }

        /** What `renderDocument` and the page do before `ready`. */
        fun pageLoads(perSession: Boolean, key: String?) {
            outbox.documentLoading()
            if (perSession) host.drafts.select(Json.obj("key" to key, "restore" to true))
        }

        /** The `ready` steps of `VarroProjectService` that need no running IDE. */
        fun pageSaysReady(perSession: Boolean) {
            ready.set(true)
            outbox.markReady()
            host.drafts.markReady(perSession)
        }
    }

    private inline fun <reified T> allocate(): T {
        val unsafe = sun.misc.Unsafe::class.java.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null) as sun.misc.Unsafe
        return unsafe.allocateInstance(T::class.java) as T
    }

    private fun set(owner: Class<*>, target: Any, name: String, value: Any) =
        owner.getDeclaredField(name).apply { isAccessible = true }.set(target, value)

    private inline fun <reified T> proxy(crossinline call: (String) -> Any?): T =
        Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { _, method, _ -> call(method.name) } as T
}
