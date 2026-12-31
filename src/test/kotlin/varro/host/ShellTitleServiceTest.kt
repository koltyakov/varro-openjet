package varro.host

import com.google.gson.JsonElement
import org.junit.Assert.*
import org.junit.Test
import varro.protocol.*
import varro.server.OpenCodeResponse
import varro.server.RequestOptions
import java.util.concurrent.CancellationException

class ShellTitleServiceTest {
    private val generate = "POST /api/experimental/generate/text"
    private val calls = mutableListOf<Triple<String, JsonElement?, RequestOptions>>()
    private val queued = ArrayDeque<Runnable>()
    private val chatModels = mutableListOf<JsonElement?>()
    private var version = 2
    private var enabled = true
    private var queue = false
    private var answer: () -> String = { "{\"title\":\"Running tests.\"}" }

    private val service = ShellTitleService(
        request = { method, path, body, options ->
            calls += Triple("$method $path", body, options)
            OpenCodeResponse(when ("$method $path") {
                "GET /openapi.json" -> Json.obj("paths" to Json.obj("/api/experimental/generate/text" to Json.obj("post" to Json.obj())))
                generate -> Json.obj("data" to Json.obj("text" to answer()))
                "GET /api/model?types=chat" -> Json.obj("data" to listOf(Json.obj("providerID" to "test", "id" to "small")))
                else -> throw AssertionError("$method $path")
            })
        },
        apiVersion = { version }, isEnabled = { enabled },
        resolveModel = { chat, _ -> chatModels += chat; Json.obj("providerID" to "test", "modelID" to "small") },
        executor = { if (queue) queued += it else it.run() }, baseDirectory = { "/config" },
    )

    private fun ask(command: String, isCancelled: () -> Boolean = { false }) =
        service.generate(Json.obj("command" to command, "sessionID" to "ses_one"), "/repo", isCancelled).str("title")
    private fun generated() = calls.count { it.first == generate }

    @Test fun `the small model is asked once and its title is cleaned up`() {
        assertEquals("Running tests", ask("npm test"))
        val (_, body, options) = calls.single { it.first == generate }
        assertEquals(Json.obj("providerID" to "test", "id" to "small"), body.asObjectOrNull().obj("model"))
        assertTrue(body.asObjectOrNull().str("prompt")!!.endsWith("\n\n{\"command\":\"npm test\"}"))
        assertEquals("/repo", options.directory)
    }

    @Test fun `every row that knows the same start of a command shares one title`() {
        var count = 0
        answer = { "{\"title\":\"Title ${++count}\"}" }
        val long = "node -e \"${"step(); ".repeat(200)}\""
        assertEquals(List(3) { "Title 1" }, listOf(long, varro.server.OpenCodeV2BackgroundWork.summary(long), long).map { ask(it) })
        assertEquals("Title 2", ask("npm test"))
        assertEquals("Title 2", ask("npm  test"))
        assertEquals("Title 3", ask("npm test -- parser"))
        assertEquals(3, generated())
    }

    @Test fun `the chat that first runs a command selects the model`() {
        val claude = Json.obj("providerID" to "claude-agent", "modelID" to "opus")
        val openai = Json.obj("providerID" to "openai", "modelID" to "gpt-6-sol")
        for ((command, chat) in listOf("npm test" to claude, "npm run dev" to openai, "npm ci" to null, "npm test" to openai))
            service.generate(Json.obj("command" to command, "sessionID" to "ses_one", "chatModel" to chat), "/repo") { false }
        assertEquals(listOf(claude, openai, null), chatModels)
        val bad = Json.obj("command" to "npm start", "sessionID" to "ses_one", "chatModel" to Json.obj("modelID" to "opus"))
        assertEquals("Invalid chat model", assertThrows(IllegalArgumentException::class.java) { service.generate(bad, "/repo") { false } }.message)
        assertEquals(3, generated())
    }

    @Test fun `a view that stops waiting does not end the shared request`() {
        queue = true
        assertThrows(CancellationException::class.java) { ask("npm test") { true } }
        var polls = 0
        // The second view joins the request of the first, which finishes while it waits.
        assertEquals("Running tests", ask("npm test") { if (polls++ == 1) queued.removeFirst().run(); false })
        assertTrue(queued.isEmpty())
        assertEquals(1, generated())
    }

    @Test fun `a failure or unusable output gives no title and may be asked again`() {
        for (output in listOf("not json", "{\"title\":\"\"}", "{\"title\":7}", "{\"title\":\"${"long ".repeat(30)}\"}")) {
            answer = { output }
            assertNull(output, ask("npm test"))
        }
        answer = { throw IllegalStateException("500 provider failed") }
        assertNull(ask("npm test"))
        answer = { "```json\n{\"title\":\" 'Running  the\\ntests' \"}\n```" }
        assertEquals("Running the tests", ask("npm test"))
    }

    @Test fun `a command that runs while OpenCode still loads its models gets a title`() {
        var attempts = 0
        answer = { if (++attempts == 1) throw varro.server.OpenCodeRequestException("404 Model not found: test/small") else "{\"title\":\"Running tests\"}" }
        assertEquals("Running tests", ask("npm test"))
        assertEquals("/config", calls.single { it.first.startsWith("GET /api/model") }.third.directory)
        assertEquals(2, generated())
    }

    @Test fun `nothing is contacted when titles are off or unsupported`() {
        enabled = false
        assertNull(ask("npm test"))
        enabled = true; version = 1
        assertNull(ask("npm test"))
        assertTrue(calls.isEmpty())
    }

    @Test fun `invalid requests are rejected`() {
        for (body in listOf(null, Json.obj("command" to "npm test"), Json.obj("command" to " ", "sessionID" to "ses_one"), Json.obj("command" to 7, "sessionID" to "ses_one"),
            Json.obj("command" to "npm test", "sessionID" to "../ses"), Json.obj("command" to "x".repeat(4001), "sessionID" to "ses_one")))
            assertThrows(IllegalArgumentException::class.java) { service.generate(body, "/repo") { false } }
        assertTrue(calls.isEmpty())
    }

    @Test fun `recognized credentials never reach the model`() {
        for (command in listOf(
            "curl -H \"Authorization: Bearer hunter2secret\" https://api.test",
            "curl -u admin:hunter2secret https://api.test",
            "curl \"https://api.test/items?key=hunter2secret\"",
            "git clone https://user:hunter2secret@host.test/repo.git",
            "tool login --token hunter2secret",
            "tool login --db-password 'hunter2secret'",
            "GITHUB_TOKEN=hunter2secret npm publish",
            "export AWS_SECRET_ACCESS_KEY=hunter2secret && deploy",
            "echo ghp_hunter2secret0123456789",
        )) {
            ask(command)
            assertFalse(command, calls.last().second.toString().contains("hunter2secret"))
        }
        assertEquals("git clone https://host.test/repo.git", ShellTitleService.redact("git clone https://user:pw@host.test/repo.git"))
        for (command in listOf("cd src && npm run test -- src/token.test.ts --user=me | head -20", "curl https://api.test/v1/items | jq ."))
            assertEquals(command, ShellTitleService.redact(command))
    }
}
