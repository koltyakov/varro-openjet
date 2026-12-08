package varro.host

import org.junit.Assert.*
import org.junit.Test
import varro.protocol.*

class ChatReviewerModelTest {
    @Test fun `reviewer uses eligible Luna tier then the owning models low variant`() {
        val model = Json.obj("variants" to Json.obj("disabled" to Json.obj(), "cheap" to Json.obj("reasoningEffort" to "low")))
        val owner = Json.obj("providerID" to "local", "modelID" to "test", "variant" to "high")
        val config = Json.obj("providers" to listOf(
            Json.obj("id" to "local", "models" to Json.obj("test" to model)),
            Json.obj("id" to "openai", "models" to Json.obj("gpt-luna-fast" to Json.obj(), "gpt-luna" to Json.obj())),
        ))
        assertEquals("gpt-luna-fast", ChatReviewerModel.fromCatalog(config, owner) { true }.str("modelID"))
        assertEquals("gpt-luna", ChatReviewerModel.fromCatalog(config, owner) { false }.str("modelID"))
        config.arr("providers")!!.remove(1)
        assertEquals("cheap", ChatReviewerModel.fromCatalog(config, owner) { error("Unexpected quota lookup") }.str("variant"))
        assertEquals("high", owner.str("variant"))
        assertEquals("model", ChatReviewerModel.route("custom/model#high").str("modelID"))
    }
}
