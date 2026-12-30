package varro.host

import org.junit.Assert.*
import org.junit.Test
import varro.protocol.Json
import varro.protocol.bool
import varro.protocol.long
import varro.protocol.num
import varro.protocol.obj
import varro.protocol.str
import varro.server.OpenCodeResponseTooLargeException

class SessionSummaryTest {
    private fun messages(json: String) = Json.parse(json).asJsonArray.map { it.asJsonObject }

    @Test
    fun `pause closes live duration and resumed work excludes the idle gap`() {
        val metadata = Json.parse("""{"varro":{"pauses":[{"messageId":"paused","pausedAt":11000}]}}""").asJsonObject
        val history = messages("""[
            {"info":{"id":"prompt","role":"user","time":{"created":1000}}},
            {"info":{"id":"paused","role":"assistant","time":{"created":2000}}}
        ]""")
        val paused = SessionSummary.summarize(SessionSummary.History(history), metadata = metadata)
        assertEquals(10000L, paused.long("durationMs"))
        assertTrue(paused.get("activeStartedAt").isJsonNull)
        assertFalse(history.last().obj("info").obj("time")!!.has("completed"))
        for (newPrompt in listOf(true, false)) {
            val resumed = history + (if (newPrompt) messages("""[{"info":{"role":"user","time":{"created":3611000}}}]""") else emptyList()) +
                messages("""[{"info":{"role":"assistant","time":{"created":3611000,"completed":3616000}}}]""")
            assertEquals(15000L, SessionSummary.summarize(SessionSummary.History(resumed), metadata = metadata).long("durationMs"))
        }
        history.last().obj("info").obj("time")!!.addProperty("completed", 3600000)
        val live = SessionSummary.summarize(SessionSummary.History(history + messages("""[
            {"info":{"role":"user","time":{"created":3611000}}},
            {"info":{"role":"assistant","time":{"created":3612000}}}
        ]""")), metadata = metadata)
        assertEquals(10000L, live.long("durationMs"))
        assertEquals(3611000L, live.long("activeStartedAt"))
    }

    @Test
    fun `v2 summary reads pause metadata even with local history`() {
        val service = SessionSummaryService(
            readLocal = { SessionSummary.History(messages("""[{"info":{"id":"prompt","role":"user","time":{"created":1000}}}]""")) },
            apiVersion = { 2 },
        ) { path, options ->
            assertEquals("/session/root", path)
            assertEquals("/workspace", options.directory)
            Json.parse("""{"metadata":{"varro":{"pauses":[{"messageId":"prompt","pausedAt":2000}]}}}""")
        }
        val result = service.read("root", "/workspace")
        assertEquals(1000L, result.long("durationMs"))
        assertTrue(result.get("activeStartedAt").isJsonNull)
    }

    @Test
    fun `empty diff endpoint falls back to message edits and actual token usage`() {
        val history = SessionSummary.History(messages("""[
          {"info":{"role":"user","time":{"created":1000}},"parts":[]},
          {"info":{"role":"assistant","providerID":"openai","modelID":"gpt-6-astra","variant":"high",
            "time":{"created":1100,"completed":4000},
            "tokens":{"input":100,"output":20,"reasoning":5,"cache":{"read":1000,"write":10}}},
           "parts":[
             {"type":"tool","tool":"functions.apply_patch","state":{"metadata":{"files":[
               {"relativePath":"src/a.kt","additions":12,"deletions":3},
               {"relativePath":"node_modules/pkg/index.js","additions":900,"deletions":400}]}}},
             {"type":"patch","files":["/workspace/src/a.kt","src/b.kt"]},
             {"type":"tool","tool":"functions.edit","state":{"input":{"filePath":"src/b.kt"},"metadata":{"linesAdded":2,"linesRemoved":1}}}
           ]}
        ]"""))
        val result = SessionSummary.summarize(history, Json.array(emptyList<Any>()))
        assertEquals(2L, result.long("files"))
        assertEquals(14L, result.long("additions"))
        assertEquals(4L, result.long("deletions"))
        assertEquals(135L, result.long("tokens"))
        assertEquals(3000L, result.long("durationMs"))
        assertTrue(result.get("activeStartedAt").isJsonNull)
        assertEquals("high", result.obj("model").str("variant"))
        assertEquals(1135L, result.obj("tokenBreakdown").obj("session").long("total"))
    }

    @Test
    fun `subagent snapshots take precedence with message fallback and no double counting`() {
        val result = SessionSummary.summarize(SessionSummary.History(
            messages("""[{"info":{"role":"assistant","tokens":{"total":200,"cache":{"read":150}}}}]"""),
            listOf(
                SessionSummary.Descendant(Json.parse("""{"input":30,"output":5,"cache":{"read":100}}""").asJsonObject,
                    messages("""[{"info":{"role":"assistant","tokens":{"input":999}}}]""")),
                SessionSummary.Descendant(Json.obj("total" to 0),
                    messages("""[{"info":{"role":"assistant","tokens":{"total":0,"input":20,"output":4}}}]""")),
            ),
        ))
        assertEquals(109L, result.long("tokens"))
        assertEquals(2L, result.obj("tokenBreakdown").long("subagentCount"))
        assertEquals(159L, result.obj("tokenBreakdown").obj("subagents").long("total"))
    }

    @Test
    fun `models list distinct routes with usage across the session and nested sessions`() {
        val result = SessionSummary.summarize(SessionSummary.History(
            messages("""[
              {"info":{"role":"user","providerID":"user","modelID":"ignored"}},
              {"info":{"role":"assistant","providerID":"anthropic","modelID":"opus","tokens":{"input":10}}},
              {"info":{"role":"assistant","providerID":"anthropic","modelID":"opus","tokens":{"input":5}}},
              {"info":{"role":"assistant","providerID":"openai","modelID":"unused","tokens":{"input":0}}}
            ]"""),
            listOf(SessionSummary.Descendant(null, messages("""[
              {"info":{"role":"assistant","model":{"providerID":"claude-agent","modelID":"sonnet"},"tokens":{"output":3}}},
              {"info":{"role":"assistant","providerID":"","modelID":"blank","tokens":{"input":1}}}
            ]"""))),
        ))
        assertEquals(Json.array(listOf(Json.obj("providerID" to "anthropic", "modelID" to "opus"),
            Json.obj("providerID" to "claude-agent", "modelID" to "sonnet"))), result.get("models"))
        assertFalse(SessionSummary.summarize(SessionSummary.History(emptyList())).has("models"))
    }

    @Test
    fun `cost breakdown includes assistant costs without tokens and ignores invalid costs`() {
        val result = SessionSummary.summarize(SessionSummary.History(messages("""[
            {"info":{"role":"user","cost":99}},
            {"info":{"role":"assistant","cost":0.125,"tokens":{"input":10}}},
            {"info":{"role":"assistant","cost":0.25}},
            {"info":{"role":"assistant","cost":-1}},
            {"info":{"role":"assistant","cost":"3"}},
            {"info":{"role":"assistant","cost":1e999}}
        ]""")))
        assertEquals(0.375, result.obj("tokenBreakdown").obj("session").num("cost")!!, 0.0)
        assertEquals(10L, result.long("tokens"))
        assertFalse(result.obj("tokenBreakdown").obj("subagents")!!.has("cost"))
    }

    @Test
    fun `duration excludes idle gaps and tracks an unfinished turn`() {
        val result = SessionSummary.summarize(SessionSummary.History(messages("""[
          {"info":{"role":"user","time":{"created":1000}}},
          {"info":{"role":"assistant","time":{"created":1100,"completed":2000}}},
          {"info":{"role":"assistant","time":{"created":2000,"completed":3000}}},
          {"info":{"role":"user","time":{"created":9000}}},
          {"info":{"role":"assistant","time":{"created":9100}}},
          {"info":{"role":"assistant","mode":"subagent","time":{"created":9200,"completed":9300}}}
        ]""")))
        assertEquals(2000L, result.long("durationMs"))
        assertEquals(9000L, result.long("activeStartedAt"))
    }

    @Test
    fun `remote diffs take precedence and accept aliases while ignoring invalid counts`() {
        val result = SessionSummary.summarize(SessionSummary.History(messages("""[
          {"info":{"summary":{"diffs":[{"file":"ignored.kt","additions":999}]}}}
        ]""")), Json.parse("""{
          "a":{"file":"src/a.kt","added":3,"removed":2},
          "b":{"file":"/workspace/src/a.kt","additions":4,"deletions":-1},
          "c":{"file":".venv/lib/a.py","additions":1000},
          "d":{"file":"src/b.kt","additions":"7","deletions":1.5}
        }"""))
        assertEquals(2L, result.long("files"))
        assertEquals(7L, result.long("additions"))
        assertEquals(2L, result.long("deletions"))
    }

    @Test
    fun `remote fallback recursively includes descendants and preserves directory`() {
        val paths = java.util.Collections.synchronizedList(mutableListOf<String>())
        val service = SessionSummaryService({ null }) { path, options ->
            assertEquals("/workspace", options.directory)
            paths.add(path)
            when (path) {
                "/session?limit=1000000" -> Json.parse("""[
                    {"id":"grandchild","parentID":"child"}, {"id":"child","parentID":"root"},
                    {"id":"unrelated"}, {"id":"root","parentID":"grandchild"}
                ]""")
                "/session/root/diff" -> Json.array(emptyList<Any>())
                else -> Json.parse("""[{"info":{"role":"assistant","tokens":{"input":10}}}]""")
            }
        }
        val result = service.read("root", "/workspace")
        assertEquals(30L, result.long("tokens"))
        assertEquals(2L, result.obj("tokenBreakdown").long("subagentCount"))
        assertEquals(5, paths.size)
        assertFalse(paths.any { it.contains("unrelated") })
    }

    @Test
    fun `local history avoids remote requests`() {
        val service = SessionSummaryService({ SessionSummary.History(emptyList()) }) { _, _ ->
            error("Local summaries must not request remote history")
        }
        assertEquals(0L, service.read("root", null).long("tokens"))
    }

    private fun patch(file: String, additions: Int, deletions: Int, status: String? = "completed") = Json.obj("type" to "tool", "tool" to "apply_patch",
        "state" to Json.obj("metadata" to Json.obj("files" to listOf(Json.obj("file" to file, "additions" to additions, "deletions" to deletions)))).apply {
            status?.let { addProperty("status", it) }
        })

    private fun reply(vararg parts: com.google.gson.JsonObject) = listOf(Json.obj("info" to Json.obj("role" to "assistant"), "parts" to parts.toList()))

    @Test
    fun `subagent edits outside the root diff count without recounting paths in the snapshot`() {
        val result = SessionSummary.summarize(SessionSummary.History(reply(patch("src/shared.ts", 10, 4)), listOf(
            SessionSummary.Descendant(null, reply(patch("/repo/src/shared.ts", 4, 2), patch("child.ts", 3, 1))),
            SessionSummary.Descendant(null, reply(patch("/repo/child.ts", 4, 2), patch("nested.ts", 1, 0))),
        )), Json.parse("""[{"file":"src/shared.ts","additions":10,"deletions":4}]"""))
        assertEquals(3L, result.long("files"))
        assertEquals(18L, result.long("additions"))
        assertEquals(7L, result.long("deletions"))
    }

    @Test
    fun `only completed tools count and metadata files accept every line count spelling`() {
        val result = SessionSummary.summarize(SessionSummary.History(reply(
            patch("done.kt", 1, 1), patch("unknown.kt", 1, 1, status = null), patch("failed.kt", 50, 50, "error"), patch("running.kt", 50, 50, "running"),
            Json.parse("""{"type":"tool","tool":"patch","state":{"status":"completed","input":{"path":"input.kt"}}}""").asJsonObject,
            Json.parse("""{"type":"tool","tool":"patch","state":{"status":"completed","metadata":{"files":[
                {"path":"a.kt","added":2,"removed":3},{"filePath":"b.kt","linesAdded":4,"linesRemoved":5}]}}}""").asJsonObject,
        )))
        assertEquals(5L, result.long("files"))
        assertEquals(8L, result.long("additions"))
        assertEquals(10L, result.long("deletions"))
    }

    private var clock = 1_000L

    /** Answers with [answer] and records every path. */
    private fun remote(calls: MutableList<String>, apiVersion: Int = 1, readLocal: (String) -> SessionSummary.History? = { null },
        answer: (String) -> String?) = SessionSummaryService(readLocal, { apiVersion }, { clock }) { path, options ->
            synchronized(calls) { calls.add(path) }
            if (path.endsWith("/message")) {
                assertEquals((if (path == "/session/root/message") 256L else 16L) * 1024 * 1024, options.maxResponseBytes)
                assertEquals(16L * 1024 * 1024, options.maxProjectedHistoryBytes)
            }
            Json.parse(answer(path) ?: throw OpenCodeResponseTooLargeException(options.maxResponseBytes))
        }

    @Test
    fun `an oversized root keeps its diff and is not read again for five minutes`() {
        val calls = mutableListOf<String>()
        var locals = 0
        var diff = """[{"file":"a.ts","additions":4,"deletions":2}]"""
        val service = remote(calls, 2, { locals++; null }) { if (it.endsWith("/diff")) diff else null }
        val expected = Json.parse("""{"files":1,"additions":4,"deletions":2,"historyLimit":"session","historyStatsUnavailable":true,
            "tokens":0,"durationMs":0,"activeStartedAt":null}""")
        repeat(3) {
            assertEquals(expected, service.read("root", "/workspace"))
            clock += 60_000
        }
        assertEquals(1, locals)
        assertEquals(listOf("/session/root/diff", "/session/root/message"), calls)
        diff = "[]"
        clock += 5 * 60_000
        val empty = service.read("root", "/workspace")
        assertEquals(0L, empty.long("files"))
        assertEquals(true, empty.bool("filesTruncated"))
        assertEquals(2, locals)
        assertEquals(4, calls.size)
    }

    @Test
    fun `a partial local tree is reused while its limit lasts`() {
        var reads = 0
        val service = SessionSummaryService({
            reads++
            SessionSummary.History(messages("""[{"info":{"role":"assistant","tokens":{"input":10}}}]"""),
                listOf(SessionSummary.Descendant(Json.parse("""{"output":4}""").asJsonObject, emptyList())),
                Json.obj("user" to 8), 10.0, subagentHistoryLimited = true)
        }, now = { clock }) { path, _ -> error("Unexpected request: $path") }
        repeat(2) {
            val result = service.read("root", null)
            assertEquals("subagent", result.str("historyLimit"))
            assertEquals(14L, result.long("tokens"))
            assertFalse(result.has("tokenBreakdown") || result.has("nestedContextBreakdown") || result.has("historyStatsUnavailable"))
            result.addProperty("tokens", 0)
            clock += 60_000
        }
        assertEquals(1, reads)
        clock += 5 * 60_000
        service.read("root", null)
        assertEquals(2, reads)
    }

    @Test
    fun `an oversized subagent keeps the root its siblings and its token snapshot`() {
        for (snapshot in listOf(true, false)) {
            val calls = mutableListOf<String>()
            val service = remote(calls) { path ->
                when (path) {
                    "/session?limit=1000000" -> """[{"id":"large","parentID":"root"${if (snapshot) ""","tokens":{"input":7,"cache":{"read":100}}""" else ""}},
                        {"id":"small","parentID":"root"}]"""
                    "/session/large/message" -> null
                    "/session/small/message" -> """[{"info":{"role":"assistant","tokens":{"total":11}},"parts":[{"type":"patch","files":["/repo/a.ts","b.ts"]}]}]"""
                    "/session/root/message" -> """[{"info":{"role":"assistant","tokens":{"total":20},"time":{"created":1,"completed":501},
                        "providerID":"p","modelID":"m"},"parts":[{"type":"patch","files":["a.ts"]}]}]"""
                    else -> "[]"
                }
            }
            val expected = Json.parse("""{"files":2,"additions":0,"deletions":0,"historyLimit":"subagent","tokens":${if (snapshot) 38 else 31},
                "durationMs":500,"activeStartedAt":null,"model":{"providerID":"p","modelID":"m"},"models":[{"providerID":"p","modelID":"m"}]}""")
            repeat(2) {
                assertEquals(expected, service.read("root", null))
                clock += 10_000
            }
            assertEquals(2, calls.count { it == "/session/root/message" })
            assertEquals(2, calls.count { it == "/session/small/message" })
            assertEquals(1, calls.count { it == "/session/large/message" })
            clock += 5 * 60_000
            service.read("root", null)
            assertEquals(2, calls.count { it == "/session/large/message" })
        }
    }

    @Test
    fun `other subagent failures fail the summary and are not remembered`() {
        val calls = mutableListOf<String>()
        val service = remote(calls) { path ->
            when (path) {
                "/session?limit=1000000" -> """[{"id":"child","parentID":"root"}]"""
                "/session/child/message" -> error("offline")
                else -> "[]"
            }
        }
        repeat(2) { assertEquals("offline", assertThrows(IllegalStateException::class.java) { service.read("root", null) }.message) }
        assertEquals(2, calls.count { it == "/session/child/message" })
    }

    @Test
    fun `a failed diff read falls back to message edits`() {
        val service = remote(mutableListOf()) { path ->
            when {
                path.endsWith("/diff") -> error("snapshot missing")
                path.endsWith("/message") -> """[{"info":{"role":"assistant"},"parts":[{"type":"patch","files":["a.kt"]}]}]"""
                else -> "[]"
            }
        }
        assertEquals(1L, service.read("root", null).long("files"))
    }

    @Test
    fun `at most four subagent histories are read at once`() {
        val active = java.util.concurrent.atomic.AtomicInteger()
        val peak = java.util.concurrent.atomic.AtomicInteger()
        val service = remote(mutableListOf()) { path ->
            if (path.startsWith("/session/child")) {
                peak.accumulateAndGet(active.incrementAndGet(), ::maxOf)
                Thread.sleep(20)
                active.decrementAndGet()
            }
            if (path == "/session?limit=1000000") Json.array((1..12).map { Json.obj("id" to "child$it", "parentID" to "root") }).toString()
            else """[{"info":{"role":"assistant","tokens":{"input":1}}}]"""
        }
        assertEquals(13L, service.read("root", null).long("tokens"))
        assertEquals(4, peak.get())
    }
}
