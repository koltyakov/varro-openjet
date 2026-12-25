package varro.host

import com.google.gson.JsonObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import varro.protocol.*
import varro.server.OpenCodeResponse
import varro.server.OpenCodeV2Projection
import java.nio.file.Files

/** Reported duration without the time a step spent only waiting for question answers. */
class QuestionWaitTest {
    @get:Rule val temporary = TemporaryFolder()
    private val now = 1_800_000_000_000L
    private val created = now - 1_000_000
    private val privateText = "private question text"

    private enum class Source(val version: Int, val server: Boolean = false) { V1_DATABASE(1), V2_DATABASE(2), V2_INLINE(2), V1_SERVER(1, true), V2_SERVER(2, true) }

    /** Seconds after the step started. A tool without an end never finished. */
    private class Tool(val name: String, val start: Int, val end: Int?)
    private class Step(vararg val tools: Tool, val streamed: Int? = null, val pausedAt: Int? = null)

    private fun at(seconds: Int?) = seconds?.let { created + it * 1000L }
    private fun question(start: Int, end: Int?) = Tool("question", start, end)
    private val input = Json.obj("questions" to listOf(Json.obj("question" to privateText)))
    private val tokens = Json.obj("input" to 10, "output" to 5, "reasoning" to 0, "cache" to Json.obj("read" to 0, "write" to 0))
    private fun time(step: Step) = JsonObject().apply {
        addProperty("created", created); at(step.streamed)?.let { addProperty("streamed", it) }; addProperty("completed", at(100))
    }
    private fun v1Info(step: Step) = Json.obj("id" to "reply", "sessionID" to "s", "role" to "assistant", "parentID" to "prompt",
        "providerID" to "provider", "modelID" to "model", "time" to time(step), "tokens" to tokens)
    private fun v1Parts(step: Step) = listOf(Json.obj("type" to "text", "text" to "Before the calls")) + step.tools.map {
        Json.obj("type" to "tool", "tool" to it.name, "state" to Json.obj("input" to input, "output" to """{"type":"tool","tool":"question"}""",
            "status" to if (it.end == null) "running" else "completed", "time" to Json.obj("start" to at(it.start), "end" to at(it.end))))
    }
    private fun v2Content(step: Step) = listOf(Json.obj("type" to "text", "text" to "Before the calls")) + step.tools.mapIndexed { index, it ->
        Json.obj("type" to "tool", "id" to "call_$index", "name" to it.name,
            "state" to Json.obj("status" to if (it.end == null) "running" else "completed", "input" to input,
                "content" to listOf(Json.obj("type" to "text", "text" to "\"question\""))),
            "time" to Json.obj("created" to created, "ran" to at(it.start), "completed" to at(it.end)))
    }
    private fun v2Message(step: Step, content: List<JsonObject>) = Json.obj("id" to "reply", "type" to "assistant", "agent" to "build",
        "parentID" to "prompt", "model" to Json.obj("providerID" to "provider", "id" to "model"), "time" to time(step), "tokens" to tokens, "content" to content)

    private fun seed(source: Source, step: Step): Pair<HistoryFixture, CleanupSession> {
        val fixture = HistoryFixture(temporary.newFolder().toPath().resolve("history.sqlite"))
        val session = fixture.session("s", source.version, now)
        if (source == Source.V1_DATABASE) {
            fixture.message(session, "reply", "assistant", v1Info(step), 1)
            v1Parts(step).forEachIndexed { index, part -> fixture.execute("INSERT INTO part VALUES(?,'s','reply',0,?)", "part-$index", part.toString()) }
        } else {
            val content = v2Content(step)
            fixture.message(session, "reply", "assistant", v2Message(step, if (source == Source.V2_INLINE) content else emptyList()), 1)
            if (source == Source.V2_DATABASE) content.forEachIndexed { index, part ->
                fixture.execute("INSERT INTO session_part VALUES(?,'reply','s',?,?,?)", "part-$index", index, part.str("type"), part.toString())
            }
        }
        return fixture to session
    }

    private fun pauses(step: Step) = Json.obj("varro" to Json.obj("pauses" to
        listOfNotNull(step.pausedAt).map { Json.obj("messageId" to "reply", "pausedAt" to at(it)) }))
    private fun local(fixture: HistoryFixture, metadata: JsonObject = JsonObject()) = duration(UsageReport(fixture.path,
        readAnnotations = { Json.obj("metadata" to metadata) }) { path, _ -> error("Unexpected $path") }.build(true, now))
    private fun duration(report: String) = report.lineSequence().first { it.startsWith("| provider | model |") }.split("|")[5].trim()

    private fun report(source: Source, step: Step): String {
        if (!source.server) return local(seed(source, step).first, pauses(step))
        val message = if (source.version == 1) Json.obj("info" to v1Info(step), "parts" to v1Parts(step))
            else OpenCodeV2Projection.message(v2Message(step, v2Content(step)), "s", parentID = "prompt")
        return duration(UsageReport(temporary.root.toPath().resolve("missing.db"), attachOnly = true, apiVersion = { source.version }) { path, _ ->
            OpenCodeResponse(when {
                path.startsWith("/experimental/session") -> Json.array(listOf(Json.obj("id" to "s", "directory" to "/project", "metadata" to pauses(step))))
                path == "/session/s/message" -> Json.array(listOf(message))
                "/log?" in path -> Json.toElement("data: {\"type\":\"log.synced\",\"aggregateID\":\"s\"}\n\n")
                else -> error("Unexpected $path")
            })
        }.build(true, now))
    }

    @Test fun `only the time when nothing else ran is subtracted`() {
        val cases = listOf(
            "20s" to Step(question(10, 90)),
            "50s" to Step(Tool("bash", 5, 40), question(10, 90)),
            "1m 40s" to Step(question(10, 90), Tool("read", 5, 50), Tool("bash", 45, 95)),
            // A sibling tool that never finished still counts as work.
            "1m 30s" to Step(question(10, 90), Tool("bash", 20, null)),
            "20s" to Step(question(10, 50), question(30, 90)),
            "10s" to Step(question(10, null)),
            // A permission prompt leaves no trace of its own: it only makes the tool call longer.
            "1m 40s" to Step(Tool("bash", 10, 90)),
        )
        for (source in Source.entries) cases.forEachIndexed { index, (expected, step) ->
            assertEquals("$source case $index", expected, report(source, step))
        }
    }

    @Test fun `streaming is work and a wait past a pause is not subtracted twice`() {
        // V1 does not record when the model stopped streaming.
        for (source in listOf(Source.V2_DATABASE, Source.V2_INLINE, Source.V2_SERVER))
            assertEquals("$source", "40s", report(source, Step(question(10, 90), streamed = 30)))
        for (source in listOf(Source.V2_DATABASE, Source.V2_SERVER))
            assertEquals("$source", "10s", report(source, Step(question(10, 90), pausedAt = 50)))
    }

    @Test fun `the correction stays after the session is archived and deleted`() {
        for (source in Source.entries.filterNot { it.server }) {
            val (fixture, session) = seed(source, Step(Tool("bash", 5, 40), question(10, 90)))
            fixture.archive.archive(listOf(session))
            for (table in if (source.version == 1) listOf("part", "message", "session") else listOf("session_part", "session_message", "session_v2"))
                fixture.execute("DELETE FROM $table")
            assertEquals("$source", "50s", local(fixture))
            assertFalse(privateText in String(Files.readAllBytes(fixture.archive.archivePath), Charsets.ISO_8859_1))
        }
    }

    @Test fun `migrated tool times are used with the recovered V1 completion time`() {
        val step = Step(question(10, 90))
        val fixture = HistoryFixture(temporary.newFolder().toPath().resolve("history.sqlite"))
        val original = fixture.session("original", 1, now)
        val copy = fixture.session("copy", 2, now, identity = "original")
        fixture.message(original, "reply", "assistant", v1Info(step), 1)
        // Migration keeps a tool's start as its creation time and replaces the message completion time.
        val content = v2Content(step).onEach { part -> part.obj("time")?.let { it.add("created", it.remove("ran")) } }
        fixture.message(copy, "reply", "assistant", v2Message(step, content).apply { obj("time")!!.addProperty("completed", now) }, 1)
        assertEquals("20s", local(fixture))
    }

    @Test fun `malformed tool rows are ignored`() {
        val (fixture) = seed(Source.V2_DATABASE, Step(question(10, 90)))
        fixture.execute("INSERT INTO session_part VALUES('broken','reply','s',9,'tool',?)", """{"name":"question"""")
        assertEquals("20s", local(fixture))
    }
}
