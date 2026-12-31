package varro.server

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import org.junit.Assert.*
import varro.host.RalphRunner
import varro.protocol.*
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** Runs Ralph with an agent that a real server does not have. The server accepts the prompt and then fails it. */
internal fun verifyRalphFailure(transport: OpenCodeTransport, workspace: Path, listen: (((JsonElement) -> Unit)?) -> Unit) {
    val directory = workspace.toString()
    fun request(method: String, path: String, body: JsonElement?) =
        transport.request(method, path, body, RequestOptions(directory = directory)).data
    val done = CountDownLatch(1)
    val finished = AtomicReference<JsonObject>()
    val errors = java.util.concurrent.CopyOnWriteArrayList<String>()
    val runner = RalphRunner(JsonObject(), directory, {}, { state ->
        val run = state.obj("runs").obj("manager")!!
        if (run.str("status") != "running") { finished.set(run.deepCopy()); done.countDown() }
    }, { method, path, body, _ ->
        // The run has no real manager chat, which a V2 child would need as its parent.
        request(method, path, body.takeIf { path != "/session" } ?: body.asObjectOrNull()?.deepCopy()?.apply { remove("parentID") })
    }, { _, _ -> "- [ ] Work" }, pollMs = 50)
    listen { value ->
        val event = ServerEvents.parse(value)
        if (event?.type == "session.error") event.properties.str("sessionID")?.let { errors += it; runner.sessionFailed(it, event.properties.obj("error")) }
    }
    try {
        runner.handle("ralph/start", Json.obj("config" to Json.obj("managerSessionId" to "manager", "iterations" to 1, "planDocPath" to "plan.md",
            "promptTemplate" to "{{planContent}}", "permissionMode" to "default", "agent" to "varro-missing-agent", "workspaceDirectory" to directory)))
        assertTrue("Ralph did not end", done.await(60, TimeUnit.SECONDS))
        assertEquals("failed", finished.get().str("status"))
        val note = finished.get().str("note").orEmpty()
        assertTrue(note, note.startsWith("Ralph prompt failed: ") && "varro-missing-agent" in note && "\n" !in note)
        val iteration = finished.get().arr("iterations")!!.single().asObjectOrNull()
        assertTrue(iteration.str("childSessionId") in errors)
        assertEquals("failed", iteration.str("status"))
    } finally {
        listen(null)
        runner.close()
        finished.get()?.arr("iterations")?.lastOrNull().asObjectOrNull().str("childSessionId")
            ?.let { request("DELETE", "/session/$it", null) }
    }
}
