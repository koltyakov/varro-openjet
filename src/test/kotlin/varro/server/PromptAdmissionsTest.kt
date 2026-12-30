package varro.server

import com.google.gson.JsonElement
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import varro.protocol.*
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class PromptAdmissionsTest {
    @JvmField @Rule val temporary = TemporaryFolder()
    private val executor = Executors.newCachedThreadPool { Thread(it).apply { isDaemon = true } }
    @After fun close() { executor.shutdownNow() }

    private fun <T> background(work: () -> T): Future<T> = executor.submit(java.util.concurrent.Callable { work() })
    private fun <T> Future<T>.settled(): T = get(5, TimeUnit.SECONDS)
    private fun Future<*>.failure(): Throwable = assertThrows(ExecutionException::class.java) { settled() }.cause!!
    private fun CountDownLatch.arrive() = assertTrue(await(5, TimeUnit.SECONDS))
    private fun eventually(condition: () -> Boolean) {
        val end = System.nanoTime() + 5_000_000_000
        while (!condition()) { assertTrue("Condition was not met", System.nanoTime() < end); Thread.sleep(5) }
    }
    private fun adapter(wire: (String, String, JsonElement?) -> JsonElement?) = OpenCodeV2Adapter(
        { method, path, body, _ -> OpenCodeResponse(wire(method, path, body)) }, OpenCodeV2SessionState(temporary.newFolder().toPath()))
    private val reply = Json.obj("data" to Json.obj("id" to "one"))
    private fun OpenCodeV2Adapter.send(text: String = "", action: String = "prompt_async", id: String = "one", message: String? = null, extra: String? = null) =
        background { request("POST", "/session/$id/$action", Json.obj("command" to "test", "parts" to listOf(Json.obj("type" to "text", "text" to text))).apply {
            message?.let { addProperty("messageID", it) }
            extra?.let { addProperty("delivery", it) }
        }, RequestOptions()) }
    private fun OpenCodeV2Adapter.stop() = background { request("POST", "/session/one/abort", Json.obj(), RequestOptions()) }

    @Test fun `a holding Stop follows a failed interrupt even when their reservations overlap`() {
        val admissions = PromptAdmissions()
        val weak = admissions.reserveStop("one")
        val strong = admissions.reserveStop("one")
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val first = background { weak.run<Unit> { entered.countDown(); release.arrive(); error("offline") } }
        entered.arrive()
        val second = background { strong.run(whole = true) { assertEquals(0L, release.count); "held" } }
        release.countDown()
        assertEquals("offline", first.failure().message)
        assertEquals("held", second.settled())
    }

    @Test fun `final check can revoke a prompt after V2 setup before the native POST`() {
        val calls = CopyOnWriteArrayList<String>()
        val adapter = OpenCodeV2Adapter({ _, path, _, options ->
            options.beforePrompt?.invoke()
            calls += path
            OpenCodeResponse(reply)
        }, OpenCodeV2SessionState(temporary.newFolder().toPath()))
        assertThrows(StoppedBeforeAdmissionException::class.java) {
            adapter.request("POST", "/session/one/prompt_async", Json.obj("messageID" to "msg"),
                RequestOptions(beforePrompt = { throw StoppedBeforeAdmissionException() }))
        }
        assertEquals(listOf("/api/session/one"), calls.toList())
    }

    @Test fun `every kind of send still preparing is withheld when stopped`() {
        for (kind in listOf("prompt_async", "command", "steer", "queue")) {
            val preparing = CountDownLatch(1); val release = CountDownLatch(1)
            val calls = CopyOnWriteArrayList<String>()
            val adapter = adapter { method, path, _ ->
                if (method == "GET" && path == "/api/session/one") { preparing.countDown(); release.arrive() }
                if (method == "POST") calls += path
                reply
            }
            val send = adapter.send(action = if (kind == "command") "command" else "prompt_async", extra = kind)
            preparing.arrive()
            adapter.stop().settled()
            release.countDown()
            assertEquals(kind, "Stopped before sending.", send.failure().message)
            assertEquals(kind, listOf("/api/session/one/interrupt?resume=false"), calls.toList())
        }
    }

    @Test fun `a double Stop runs once between an in-flight admission and an immediate new send`() {
        val admitted = CountDownLatch(1); val interrupted = CountDownLatch(1)
        val calls = CopyOnWriteArrayList<String>()
        val adapter = adapter { method, path, body ->
            if (method == "POST" && path.endsWith("/prompt")) {
                val text = body.asObjectOrNull().str("text")!!
                calls += text
                if (text == "P") admitted.arrive()
            }
            if ("interrupt" in path) { calls += "stop"; interrupted.arrive() }
            reply
        }
        val first = adapter.send("P", message = "msg_p")
        eventually { calls.toList() == listOf("P") }
        val stops = listOf(adapter.stop(), adapter.stop())
        Thread.sleep(100)
        val next = adapter.send("R")
        adapter.send("other", id = "two").settled()
        assertEquals(listOf("P", "other"), calls.toList())
        admitted.countDown(); first.settled()
        eventually { calls.toList() == listOf("P", "other", "stop") }
        interrupted.countDown()
        (stops + next).forEach { it.settled() }
        assertEquals(listOf("P", "other", "stop", "R"), calls.toList())
    }

    @Test fun `only delivery of the same prompt lets Stop pass a stalled admission response`() {
        val posted = CountDownLatch(1); val response = CountDownLatch(1); val interrupts = CountDownLatch(1)
        val adapter = adapter { _, path, _ ->
            if (path.endsWith("/prompt")) { posted.countDown(); response.arrive() }
            if ("interrupt" in path) interrupts.countDown()
            reply
        }
        fun delivered(id: String) = adapter.events(Json.obj("type" to "session.inbox.delivered",
            "data" to Json.obj("sessionID" to "one", "inboxID" to id)))
        val send = adapter.send(message = "msg_first")
        posted.arrive()
        val stop = adapter.stop()
        delivered("msg_other")
        assertFalse(interrupts.await(200, TimeUnit.MILLISECONDS))
        delivered("msg_first")
        stop.settled(); send.settled()
        assertEquals(0L, interrupts.count)
        response.countDown()
    }

    @Test fun `Stop interrupts a synchronous prompt that is waiting for its turn`() {
        val waiting = CountDownLatch(1); val interrupted = CountDownLatch(1)
        val adapter = adapter { _, path, _ ->
            if (path.endsWith("/wait")) { waiting.countDown(); interrupted.arrive(); error("interrupted") }
            if ("interrupt" in path) interrupted.countDown()
            reply
        }
        val send = adapter.send(action = "prompt")
        waiting.arrive()
        adapter.stop().settled()
        assertEquals("interrupted", send.failure().message)
    }

    @Test fun `concurrent Stops share a failed interrupt and release the next send`() {
        val admissions = PromptAdmissions()
        val gate = CompletableFuture<Unit>()
        val interrupts = CopyOnWriteArrayList<String>()
        val posting = CountDownLatch(1)
        val inFlight = background { admissions.admit("one", admissions.capture()) { posting.countDown(); gate.get() } }
        posting.arrive()
        val stops = List(2) { admissions.reserveStop("one") }
            .map { stop -> background { stop.run { interrupts += "stop"; error("offline") } } }
        val next = background { admissions.admit("one", admissions.capture()) { interrupts += "next" } }
        Thread.sleep(100)
        assertTrue(interrupts.isEmpty())
        gate.complete(Unit); inFlight.settled()
        stops.forEach { assertEquals("offline", it.failure().message) }
        next.settled()
        assertEquals(listOf("stop", "next"), interrupts.toList())
    }

    @Test fun `a Stop that fails its checks or is cancelled neither withholds nor holds sends`() {
        val admissions = PromptAdmissions()
        val before = admissions.capture()
        admissions.reserveStop("one").close()
        assertEquals("sent", admissions.admit("one", before) { "sent" })
        val cancelled = AtomicBoolean()
        admissions.reserveStop("one", cancelled::get)
        val held = background { admissions.admit("one", before) { "sent" } }
        assertThrows(java.util.concurrent.TimeoutException::class.java) { held.get(150, TimeUnit.MILLISECONDS) }
        cancelled.set(true)
        assertEquals("sent", held.settled())
    }

    @Test fun `a cancelled Stop behind a hung admission sends no late interrupt`() {
        val admissions = PromptAdmissions()
        val gate = CompletableFuture<Unit>(); val posting = CountDownLatch(1); val cancelled = AtomicBoolean()
        val send = background { admissions.admit("one", admissions.capture()) { posting.countDown(); gate.get() } }
        posting.arrive()
        val stop = background { admissions.reserveStop("one", cancelled::get).run({ if (cancelled.get()) error("cancelled") }) { fail("late interrupt") } }
        Thread.sleep(50); cancelled.set(true)
        assertEquals("cancelled", stop.failure().message)
        assertEquals("next", admissions.admit("one", admissions.capture()) { "next" })
        gate.complete(Unit); send.settled()
    }
}
