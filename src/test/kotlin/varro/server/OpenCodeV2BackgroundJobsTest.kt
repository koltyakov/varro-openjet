package varro.server

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import varro.protocol.*
import java.util.concurrent.CancellationException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class OpenCodeV2BackgroundJobsTest {
    @JvmField @Rule val temporary = TemporaryFolder()
    private fun job(kind: String = "shell", owner: String = "ses_root", status: String = "running") = Json.obj(
        "kind" to kind, "id" to "job_$kind", "sessionID" to owner, "status" to status, "time" to Json.obj("started" to 10),
    ).apply {
        when (kind) {
            "shell" -> { addProperty("shellID", "sh_one"); addProperty("command", "npm test") }
            "subagent" -> { addProperty("childSessionID", "ses_child"); addProperty("agent", "explore"); addProperty("description", "Inspect project") }
            "image" -> { addProperty("path", "/repo/image.png"); addProperty("model", "fixture/image") }
            "video" -> addProperty("path", "/repo/video.mp4")
        }
    }
    private fun shell() = Json.obj("id" to "sh_one", "status" to "running", "command" to "npm test",
        "metadata" to Json.obj("sessionID" to "ses_root"), "time" to Json.obj("started" to 10))

    private inner class Fixture(initial: List<JsonObject> = emptyList()) {
        var jobs: JsonElement = Json.array(initial)
        var shells = listOf(shell())
        var selectedShell = shell()
        var active = Json.obj()
        var jobFailure: String? = null
        var cancelFailure: String? = null
        var interruptFailure: String? = null
        var onCancel: ((String) -> Unit)? = null
        var ancestryFailure: String? = null
        var onJobs: (() -> Unit)? = null
        var settle: (Long) -> Unit = {}
        val calls = mutableListOf<String>()
        val requests = mutableListOf<Pair<String, String>>()
        val sessions = mutableMapOf(
            "ses_root" to Json.obj("id" to "ses_root", "location" to Json.obj("directory" to "/repo")),
            "ses_child" to Json.obj("id" to "ses_child", "parentID" to "ses_root", "location" to Json.obj("directory" to "/repo")),
            "ses_nested" to Json.obj("id" to "ses_nested", "parentID" to "ses_child", "location" to Json.obj("directory" to "/nested")),
            "ses_other" to Json.obj("id" to "ses_other", "location" to Json.obj("directory" to "/other")),
        )
        val adapter = OpenCodeV2Adapter({ method, path, _, _ ->
            synchronized(calls) { calls.add(path); requests.add(method to path) }
            OpenCodeResponse(Json.obj("data" to when (val route = path.substringBefore('?')) {
                "/api/session/active" -> active
                "/api/shell" -> shells
                "/api/shell/sh_one" -> {
                    if (method == "DELETE") jobs = Json.array(emptyList<String>())
                    selectedShell
                }
                "/api/experimental/job" -> {
                    val captured = jobs.deepCopy()
                    onJobs?.invoke()
                    jobFailure?.let { error(it) }
                    captured
                }
                "/api/session/ses_root/interrupt" -> interruptFailure?.let { error(it) } ?: true
                else -> if (Regex("/api/experimental/job/[^/]+/cancel").matches(route)) {
                    cancelFailure?.let { error(it) }
                    val id = route.split('/')[4]
                    onCancel?.invoke(id) ?: synchronized(calls) {
                        jobs = Json.array(jobs.asJsonArray.filter { it.asJsonObject.str("id") != id })
                    }
                    null
                } else {
                    ancestryFailure?.let { error(it) }
                    sessions[route.removePrefix("/api/session/")] ?: error("404 session not found")
                }
            }))
        }, OpenCodeV2SessionState(temporary.newFolder().toPath()), waitForStop = { settle(it) }).apply { setServerVersion("2.2.6") }
        fun status(options: RequestOptions = RequestOptions(directory = "/repo")) = adapter.request("GET", "/session/status", null, options).data.asObjectOrNull()!!
        fun event(type: String, data: JsonObject) = adapter.events(Json.obj("type" to type, "data" to data, "location" to Json.obj("directory" to "/repo")))
    }

    @Test fun `native shell subagent image and Code Mode jobs restore waiting for owners and ancestors`() {
        for (kind in listOf("shell", "subagent", "image", "codemode", "video")) {
            val fixture = Fixture(listOf(job(kind, "ses_nested"), job(kind, "ses_other")))
            fixture.shells = emptyList()
            val status = fixture.status()
            assertEquals(setOf("ses_root", "ses_child"), status.keySet())
            assertEquals(true, status.obj("ses_root").bool("background"))
            assertEquals(10L, status.obj("ses_root").long("backgroundStartedAt"))
            if (kind == "codemode") assertEquals("Code Mode script", status.obj("ses_root").str("backgroundCommand"))
            if (kind == "video") assertEquals("/repo/video.mp4", status.obj("ses_root").str("backgroundCommand"))
            assertEquals(1, fixture.calls.count { it == "/api/session/ses_root" })
            assertEquals(1, fixture.calls.count { it == "/api/session/ses_nested" })
        }
    }

    @Test fun `Code Mode titles and native idle preserve waiting until consumption`() {
        for (outcome in listOf("running", "completed", "error", "cancelled")) {
            val fixture = Fixture(listOf(job("codemode", status = outcome).apply { addProperty("title", "Check the build") }))
            fixture.shells = emptyList()
            if (outcome == "cancelled") {
                assertEquals(Json.obj(), fixture.status())
                continue
            }
            assertEquals("Check the build", fixture.status().obj("ses_root").str("backgroundCommand"))
            val idle = fixture.event("session.status.updated", Json.obj("sessionID" to "ses_root", "status" to Json.obj("type" to "idle"))).single()
            assertEquals(true, idle.obj("properties").obj("status").bool("background"))
            assertEquals("busy", idle.obj("properties").obj("status").str("type"))
        }
    }

    @Test fun `waiting work is labelled by kind with the subagent session`() {
        for ((kind, expected) in listOf("shell" to null, "subagent" to "subagent", "codemode" to "task", "video" to "task", "image" to "task")) {
            val fixture = Fixture(listOf(job(kind)))
            fixture.shells = emptyList()
            val status = fixture.status().obj("ses_root")!!
            assertEquals(kind, "busy", status.str("type"))
            assertEquals(kind, expected, status.str("backgroundKind"))
            assertEquals(kind, if (kind == "subagent") "ses_child" else null, status.str("backgroundSessionID"))
            if (expected == null) assertFalse(status.has("backgroundKind"))
            val idle = fixture.event("session.status.updated", Json.obj("sessionID" to "ses_root", "status" to Json.obj("type" to "idle"))).single()
                .obj("properties").obj("status")!!
            assertEquals(kind, true, idle.bool("background"))
            assertEquals(kind, expected, idle.str("backgroundKind"))
            assertEquals(kind, if (kind == "subagent") "ses_child" else null, idle.str("backgroundSessionID"))
            if (expected == null) assertFalse(idle.has("backgroundKind") || idle.has("backgroundSessionID"))
        }
    }

    @Test fun `mixed shells and subagents describe the work named by the status`() {
        val status = Fixture(listOf(job("subagent"), job())).status().obj("ses_root")!!
        assertEquals("Inspect project", status.str("backgroundCommand"))
        assertEquals("subagent", status.str("backgroundKind"))
        assertEquals("ses_child", status.str("backgroundSessionID"))
    }

    @Test fun `shell exit after subagent completion keeps the shell command without a kind`() {
        val work = OpenCodeV2BackgroundWork { 0 }
        work.observe("shell.created", Json.obj("info" to shell()), "/repo")
        work.reconcile(listOf(shell()), emptySet(), "/repo", work.snapshotVersion(), nativeJobs = mapOf("ses_root" to listOf(job("subagent"))))
        assertEquals(BackgroundWorkSummary("Inspect project", "subagent", "ses_child"), work.describe("ses_root"))
        work.reconcile(listOf(shell()), emptySet(), "/repo", work.snapshotVersion(), nativeJobs = emptyMap())
        work.observe("shell.exited", Json.obj("id" to "sh_one"), "/repo")
        assertTrue(work.isWaiting("ses_root"))
        assertEquals(BackgroundWorkSummary("npm test"), work.describe("ses_root"))
    }

    @Test fun `native empty snapshot excludes ordinary shells and cancelled jobs`() {
        assertEquals(Json.obj(), Fixture().status())
        assertEquals(Json.obj(), Fixture(listOf(job(status = "cancelled"))).status())
    }

    @Test fun `completed and errored jobs wait until consumption and completion handoff`() {
        for (outcome in listOf("completed", "error")) for (kind in listOf("image", "codemode", "video")) {
            var now = 0L
            val work = OpenCodeV2BackgroundWork { now }
            val jobs = mapOf("ses_root" to listOf(job(kind, status = outcome)))
            assertEquals(listOf("ses_root"), work.reconcile(emptyList(), emptySet(), "/repo", work.snapshotVersion(), nativeJobs = jobs))
            now = 60000
            work.reconcile(emptyList(), emptySet(), "/repo", work.snapshotVersion(), nativeJobs = jobs)
            assertTrue(work.isWaiting("ses_root"))
            work.reconcile(emptyList(), emptySet(), "/repo", work.snapshotVersion(), nativeJobs = emptyMap())
            now += 2000
            work.reconcile(emptyList(), emptySet(), "/repo", work.snapshotVersion(), nativeJobs = emptyMap())
            assertFalse(work.isWaiting("ses_root"))
        }
    }

    @Test fun `active execution is busy without background flag`() {
        val fixture = Fixture(listOf(job("image")))
        fixture.active = Json.obj("ses_root" to Json.obj("type" to "running"))
        assertEquals(Json.obj("ses_root" to Json.obj("type" to "busy")), fixture.status())
    }

    @Test fun `service choices exclude only shells and survive descendant reload`() {
        val fixture = Fixture(listOf(job(), job("subagent")))
        fixture.adapter.request("PATCH", "/session/ses_root/background-process/sh_one", Json.obj("service" to true), RequestOptions(directory = "/repo"))
        assertEquals("Inspect project", fixture.status().obj("ses_root").str("backgroundCommand"))
        fixture.jobs = Json.array(listOf(job()))
        fixture.event("session.step.started", Json.obj("sessionID" to "ses_root"))
        assertEquals("idle", fixture.status().obj("ses_root").str("type"))
        fixture.sessions["ses_root"]!!.apply { addProperty("parentID", "ses_child"); obj("location")!!.addProperty("directory", "/nested") }
        fixture.sessions["ses_child"]!!.remove("parentID")
        fixture.shells = emptyList()
        fixture.adapter.reset(); fixture.adapter.setServerVersion("2.2.6")
        assertEquals(Json.obj(), fixture.status())
    }

    @Test fun `persistent shells are services on creation and reload unless explicitly awaited`() {
        val f = Fixture(listOf(job().apply { addProperty("persistent", true) }))
        f.selectedShell.obj("metadata")!!.addProperty("persistent", true)
        f.shells = listOf(f.selectedShell)
        f.event("shell.created", Json.obj("info" to f.selectedShell))
        f.event("session.execution.succeeded", Json.obj("sessionID" to "ses_root"))
        assertFalse(f.backgroundPending())
        assertEquals(1, f.adapter.backgroundServiceCount("ses_root"))
        val path = "/session/ses_root/background-process"
        fun service() = f.adapter.request("GET", path, null, RequestOptions()).data!!.asJsonArray.single().asObjectOrNull().bool("service")
        assertEquals(Json.obj("type" to "idle", "backgroundServices" to 1), f.status().obj("ses_root"))
        assertEquals(true, service())
        f.adapter.request("PATCH", "$path/sh_one", Json.obj("service" to false), RequestOptions(directory = "/repo"))
        f.adapter.reset()
        f.adapter.setServerVersion("2.6.1")
        assertEquals(true, f.status().obj("ses_root").bool("background"))
        assertNull(service())
        assertEquals(listOf(interrupt, list, quiet("job_shell"), interrupt, list), f.stop())
    }

    @Test fun `a persistent child job without a local shell does not keep ancestors busy`() {
        val f = Fixture(listOf(job(owner = "ses_nested").apply { addProperty("persistent", true) }))
        f.shells = emptyList()
        assertEquals(Json.obj(), f.status())
    }

    @Test fun `Stop protects a shell first reported persistent during cancellation but process stop cancels it`() {
        val f = Fixture(listOf(job(), job("video")))
        f.adapter.setServerVersion("2.6.1")
        assertTrue(f.status().obj("ses_root").bool("background") == true)
        f.jobs = Json.array(listOf(job().apply { addProperty("persistent", true) }, job("video")))
        assertEquals(listOf(interrupt, list, quiet("job_video"), interrupt, list), f.stop())
        assertEquals(listOf(readShell, shellJobs, cancel("job_shell")), f.stopProcess())
    }

    @Test fun `older unidentified and prerelease servers do not probe native jobs`() {
        for (version in listOf(null, "2.0.5", "2.2.5", "2.2.6-beta.1")) {
            val fixture = Fixture()
            fixture.adapter.setServerVersion(version)
            assertEquals(true, fixture.status().obj("ses_root").bool("background"))
            assertFalse(fixture.calls.contains("/api/experimental/job"))
        }
    }

    @Test fun `missing route falls back until reconnect or version change`() {
        for (reconnect in listOf(true, false)) {
            val fixture = Fixture()
            fixture.jobFailure = "404 route not found"
            fixture.status(); fixture.status()
            assertEquals(1, fixture.calls.count { it == "/api/experimental/job" })
            fixture.jobFailure = null
            if (reconnect) fixture.event("server.connected", Json.obj()) else fixture.adapter.setServerVersion("2.2.7")
            fixture.event("session.step.started", Json.obj("sessionID" to "ses_root"))
            assertEquals(Json.obj(), fixture.status())
            assertEquals(2, fixture.calls.count { it == "/api/experimental/job" })
        }
    }

    @Test fun `authentication transport malformed and ancestry errors preserve pending work`() {
        for (failure in listOf("401 Unauthorized", "500 unavailable", "network failed", "ancestry", "malformed", "malformed-video", "malformed-shell", "malformed-session")) {
            val fixture = Fixture(listOf(job("image")))
            fixture.status()
            when (failure) {
                "ancestry" -> fixture.ancestryFailure = "503 ancestry unavailable"
                "malformed" -> fixture.jobs = Json.array(listOf(Json.obj("kind" to "image")))
                "malformed-video" -> fixture.jobs = Json.array(listOf(job("video").apply { remove("path") }))
                "malformed-shell" -> fixture.jobs = Json.array(listOf(job().apply { addProperty("persistent", "false") }))
                "malformed-session" -> fixture.sessions["ses_root"]!!.remove("location")
                else -> fixture.jobFailure = failure
            }
            assertThrows(Exception::class.java) { fixture.status() }
            val event = fixture.event("session.execution.succeeded", Json.obj("sessionID" to "ses_root")).single()
            assertEquals(true, event.obj("properties").obj("status").bool("background"))
        }
    }

    @Test fun `cyclic ancestry is bounded and deleted sessions are ignored`() {
        val fixture = Fixture(listOf(job("image", "ses_nested"), job("subagent", "ses_deleted")))
        fixture.sessions["ses_root"]!!.addProperty("parentID", "ses_nested")
        assertEquals(setOf("ses_root", "ses_child"), fixture.status().keySet())
        assertEquals(1, fixture.calls.count { it == "/api/session/ses_root" })
    }

    @Test fun `live shell creation exit interruption and reset win over in flight jobs`() {
        for (mutation in listOf("create", "exit", "interrupt", "reset", "cancel")) {
            val fixture = Fixture(if (mutation == "create") emptyList() else listOf(job()))
            fixture.shells = emptyList()
            if (mutation == "exit") fixture.event("shell.created", Json.obj("info" to shell()))
            var cancelled = false
            fixture.onJobs = {
                when (mutation) {
                    "create" -> { fixture.event("shell.created", Json.obj("info" to shell())); fixture.event("session.execution.succeeded", Json.obj("sessionID" to "ses_root")) }
                    "exit" -> fixture.event("shell.exited", Json.obj("id" to "sh_one"))
                    "interrupt" -> fixture.event("session.execution.interrupted", Json.obj("sessionID" to "ses_root"))
                    "reset" -> fixture.adapter.reset()
                    "cancel" -> cancelled = true
                }
            }
            when (mutation) {
                "reset" -> assertThrows(IllegalStateException::class.java) { fixture.status() }
                "cancel" -> assertThrows(CancellationException::class.java) { fixture.status(RequestOptions(directory = "/repo", isCancelled = { cancelled })) }
                "create" -> assertEquals(true, fixture.status().obj("ses_root").bool("background"))
                else -> assertEquals(Json.obj(), fixture.status())
            }
        }
    }

    @Test fun `native video titles take precedence over the output path`() {
        val fixture = Fixture(listOf(job("video").apply { addProperty("title", "Render the demo") }))
        fixture.shells = emptyList()
        assertEquals("Render the demo", fixture.status().obj("ses_root").str("backgroundCommand"))
    }

    private val list = "GET" to "/api/experimental/job?sessionID=ses_root&descendants=true&status=running"
    private val interrupt = "POST" to "/api/session/ses_root/interrupt?resume=false"
    private val deleteShell = "DELETE" to "/api/shell/sh_one?location%5Bdirectory%5D=%2Frepo"
    private val readShell = "GET" to deleteShell.second
    private val shellJobs = "GET" to "/api/experimental/job?sessionID=ses_root&kind=shell&status=running"
    private fun Fixture.stopProcess(): List<Pair<String, String>> {
        val from = requests.size
        assertEquals(true, adapter.request("DELETE", "/session/ses_root/background-process/sh_one", null,
            RequestOptions(directory = "/repo")).data?.asBoolean)
        return requests.drop(from)
    }
    private fun cancel(id: String) = "POST" to "/api/experimental/job/$id/cancel"
    private fun quiet(id: String) = "POST" to "${cancel(id).second}?quiet=true"
    private fun Fixture.stop(hold: Boolean = true): List<Pair<String, String>> {
        val from = requests.size
        assertEquals(true, adapter.request("POST", "/session/ses_root/abort", Json.obj("hold" to hold), RequestOptions(directory = "/repo")).data?.asBoolean)
        return requests.drop(from)
    }

    @Test fun `a turn interrupt leaves jobs alone unless waiting for background work`() {
        val f = Fixture(listOf(job()))
        f.adapter.setServerVersion("2.4.0")
        assertEquals(listOf(interrupt), f.stop(false))
        assertTrue(f.status().obj("ses_root").bool("background") == true)
        assertEquals(listOf(interrupt, list, quiet("job_shell"), interrupt, list), f.stop(false))
    }

    @Test fun `a new prompt during listing or cancellation ends Stop before the next action`() {
        for (listing in listOf(false, true)) {
            val f = Fixture(listOf(job()))
            f.adapter.setServerVersion("2.4.0")
            fun prompt() {
                f.event("session.inbox.enqueued", Json.obj("sessionID" to "ses_root", "inboxID" to "new",
                    "item" to Json.obj("type" to "user")))
            }
            if (listing) f.onJobs = ::prompt else f.onCancel = { prompt() }
            assertEquals(if (listing) listOf(interrupt, list) else listOf(interrupt, list, quiet("job_shell")), f.stop())
        }
    }

    @Test fun `guard limits late wakeups ignores old events and ends on intentional input or expiry`() {
        var now = 1000L
        var stopped = true
        val pending = ArrayDeque<Runnable>()
        val calls = mutableListOf<String>()
        val adapter = OpenCodeV2Adapter({ _, path, _, options ->
            assertTrue(options.unscoped)
            calls.add(path)
            OpenCodeResponse(Json.obj())
        }, OpenCodeV2SessionState(temporary.newFolder().toPath()), delayGuard = { delay, task ->
            assertEquals(300L, delay)
            pending.add(task)
        }, clock = { now }).apply { isStopped = { stopped } }
        fun stop() {
            adapter.request("POST", "/session/ses_root/abort", Json.obj("hold" to true), RequestOptions())
            calls.clear()
        }
        fun event(input: String? = null, created: Long = now, message: String = "msg_user") {
            val item = Json.obj("type" to if (input == "goal") "synthetic" else input,
                "payload" to Json.obj("metadata" to Json.obj("source" to input)))
            adapter.events(Json.obj("type" to if (input == null) "session.execution.started" else "session.inbox.enqueued",
                "created" to created, "data" to Json.obj("sessionID" to "ses_root", "inboxID" to message, "item" to item)))
        }
        fun drain() { while (pending.isNotEmpty()) pending.removeFirst().run() }
        stop()
        event(created = 999)
        event("user", 999)
        event("synthetic")
        event("user", message = "msg_lateVrAuto")
        repeat(8) { event() }
        assertEquals(5, pending.size)
        assertTrue(calls.isEmpty())
        drain()
        assertEquals(List(5) { interrupt.second }, calls)
        stop()
        event()
        stopped = false
        drain()
        assertTrue(calls.isEmpty())
        stopped = true
        for (input in listOf("user", "compaction", "move", "goal")) {
            stop()
            event()
            event(input)
            event()
            drain()
            assertTrue(input, calls.isEmpty())
        }
        stop()
        now += 30_001
        event()
        drain()
        assertTrue(calls.isEmpty())
    }

    @Test fun `another app resuming during cancellation ends Stop but an unshared Stop finishes`() {
        for (shared in listOf(true, false)) {
            val f = Fixture(listOf(job()))
            f.adapter.setServerVersion("2.4.0")
            var stopped = shared
            f.adapter.isStopped = { stopped }
            f.onCancel = { stopped = false; f.jobs = Json.array(emptyList<String>()) }
            assertEquals(listOf(interrupt, list, quiet("job_shell")) + if (shared) emptyList() else listOf(interrupt, list), f.stop())
        }
    }

    @Test fun `the guard waits for a slow resume before it decides`() {
        for (succeeds in listOf(true, false)) {
            var interruptions = 0
            val tasks = mutableListOf<Runnable>()
            val adapter = OpenCodeV2Adapter({ _, path, _, _ ->
                OpenCodeResponse(when {
                    path.endsWith("/inbox") -> Json.obj("data" to listOf(Json.obj("id" to "msg", "type" to "user", "delivery" to "steer")))
                    path.endsWith("resume=true") -> {
                        tasks.single().run()
                        assertEquals(1, interruptions)
                        if (succeeds) null else error("offline")
                    }
                    else -> { interruptions++; null }
                })
            }, OpenCodeV2SessionState(temporary.newFolder().toPath()), delayGuard = { _, task -> tasks.add(task) })
            adapter.request("POST", "/session/one/abort", Json.obj("hold" to true), RequestOptions())
            adapter.events(Json.obj("type" to "session.execution.started", "data" to Json.obj("sessionID" to "one")))
            runCatching { adapter.request("POST", "/session/one/resume-steering", null, RequestOptions()) }
            assertEquals(if (succeeds) 1 else 2, interruptions)
        }
    }

    @Test fun `only a successful steering resume releases the guard`() {
        for (result in listOf("failed", "empty", "ok")) {
            var interruptions = 0
            val tasks = mutableListOf<Runnable>()
            val adapter = OpenCodeV2Adapter({ _, path, _, _ ->
                OpenCodeResponse(when {
                    path.endsWith("/inbox") -> Json.obj("data" to if (result == "empty") emptyList() else
                        listOf(Json.obj("id" to "msg", "type" to "user", "delivery" to "steer")))
                    path.endsWith("resume=true") -> if (result == "failed") error("offline") else null
                    else -> { interruptions++; null }
                })
            }, OpenCodeV2SessionState(temporary.newFolder().toPath()), delayGuard = { _, task -> tasks.add(task) })
            adapter.request("POST", "/session/one/abort", Json.obj("hold" to true), RequestOptions())
            adapter.events(Json.obj("type" to "session.execution.started", "data" to Json.obj("sessionID" to "one")))
            fun resume() = adapter.request("POST", "/session/one/resume-steering", null, RequestOptions())
            if (result == "failed") assertThrows(IllegalStateException::class.java) { resume() }
            else assertEquals(result == "ok", resume().data!!.asBoolean)
            tasks.single().run()
            assertEquals(result, if (result == "ok") 1 else 2, interruptions)
        }
    }

    @Test fun `job still listed after cancellation gets one settling window`() {
        val f = Fixture(listOf(job()))
        f.adapter.setServerVersion("2.4.0")
        f.onCancel = {}
        f.settle = { delay ->
            assertEquals(250L, delay)
            f.jobs = Json.array(emptyList<String>())
        }
        assertEquals(listOf(interrupt, list, quiet("job_shell"), interrupt, list, list), f.stop())
    }
    private fun Fixture.backgroundPending() = event("session.status.updated", Json.obj("sessionID" to "ses_root", "status" to Json.obj("type" to "idle")))
        .single().obj("properties").obj("status").bool("background") == true

    @Test fun `explicit process stop cancels only its running job even for a service`() {
        for (service in listOf(false, true)) {
            val fixture = Fixture(listOf(job().apply { addProperty("shellID", "sh_other") },
                job(owner = "ses_child"), job(status = "completed"), job("subagent"), job()))
            fixture.adapter.setServerVersion("2.4.0")
            fixture.adapter.request("PATCH", "/session/ses_root/background-process/sh_one", Json.obj("service" to service), RequestOptions(directory = "/repo"))
            assertEquals(listOf(readShell, shellJobs, cancel("job_shell")), fixture.stopProcess())
            assertEquals(0, fixture.adapter.backgroundServiceCount("ses_root"))
        }
    }

    @Test fun `explicit process stop falls back to shell deletion only for missing jobs or unsupported cancellation`() {
        for (reason in listOf("old", "absent", "list", "cancel")) {
            val fixture = Fixture(if (reason == "absent") emptyList() else listOf(job()))
            if (reason != "old") fixture.adapter.setServerVersion("2.5.1")
            if (reason == "list") fixture.jobFailure = "404 Not Found"
            if (reason == "cancel") fixture.cancelFailure = "404 Not Found"
            val calls = mutableListOf(readShell)
            if (reason != "old") calls += shellJobs
            if (reason == "cancel") calls += cancel("job_shell")
            assertEquals(calls + deleteShell, fixture.stopProcess())
        }
    }

    @Test fun `a mismatched shell or job API failure never deletes or forgets the selected service`() {
        for (reason in listOf("id", "owner", "list", "cancel")) {
            val fixture = Fixture(listOf(job()))
            fixture.adapter.setServerVersion("2.5.1")
            fixture.adapter.request("PATCH", "/session/ses_root/background-process/sh_one", Json.obj("service" to true), RequestOptions(directory = "/repo"))
            when (reason) {
                "id" -> fixture.selectedShell.addProperty("id", "sh_other")
                "owner" -> fixture.selectedShell.obj("metadata")!!.addProperty("sessionID", "ses_other")
                "list" -> fixture.jobFailure = "500 Error"
                "cancel" -> fixture.cancelFailure = "500 Error"
            }
            val failure = assertThrows(IllegalStateException::class.java) { fixture.stopProcess() }
            if (reason == "id" || reason == "owner") {
                assertEquals("404 Background process not found", failure.message)
                assertFalse(fixture.requests.contains(shellJobs))
            } else assertEquals("500 Error", failure.message)
            assertFalse(fixture.requests.contains(deleteShell))
            assertEquals(1, fixture.adapter.backgroundServiceCount("ses_root"))
        }
    }

    @Test fun `Stop cancels running jobs including descendants instead of deleting their shells on 2_4`() {
        val fixture = Fixture(listOf(job(), job("codemode"), job("video", "ses_child"), job("image", status = "completed")))
        fixture.adapter.setServerVersion("2.4.0")
        assertEquals(true, fixture.status().obj("ses_root").bool("background"))
        val calls = fixture.stop()
        assertEquals(listOf(interrupt, list), calls.take(2))
        assertEquals(listOf(quiet("job_codemode"), quiet("job_shell"), quiet("job_video")), calls.drop(2).dropLast(2).sortedBy { it.second })
        assertEquals(listOf(interrupt, list), calls.takeLast(2))
        assertFalse(fixture.backgroundPending())
    }

    @Test fun `Stop keeps a service shell job running while cancelling other work`() {
        val fixture = Fixture(listOf(job(), job("video")))
        fixture.adapter.setServerVersion("2.4.1")
        fixture.adapter.request("PATCH", "/session/ses_root/background-process/sh_one", Json.obj("service" to true), RequestOptions(directory = "/repo"))
        val status = fixture.status().obj("ses_root")
        assertEquals(true, status.bool("background"))
        assertEquals(1L, status.long("backgroundServices"))
        assertEquals(listOf(interrupt, list, quiet("job_video"), interrupt, list), fixture.stop())
        assertEquals(1, fixture.adapter.backgroundServiceCount("ses_root"))
    }

    @Test fun `older and prerelease servers keep shell-only Stop without probing cancellation`() {
        for (version in listOf("2.2.6", "2.3.2", "2.4.0-beta.1")) {
            val fixture = Fixture(listOf(job(), job("video")))
            fixture.adapter.setServerVersion(version)
            assertEquals(true, fixture.status().obj("ses_root").bool("background"))
            assertEquals(listOf(interrupt, deleteShell, interrupt), fixture.stop())
        }
    }

    @Test fun `missing job routes fall back to deleting shells`() {
        for (missing in listOf("list", "cancel")) {
            val fixture = Fixture(listOf(job()))
            fixture.adapter.setServerVersion("2.4.0")
            assertEquals(true, fixture.status().obj("ses_root").bool("background"))
            if (missing == "list") fixture.jobFailure = "404 Not Found" else fixture.cancelFailure = "404 Not Found"
            val expected = if (missing == "list") listOf(interrupt, list, deleteShell, interrupt)
                else listOf(interrupt, list, quiet("job_shell"), deleteShell, interrupt, list)
            assertEquals(expected, fixture.stop())
        }
    }

    @Test fun `interrupt brackets all cancellations and reports failures by command`() {
        val fixture = Fixture(listOf(job("video"), job()))
        fixture.adapter.setServerVersion("2.4.0")
        assertEquals(true, fixture.status().obj("ses_root").bool("background"))
        fixture.cancelFailure = "500 Storage is read-only"
        val from = fixture.requests.size
        val failure = assertThrows(Exception::class.java) {
            fixture.adapter.request("POST", "/session/ses_root/abort", Json.obj(), RequestOptions(directory = "/repo"))
        }
        assertTrue(failure.message.orEmpty().contains("500 Storage is read-only"))
        assertTrue(failure.message.orEmpty().contains("npm test"))
        val calls = fixture.requests.drop(from)
        assertEquals(listOf(interrupt, list), calls.take(2))
        assertEquals(listOf(quiet("job_shell"), quiet("job_video")), calls.drop(2).dropLast(1).sortedBy { it.second })
        assertEquals(interrupt, calls.last())
        assertTrue(fixture.backgroundPending())
    }

    @Test fun `one slow cancellation does not block stopping other commands`() {
        val fixture = Fixture(listOf(job("video"), job()))
        fixture.adapter.setServerVersion("2.4.0")
        val started = CountDownLatch(2)
        fixture.onCancel = {
            started.countDown()
            check(started.await(2, TimeUnit.SECONDS)) { "A cancellation blocked its sibling" }
            synchronized(fixture.calls) { fixture.jobs = Json.array(emptyList<String>()) }
        }
        fixture.stop()
        assertEquals(0L, started.count)
    }

    @Test fun `Stop interrupts and cancels a running session too`() {
        val fixture = Fixture(listOf(job("video")))
        fixture.shells = emptyList()
        fixture.adapter.setServerVersion("2.4.0")
        fixture.active = Json.obj("ses_root" to Json.obj("type" to "running"))
        assertEquals("busy", fixture.status().obj("ses_root").str("type"))
        assertEquals(listOf(interrupt, list, quiet("job_video"), interrupt, list), fixture.stop())
    }

    @Test fun `each side of Stop still runs when the other fails`() {
        val fixture = Fixture(listOf(job()))
        fixture.adapter.setServerVersion("2.4.0")
        fixture.jobFailure = "503 unavailable"
        assertTrue(assertThrows(Exception::class.java) { fixture.stop() }.message!!.contains("503 unavailable"))
        assertEquals(listOf(interrupt, list), fixture.requests)
        fixture.jobFailure = null
        fixture.interruptFailure = "offline"
        assertEquals("offline", assertThrows(Exception::class.java) { fixture.stop() }.message)
        assertTrue(quiet("job_shell") in fixture.requests)
    }

    @Test fun `Stop catches late commands within three passes and names confirmed survivors`() {
        val fixture = Fixture(listOf(job("video")))
        fixture.adapter.setServerVersion("2.4.0")
        fixture.onCancel = { fixture.jobs = Json.array(listOf(job())) }
        assertTrue(assertThrows(Exception::class.java) { fixture.stop() }.message!!.contains("still running: npm test"))
        assertEquals(listOf(interrupt, list, quiet("job_video"), interrupt, list, quiet("job_shell"), interrupt, list, list), fixture.requests)
    }

    @Test fun `older empty snapshot cannot replace a newer native job snapshot`() {
        val fixture = Fixture()
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        fixture.onJobs = { started.countDown(); check(release.await(5, TimeUnit.SECONDS)) }
        val executor = Executors.newSingleThreadExecutor()
        try {
            val older = executor.submit<JsonObject> { fixture.status() }
            assertTrue(started.await(5, TimeUnit.SECONDS))
            fixture.onJobs = null
            fixture.jobs = Json.array(listOf(job("subagent")))
            assertEquals(true, fixture.status().obj("ses_root").bool("background"))
            release.countDown()
            assertEquals(true, older.get(5, TimeUnit.SECONDS).obj("ses_root").bool("background"))
        } finally { release.countDown(); executor.shutdownNow() }
    }
}
