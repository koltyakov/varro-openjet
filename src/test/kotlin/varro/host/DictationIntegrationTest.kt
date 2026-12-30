package varro.host

import org.junit.Assert.*
import org.junit.Test
import varro.host.HandyIntegration.Action
import varro.host.HandyIntegration.Status
import varro.protocol.*
import java.util.concurrent.CompletableFuture

class DictationIntegrationTest {
    private val missing = Provider(available = false)
    private fun integration(handy: Provider, hex: Provider, wispr: Provider = missing, close: () -> Unit = {}, local: Boolean = true) = DictationIntegration(
        handy::request, { action, listener, _ -> hex.request(action, listener) }, wispr::request,
        { target, onFailure -> HexRecording(HexLocalApi(HexIntegration.Runtime()), target, onFailure) }, { null }, {}, close, { local })
    private fun target(viewId: String, requestId: String = viewId, isOnScreen: () -> Boolean = { true }) = DictationTarget(viewId, requestId, isOnScreen) {}

    @Test fun `remote host blocks both providers and synchronous discovery rejection releases the guard`() {
        val handy = Provider(running = true); val hex = Provider()
        integration(handy, hex, local = false).apply {
            assertFalse(request(Action.START).join().available)
            dispose()
        }
        assertTrue(handy.calls.isEmpty()); assertTrue(hex.calls.isEmpty())
        var reject = true
        val integration = DictationIntegration(handy::request, { action, listener, _ ->
            if (reject) throw java.util.concurrent.RejectedExecutionException("executor stopped")
            hex.request(action, listener)
        }, missing::request, { target, onFailure -> HexRecording(HexLocalApi(HexIntegration.Runtime()), target, onFailure) })
        assertTrue(integration.request(Action.START, target = target("sidebar")).join().error!!.contains("executor stopped"))
        assertFalse(Action.START in handy.calls)
        reject = false
        assertEquals("recording", integration.request(Action.START).join().state)
    }
    private class Provider(var available: Boolean = true, var running: Boolean = false) {
        val calls = mutableListOf<Action>()
        var revision = 0L
        var listener: ((Status) -> Unit)? = null
        var state = "idle"
        var pending: CompletableFuture<Status>? = null
        fun request(action: Action, onState: ((Status) -> Unit)?): CompletableFuture<Status> {
            calls += action
            if (action != Action.STATUS) { state = if (action == Action.START) "recording" else "idle"; listener = onState }
            return pending ?: CompletableFuture.completedFuture(Status(available, running, state = state, revision = ++revision))
        }
        fun publish(state: String, revision: Long = ++this.revision) { listener?.invoke(Status(available, running, state = state, revision = revision)) }
    }

    @Test fun `provider selection prefers running Hex then running Handy then installed Hex`() {
        for ((h, x, expected) in listOf(Triple(true, true, "hex"), Triple(true, false, "handy"), Triple(false, false, "hex"))) {
            val handy = Provider(running = h); val hex = Provider(running = x)
            val integration = integration(handy, hex)
            assertEquals(expected, integration.request(Action.STATUS).join().provider)
            // A stale UI provider cannot override discovery when starting a fresh capture.
            assertEquals(expected, integration.request(Action.START, provider = if (expected == "hex") "handy" else "hex").join().provider)
            integration.dispose()
        }
    }

    @Test fun `capture owner retains finish and cancel routing and observations have monotonic revisions`() {
        val handy = Provider(running = true); val hex = Provider()
        val integration = integration(handy, hex)
        val updates = mutableListOf<Status>()
        val start = integration.request(Action.START, updates::add).join()
        hex.running = true
        handy.publish("processing")
        val processing = updates.single()
        handy.publish("recording", 0)
        assertEquals(processing, updates.last())
        assertTrue(processing.revision!! > start.revision!!)
        assertEquals("handy", integration.request(Action.CANCEL, provider = "hex").join().provider)
        assertEquals(Action.CANCEL, handy.calls.last())
        assertFalse(Action.CANCEL in hex.calls)
        assertEquals("hex", integration.request(Action.START).join().provider)
        val count = updates.size
        handy.publish("processing")
        assertEquals(count, updates.size)
    }

    @Test fun `pending status defers one click and overlapping mutations cannot replay commands`() {
        val handy = Provider(running = true)
        val hex = Provider().apply { pending = CompletableFuture() }
        val integration = integration(handy, hex)
        val status = integration.request(Action.STATUS)
        val start = integration.request(Action.START)
        hex.pending!!.complete(Status(true, false))
        hex.pending = null
        assertEquals("handy", status.join().provider)
        assertEquals("recording", start.join().state)
        handy.pending = CompletableFuture()
        val stop = integration.request(Action.STOP)
        val duplicate = integration.request(Action.CANCEL)
        handy.pending!!.complete(Status(true, true, revision = 100))
        assertEquals("idle", stop.join().state)
        assertTrue(duplicate.join().error!!.contains("pending"))
        assertFalse(Action.CANCEL in handy.calls)
    }

    @Test fun `wire validates provider and uses the new correlated protocol and disposal cancels discovery`() {
        val handy = Provider(running = true); val hex = Provider()
        var closed = false
        val integration = integration(handy, hex, close = { closed = true })
        val replies = mutableListOf<com.google.gson.JsonObject>()
        for (provider in listOf(Json.obj("provider" to "other"), Json.obj("provider" to 1), Json.obj("provider" to null),
            Json.obj("recordingId" to "recording"), Json.obj("recordingId" to null))) {
            provider.addProperty("requestId", "id"); provider.addProperty("action", "start")
            integration.handleRequest("project/sidebar", provider, replies::add)
        }
        for (id in listOf("", "x".repeat(129), 1, null)) for (action in listOf("stop", "cancel"))
            integration.handleRequest("project/sidebar", Json.obj("requestId" to "id", "action" to action, "recordingId" to id), replies::add)
        assertTrue(handy.calls.isEmpty()); assertTrue(hex.calls.isEmpty()); assertTrue(replies.isEmpty())
        integration.handleRequest("project/sidebar", Json.obj("requestId" to "id", "action" to "start"), replies::add)
        assertEquals("dictation/result", replies.single().str("type"))
        assertEquals("id", replies.single().obj("payload").str("requestId"))
        assertEquals("handy", replies.single().obj("payload").str("provider"))
        integration.dispose(); assertTrue(closed)
        assertFalse(integration.request(Action.START).join().available)

        val pendingHex = Provider().apply { pending = CompletableFuture() }
        val pending = integration(handy, pendingHex)
        val start = pending.request(Action.START)
        pending.dispose()
        pendingHex.pending!!.complete(Status(true, true))
        assertFalse(start.join().available)
        assertFalse(Action.START in pendingHex.calls)
    }

    @Test fun `Wispr Flow is used only while running and after the other apps`() {
        for ((handyRunning, wisprRunning, expected) in listOf(Triple(false, true, "wispr"), Triple(true, true, "handy"), Triple(false, false, "handy"))) {
            val integration = integration(Provider(running = handyRunning), missing, Provider(running = wisprRunning))
            assertEquals(expected, integration.request(Action.STATUS).join().provider)
        }
        assertEquals("wispr", integration(missing, missing, Provider()).request(Action.STATUS).join().provider)
        assertEquals("handy", integration(missing, missing).request(Action.STATUS).join().provider)
    }

    @Test fun `a Handy or Wispr Flow recording shows only in the view that started it`() {
        for (provider in listOf("handy", "wispr")) {
            val app = Provider(running = true)
            val integration = if (provider == "handy") integration(app, missing) else integration(missing, missing, app)
            app.pending = CompletableFuture()
            val start = integration.request(Action.START, target = target("one/sidebar"))
            // Another view can ask for status before the start completes.
            val during = integration.request(Action.STATUS, target = target("two/sidebar"))
            app.pending!!.also { app.pending = null }.complete(Status(true, true, revision = 1))
            assertEquals("recording", start.join().state)
            val name = if (provider == "handy") "Handy" else "Wispr Flow"
            for (status in listOf(during.join()) + Action.entries.map { integration.request(it, provider = provider, target = target("two/sidebar")).join() }) {
                assertEquals("idle", status.state); assertFalse(status.running); assertNull(status.revision)
                assertTrue(status.disabledReason!!.endsWith("in another Varro view."))
            }
            assertEquals("$name is recording in another Varro view.", integration.request(Action.STATUS, target = target("two/sidebar")).join().disabledReason)
            assertEquals(listOf(Action.STATUS, Action.START), app.calls)
            assertEquals("recording", integration.request(Action.STATUS, target = target("one/sidebar")).join().state)
            integration.request(Action.STOP, provider = provider, target = target("one/sidebar")).join()
            integration.request(Action.STATUS, target = target("two/sidebar")).join().let { assertTrue(it.running); assertEquals(provider, it.provider) }
        }
    }

    @Test fun `hiding a view frees a Handy recording but Wispr Flow keeps its own until it ends`() {
        val handy = Provider(running = true)
        integration(handy, missing).apply {
            request(Action.START, target = target("editor")).join()
            release("editor")
            assertEquals("recording", request(Action.STATUS, target = target("sidebar")).join().state)
            assertEquals("idle", request(Action.STOP, target = target("sidebar")).join().state)
        }
        val flow = Provider(running = true)
        integration(missing, missing, flow).apply {
            request(Action.START, target = target("editor")).join()
            release("editor")
            assertFalse(request(Action.STATUS, target = target("sidebar")).join().running)
            flow.state = "idle"; flow.publish("idle")
            assertTrue(request(Action.STATUS, target = target("sidebar")).join().running)
        }
    }

    @Test fun `a queued start cannot open the microphone after its chat was hidden or reloaded`() {
        val handy = Provider(running = true)
        val integration = integration(handy, missing)
        var ready = true
        val presence = ViewPresence { ready }
        val queue = java.util.ArrayDeque<() -> Unit>()
        val replies = mutableListOf<com.google.gson.JsonObject>()
        fun click(action: String) {
            // Like WebviewHost: the page is identified on arrival, and the message runs later.
            val isOnScreen = presence.current()
            queue += { integration.handleRequest("editor", Json.obj("requestId" to "click", "action" to action), replies::add, isOnScreen) }
        }
        fun leave(reload: Boolean) { presence.left(); ready = !reload; integration.release("editor") }

        for (reload in listOf(true, false)) {
            click("start")
            leave(reload)
            // The new page can be up before the old click runs.
            ready = true
            queue.poll()()
            assertFalse(Action.START in handy.calls)
            assertEquals("idle", replies.last().obj("payload").str("state"))
        }

        // The page went away while Varro was still looking for a dictation app.
        handy.pending = CompletableFuture()
        click("start"); queue.poll()()
        leave(reload = true)
        handy.pending!!.also { handy.pending = null }.complete(Status(true, true, revision = 50))
        assertFalse(Action.START in handy.calls)

        ready = true
        click("start"); queue.poll()()
        assertEquals("recording", replies.last().obj("payload").str("state"))
        // A page that is gone can still end what it started.
        click("cancel"); presence.left(); queue.poll()()
        assertEquals(Action.CANCEL, handy.calls.last())
    }

    @Test fun `a late cleanup never reaches an app and unordered failures are not hidden by older observations`() {
        val handy = Provider(running = true)
        val integration = integration(handy, missing)
        integration.request(Action.START, target = target("sidebar", "new")).join()
        val calls = handy.calls.size
        for (action in listOf(Action.STOP, Action.CANCEL))
            assertEquals("idle", integration.request(action, provider = "hex", target = target("sidebar", "end"), recordingId = "old").join().state)
        assertEquals(calls, handy.calls.size)
        handy.pending = CompletableFuture.completedFuture(Status(true, false, "Status failed"))
        assertEquals("Status failed", integration.request(Action.STATUS, target = target("sidebar")).join().error)
    }
}
