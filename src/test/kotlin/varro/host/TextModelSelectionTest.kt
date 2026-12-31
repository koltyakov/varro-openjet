package varro.host

import com.google.gson.JsonObject
import org.junit.Assert.*
import org.junit.Test
import varro.protocol.*
import varro.server.OpenCodeResponse
import varro.server.RequestOptions
import java.util.concurrent.CancellationException

class TextModelSelectionTest {
    private val luna = provider("openai", """{"gpt-5.6-luna":{"name":"GPT-5.6 Luna"},"gpt-6-luna":{"name":"GPT-6 Luna"},
        "gpt-6-luna-pro":{"name":"GPT-6 Luna Pro"},"gpt-6-sol":{"name":"GPT-6 Sol"}}""")
    private val claude = provider("claude-agent", """{"opus":{"name":"Claude Opus 5.5","variants":{"high":{},"low":{}}},
        "claude-haiku-4-5":{"name":"Claude Haiku 4.5"},"haiku":{"name":"Claude Haiku 5.5"}}""")
    private val copilot = provider("github-copilot", """{"claude-haiku-4.5":{"name":"Claude Haiku 4.5"},
        "claude-haiku-5.5":{"name":"Claude Haiku 5.5"},"gpt-6-luna":{"name":"GPT-6 Luna"}}""")
    private val other = provider("other", """{"chat":{"variants":{"high":{},"low":{},"none":{}}},"haiku":{"name":"Haiku"}}""")

    private fun provider(id: String, models: String) = Json.obj("id" to id, "models" to Json.parse(models))

    /** The provider with [models] listed before its own. */
    private fun JsonObject.with(models: String) = Json.obj("id" to str("id"), "models" to Json.parse(models).asJsonObject.apply {
        this@with.obj("models")!!.entrySet().forEach { add(it.key, it.value) }
    })

    /** The selection as `provider/model#variant`. A null [catalog] cannot be read. */
    private fun resolve(chat: String?, catalog: List<JsonObject>?, small: String? = null, configured: String? = null,
                        reasoning: String = "low", pro: () -> Boolean = { false }): String? {
        val selection = TextModelSelection({ method, path, _, options ->
            assertEquals("GET", method)
            assertEquals("/repo", options.directory)
            OpenCodeResponse(when (path) {
                "/config" -> Json.obj("small_model" to small)
                "/config/providers" -> Json.obj("providers" to (catalog ?: error("offline")))
                else -> throw AssertionError(path)
            })
        }, { assertEquals("/repo", it); pro() })
        val chatModel = chat?.let { Json.obj("providerID" to it.substringBefore('/'), "modelID" to it.substringAfter('/'), "variant" to "high") }
        return selection.resolve(chatModel, reasoning, RequestOptions(directory = "/repo"), configured)?.let {
            "${it.str("providerID")}/${it.str("modelID")}${it.str("variant")?.let { variant -> "#$variant" }.orEmpty()}"
        }
    }

    @Test fun `the small model of the chat's provider comes before other subscriptions`() {
        for ((chat, catalog, expected) in listOf(
            Triple("claude-agent/opus", listOf(luna, claude), "claude-agent/haiku"),
            Triple("openai/gpt-6-sol", listOf(claude, luna), "openai/gpt-6-luna"),
            Triple("github-copilot/gpt-6-luna", listOf(luna, claude, copilot), "github-copilot/claude-haiku-5.5"),
            Triple("other/chat", listOf(other, claude, luna), "openai/gpt-6-luna"),
            Triple("other/chat", listOf(other, copilot, claude), "claude-agent/haiku"),
            Triple(null, listOf(claude), "claude-agent/haiku"),
            Triple("github-copilot/chat", listOf(provider("github-copilot", """{"chat":{}}"""), claude), "claude-agent/haiku"),
        )) assertEquals("$chat", expected, resolve(chat, catalog))
    }

    @Test fun `without a subscription the chat model reasons less`() {
        assertEquals("other/chat#low", resolve("other/chat", listOf(other)))
        assertEquals("other/chat#none", resolve("other/chat", listOf(other), reasoning = "none"))
        val lowOnly = provider("other", """{"chat":{"variants":{"high":{},"cheap":{"reasoningEffort":"low"}}}}""")
        assertEquals("other/chat#cheap", resolve("other/chat", listOf(lowOnly), reasoning = "none"))
        assertEquals("other/chat", resolve("other/chat", null))
        assertNull(resolve("other/chat", emptyList()))
        assertNull(resolve(null, listOf(other)))
    }

    @Test fun `explicit configuration is never replaced`() {
        val specialised = luna.with("""{"gpt-6-luna-healthcare":{}}""")
        assertEquals("gone/model", resolve("claude-agent/opus", listOf(luna, claude), small = "gone/model"))
        assertEquals("openai/gpt-6-sol", resolve("claude-agent/opus", listOf(luna, claude), small = "gone/model", configured = " openai/gpt-6-sol "))
        assertEquals("gone/model", resolve("claude-agent/opus", listOf(luna, claude), small = "gone/model", configured = "invalid"))
        assertEquals("openai/gpt-6-luna-healthcare", resolve("claude-agent/opus", listOf(specialised, claude), small = "openai/gpt-6-luna-healthcare"))
        assertEquals("other/chat#high", resolve(null, listOf(other), small = "other/chat#high"))
        assertEquals("other/chat#low", resolve(null, listOf(other), configured = "other/chat"))
    }

    @Test fun `unavailable and specialised models are skipped`() {
        for (state in listOf("\"status\":\"deprecated\"", "\"enabled\":false"))
            assertEquals(state, "openai/gpt-6-luna", resolve(null, listOf(luna.with("""{"gpt-7-luna":{"name":"GPT-7 Luna",$state}}"""))))
        for ((chat, id, expected) in listOf(
            Triple("openai/gpt-6-sol", "gpt-6-luna-healthcare", "openai/gpt-6-luna"),
            Triple("openai/gpt-6-sol", "gpt-6-luna-healthcare-fast", "openai/gpt-6-luna"),
            Triple("openai/gpt-6-sol", "gpt-7-luna-healthcare", "openai/gpt-6-luna"),
            Triple("openai/gpt-6-sol", "gpt-6-luna-legal", "openai/gpt-6-luna"),
            Triple("claude-agent/opus", "claude-haiku-6-healthcare", "claude-agent/haiku"),
            Triple("github-copilot/gpt-6-luna", "claude-haiku-6-healthcare", "github-copilot/claude-haiku-5.5"),
        )) {
            val catalog = listOf(luna, claude, copilot).map {
                if (chat.startsWith("${it.str("id")}/")) it.with("""{"$id":{"release_date":"2026-12-11"}}""") else it
            }
            for (pro in listOf(false, true)) assertEquals(id, expected, resolve(chat, catalog, pro = { pro }))
        }
        val healthcare = provider("openai", """{"gpt-6-luna-healthcare":{"name":"GPT-6 Luna Healthcare"}}""")
        assertEquals("claude-agent/haiku", resolve("openai/gpt-6-sol", listOf(healthcare, claude)))
    }

    @Test fun `the newest general-purpose model is used`() {
        for ((provider, id, name) in listOf(
            Triple("openai", "gpt-7-luna-preview", "GPT-7 Luna Preview"),
            Triple("openai", "gpt-7-luna", "GPT-7 Luna for work"),
            Triple("openai", "work", "GPT-7 Luna"),
            Triple("claude-agent", "haiku[1m]", "Claude Haiku 6 (1M context)"),
            Triple("claude-agent", "claude-haiku-6-latest", "Claude Haiku 6 (latest)"),
            Triple("claude-agent", "claude-haiku-6-20270101", "Claude Haiku 6"),
        )) assertEquals("$provider/$id", resolve(null, listOf(provider(provider, """{"gpt-6-luna":{},"claude-haiku-5-5":{},"$id":{"name":"$name"}}"""))))
        val dated = provider("claude-agent", """{"claude-haiku-4-5-20251001":{},"claude-haiku-5-5":{}}""")
        assertEquals("claude-agent/claude-haiku-5-5", resolve(null, listOf(dated)))
        assertEquals("claude-agent/haiku", resolve(null, listOf(dated.with("""{"haiku":{"name":"Claude Haiku"}}"""))))
        val released = provider("openai", """{"gpt-6-luna":{"release_date":"2026-10-01"},"gpt-6-luna-latest":{"release_date":"2026-12-11"}}""")
        assertEquals("openai/gpt-6-luna-latest", resolve(null, listOf(released)))
    }

    @Test fun `Luna Fast needs a Pro plan and the newest version`() {
        val current = listOf(luna.with("""{"gpt-6-luna-fast":{}}"""))
        assertEquals("openai/gpt-6-luna", resolve(null, current))
        assertEquals("openai/gpt-6-luna", resolve(null, current, pro = { error("offline") }))
        assertEquals("openai/gpt-6-luna-fast", resolve(null, current, pro = { true }))
        assertEquals("openai/gpt-6-luna", resolve(null, listOf(luna.with("""{"gpt-5.6-luna-fast":{}}""")), pro = { fail("Unexpected quota lookup"); true }))
    }

    @Test fun `cancelling while the configuration loads ends the selection`() {
        var cancelled = false
        val selection = TextModelSelection({ _, _, _, _ -> cancelled = true; error("closed") })
        assertThrows(CancellationException::class.java) { selection.resolve(null, "low", RequestOptions(isCancelled = { cancelled })) }
    }

    @Test fun `the chat model of a request is validated strictly`() {
        fun parse(value: Any?) = TextModelSelection.parseRequestChatModel(Json.obj("chatModel" to value))
        assertNull(TextModelSelection.parseRequestChatModel(Json.obj()))
        assertNull(parse(null))
        val model = Json.obj("providerID" to "claude-agent", "modelID" to "opus")
        assertEquals(model, parse(model.deepCopy().apply { addProperty("extra", 1); addProperty("variant", "") }))
        val high = model.deepCopy().apply { addProperty("variant", "high") }
        assertEquals(high, parse(high))
        for (bad in listOf("opus", Json.obj("modelID" to "opus"), Json.obj("providerID" to "", "modelID" to "opus"),
            Json.obj("providerID" to 1, "modelID" to "opus"), Json.obj("providerID" to "p", "modelID" to "x".repeat(4_097)),
            Json.obj("providerID" to "p", "modelID" to "m", "variant" to null), Json.obj("providerID" to "p", "modelID" to "m", "variant" to 1)))
            assertEquals("$bad".take(80), "Invalid chat model", assertThrows(IllegalArgumentException::class.java) { parse(bad) }.message)
    }
}
