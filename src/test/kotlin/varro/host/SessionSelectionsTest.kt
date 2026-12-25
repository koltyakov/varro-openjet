package varro.host

import com.google.gson.JsonObject
import org.junit.Assert.*
import org.junit.Test
import varro.protocol.*
import varro.server.ReadOrder
import varro.store.VarroStore
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class SessionSelectionsTest {
    private class Fixture {
        val store = VarroStore()
        var session = Json.obj("id" to "session", "time" to Json.obj("updated" to 2),
            "metadata" to Json.obj("custom" to "preserved", "varro" to Json.obj(
                "workspaceScope" to "folder", "extensionData" to Json.obj("keep" to true))))
        val patches = mutableListOf<JsonObject>()
        val agents = mutableListOf<String>()
        val acknowledgements = mutableListOf<Pair<String?, String>>()
        val modelAcknowledgements = mutableListOf<Pair<JsonObject, String>>()
        var failPatch = false
        val selections: SessionSelections = SessionSelections(store, publishAgent = { _, agent, selectionId ->
            agent?.let(agents::add)
            selectionId?.let { acknowledgements.add(agent to it) }
        }, acknowledgeModel = { id, selectionId ->
            assertEquals("session", id)
            modelAcknowledgements.add(store.sessionSelectedModels.deepCopy() to selectionId)
        }) { method, path, body, directory ->
            assertEquals("/session/session", path)
            assertEquals("/repo", directory)
            if (method == "PATCH") {
                if (failPatch) error("metadata unavailable")
                patches.add(body!!.asJsonObject.deepCopy())
                body.asJsonObject.entrySet().forEach { (key, value) -> session.add(key, value.deepCopy()) }
            }
            // Transport callbacks must not restore the old GET or the unconfirmed PATCH.
            observe(session)
            session.deepCopy()
        }
        private fun observe(value: JsonObject): Unit = selections.observe(value)
    }

    @Test fun `concurrent writes preserve metadata and another instance restores all selections read only`() {
        val fixture = Fixture()
        val executor = Executors.newFixedThreadPool(3)
        val start = CountDownLatch(1)
        val model = model("high")
        try {
            val tasks = listOf<() -> Unit>(
                { fixture.selections.updateModel("session", model, "/repo") },
                { fixture.selections.updateAgent("session", "plan", "/repo") },
                { fixture.selections.updateMode("session", Json.obj("mode" to "auto"), "/repo") },
            ).map { task -> executor.submit { start.await(); task() } }
            start.countDown()
            tasks.forEach { it.get(10, TimeUnit.SECONDS) }
        } finally { executor.shutdownNow() }
        assertEquals(Json.obj("custom" to "preserved", "varro" to Json.obj("workspaceScope" to "folder",
            "extensionData" to Json.obj("keep" to true),
            "schemaVersion" to 1, "model" to storedModel("high"), "agent" to "plan", "permissionMode" to "auto",
            "permissionRulesStart" to Json.obj("sessionID" to "session", "index" to SessionPermissionRules.forMode("auto").size))),
            fixture.session.obj("metadata"))
        val second = VarroStore()
        second.updateSessionModel("session", model("low"))
        second.updateSessionAgent("session", "build")
        second.updateSessionPermissionMode("session", Json.toElement("full"))
        val restoredAgents = mutableListOf<String>()
        val reader = SessionSelections(second, publishAgent = { _, agent, _ -> agent?.let(restoredAgents::add) }) { _, _, _, _ ->
            error("Restoration must not write to OpenCode")
        }
        reader.observe(fixture.session)
        assertEquals(model, second.sessionSelectedModels.get("session"))
        assertEquals("plan", second.sessionPlanAgents.str("session"))
        assertEquals("auto", second.sessionPermissionModes.str("session"))
        assertEquals(listOf("plan"), restoredAgents)
        reader.observe(fixture.session)
        assertEquals(listOf("plan"), restoredAgents)
        assertEquals(2, fixture.session.obj("time").int("updated"))
    }

    @Test fun `clearing reasoning replaces the model and identical selections do not patch`() {
        val fixture = Fixture()
        fixture.selections.updateModel("session", model("high"), "/repo")
        fixture.selections.updateModel("session", model(null), "/repo")
        fixture.selections.updateAgent("session", "plan", "/repo")
        fixture.patches.clear()
        fixture.selections.updateModel("session", model(null), "/repo")
        fixture.selections.updateAgent("session", "plan", "/repo")
        assertTrue(fixture.patches.isEmpty())
        assertEquals(storedModel(null), fixture.session.obj("metadata").obj("varro").obj("model"))
        assertEquals(model(null), fixture.store.sessionSelectedModels.get("session"))
    }

    @Test fun `reads sent before the current selection cannot replace it`() {
        val fixture = Fixture()
        fun session(variant: String, agent: String, mode: String) = Json.obj("id" to "session", "time" to Json.obj("updated" to 2),
            "metadata" to Json.obj("varro" to Json.obj("model" to storedModel(variant), "agent" to agent, "permissionMode" to mode)))
        fun assertSelected(variant: String, agent: String, mode: String) {
            assertEquals(model(variant), fixture.store.sessionSelectedModels.get("session"))
            assertEquals(agent, fixture.store.sessionPlanAgents.str("session"))
            assertEquals(mode, fixture.store.sessionPermissionModes.str("session"))
        }
        val stale = ReadOrder.next()
        fixture.selections.updateModel("session", model("high"), "/repo")
        fixture.selections.updateAgent("session", "plan", "/repo")
        fixture.selections.updateMode("session", Json.obj("mode" to "auto"), "/repo")
        // V2 keeps `updated` for metadata writes, so only the order tells these apart.
        fixture.selections.observe(session("low", "build", "default"), stale)
        assertSelected("high", "plan", "auto")

        // Another client's newer change applies, and then outlives an older read in turn.
        val older = ReadOrder.next()
        fixture.selections.observe(session("low", "build", "full"), ReadOrder.next())
        assertSelected("low", "build", "full")
        fixture.selections.observe(session("high", "plan", "auto"), older)
        assertSelected("low", "build", "full")
        // Live events carry no order and always apply.
        fixture.selections.observe(session("high", "plan", "auto"))
        assertSelected("high", "plan", "auto")
    }

    @Test fun `a selection the server already had is protected without a patch`() {
        val fixture = Fixture()
        fixture.session.add("metadata", Json.obj("varro" to Json.obj("model" to storedModel("high"))))
        val stale = ReadOrder.next()
        fixture.selections.updateModel("session", model("high"), "/repo")
        assertTrue(fixture.patches.isEmpty())
        val old = Json.obj("id" to "session", "metadata" to Json.obj("varro" to Json.obj("model" to storedModel("low"))))
        fixture.selections.observe(old, stale)
        assertEquals(model("high"), fixture.store.sessionSelectedModels.get("session"))
        fixture.selections.forget("session")
        fixture.selections.observe(old, stale)
        assertEquals(model("low"), fixture.store.sessionSelectedModels.get("session"))
    }

    @Test fun `failed writes do not publish confirmed model agent or mode`() {
        val fixture = Fixture()
        fixture.session.add("metadata", Json.obj("varro" to Json.obj("model" to storedModel("low"),
            "agent" to "build", "permissionMode" to "default")))
        fixture.failPatch = true
        assertThrows(IllegalStateException::class.java) { fixture.selections.updateModel("session", model("high"), "/repo") }
        assertThrows(IllegalStateException::class.java) { fixture.selections.updateAgent("session", "plan", "/repo") }
        assertThrows(IllegalStateException::class.java) { fixture.selections.updateMode("session", Json.obj("mode" to "full"), "/repo") }
        assertEquals(JsonObject(), fixture.store.sessionSelectedModels)
        assertEquals(JsonObject(), fixture.store.sessionPlanAgents)
        assertEquals(JsonObject(), fixture.store.sessionPermissionModes)
        assertTrue(fixture.agents.isEmpty())
    }

    @Test fun `agent selection acknowledgements settle repeated choices and failed writes`() {
        val fixture = Fixture()
        listOf("ask", "build", "ask", "build", "build").forEachIndexed { index, agent ->
            fixture.selections.updateAgent("session", agent, "/repo", "selection-$index")
        }
        assertEquals(4, fixture.patches.size)
        assertEquals(listOf("ask", "build", "ask", "build", "build").mapIndexed { index, agent ->
            agent to "selection-$index"
        }, fixture.acknowledgements)

        fixture.failPatch = true
        assertThrows(IllegalStateException::class.java) {
            fixture.selections.updateAgent("session", "plan", "/repo", "failed-selection")
        }
        assertEquals(null to "failed-selection", fixture.acknowledgements.last())
        assertEquals("build", fixture.store.sessionPlanAgents.str("session"))
        assertFalse(fixture.agents.contains("plan"))
        assertFalse(fixture.session.obj("metadata").obj("varro")!!.has("selectionId"))
    }

    @Test fun `model acknowledgements include confirmed snapshots for repeated and cleared choices`() {
        val fixture = Fixture()
        listOf("high", "low", "high", "high").forEachIndexed { index, variant ->
            fixture.selections.updateModel("session", model(variant), "/repo", "selection-$index")
        }
        assertEquals(3, fixture.patches.size)
        assertEquals(listOf("high", "low", "high", "high").mapIndexed { index, variant ->
            Json.obj("session" to model(variant)) to "selection-$index"
        }, fixture.modelAcknowledgements)
        fixture.selections.updateModel("session", null, "/repo", "cleared-selection")
        assertEquals(JsonObject() to "cleared-selection", fixture.modelAcknowledgements.last())
        assertEquals(3, fixture.patches.size)
        assertFalse(fixture.session.obj("metadata").obj("varro")!!.has("selectionId"))
    }

    @Test fun `failed and invalid model writes do not acknowledge an unsaved selection`() {
        val fixture = Fixture()
        fixture.selections.updateModel("session", model("low"), "/repo")
        fixture.failPatch = true
        assertThrows(IllegalStateException::class.java) {
            fixture.selections.updateModel("session", model("high"), "/repo", "failed-selection")
        }
        assertThrows(IllegalStateException::class.java) {
            fixture.selections.updateModel("session", Json.obj("providerID" to "openai"), "/repo", "invalid-model")
        }
        listOf("", "a".repeat(129)).forEach { selectionId ->
            assertThrows(IllegalArgumentException::class.java) {
                fixture.selections.updateModel("session", null, "/repo", selectionId)
            }
        }
        assertTrue(fixture.modelAcknowledgements.isEmpty())
        assertEquals(model("low"), fixture.store.sessionSelectedModels.get("session"))
    }

    @Test fun `mode writes save rules and metadata together while preconfigured modes only save metadata`() {
        val fixture = Fixture()
        fixture.selections.updateMode("session", Json.obj("mode" to "full"), "/repo")
        val full = fixture.patches.last()
        assertEquals("full", full.obj("metadata").obj("varro").str("permissionMode"))
        assertEquals(Json.obj("permission" to "*", "pattern" to "*", "action" to "allow"), full.arr("permission")!!.last())
        fixture.selections.updateMode("session", Json.obj("mode" to "auto"), "/repo")
        val auto = fixture.patches.last().arr("permission")!!
        assertEquals("ask", auto.first().asJsonObject.str("action"))
        assertEquals("allow", auto.first { it.asJsonObject.str("permission") == "read" }.asJsonObject.str("action"))
        assertEquals("ask", auto.first { it.asJsonObject.str("permission") == "bash" }.asJsonObject.str("action"))
        val agentRules = Json.array(listOf(Json.obj("permission" to "*", "pattern" to "*", "action" to "deny")))
        fixture.selections.updateMode("session", Json.obj("mode" to "default", "defaultPermission" to agentRules), "/repo")
        assertEquals(agentRules, fixture.patches.last().arr("permission"))
        fixture.selections.updateMode("session", Json.obj("mode" to "auto", "preconfigured" to true), "/repo")
        assertFalse(fixture.patches.last().has("permission"))
        fixture.patches.clear()
        fixture.selections.updateMode("session", Json.obj("mode" to "auto", "preconfigured" to true), "/repo")
        assertTrue(fixture.patches.isEmpty())
    }

    @Test fun `missing and invalid metadata preserve legacy choices without inferring access from rules`() {
        val fixture = Fixture()
        fixture.store.updateSessionModel("session", model("high"))
        fixture.store.updateSessionAgent("session", "plan")
        fixture.store.updateSessionPermissionMode("session", Json.toElement("auto"))
        fixture.selections.observe(Json.obj("id" to "session"))
        fixture.selections.observe(Json.obj("id" to "session", "metadata" to Json.obj("varro" to Json.obj(
            "model" to Json.obj("provider" to "openai", "model" to "test", "variant" to 1),
            "agent" to " ", "permissionMode" to "invalid")),
            "permission" to Json.array(listOf(Json.obj("permission" to "*", "pattern" to "*", "action" to "allow")))))
        assertEquals(model("high"), fixture.store.sessionSelectedModels.get("session"))
        assertEquals("plan", fixture.store.sessionPlanAgents.str("session"))
        assertEquals("auto", fixture.store.sessionPermissionModes.str("session"))
        assertTrue(fixture.patches.isEmpty())
    }

    @Test fun `old top level fields are ignored and preserved when nested selections are written`() {
        val fixture = Fixture()
        val metadata = fixture.session.obj("metadata")!!
        metadata.add("varroModel", model("low"))
        metadata.addProperty("varroAgent", "build")
        metadata.addProperty("varroPermissionMode", "full")
        fixture.selections.observe(fixture.session)
        assertEquals(JsonObject(), fixture.store.sessionSelectedModels)
        assertEquals(JsonObject(), fixture.store.sessionPlanAgents)
        assertEquals(JsonObject(), fixture.store.sessionPermissionModes)
        assertTrue(fixture.patches.isEmpty())

        fixture.selections.updateModel("session", model("high"), "/repo")
        fixture.selections.updateAgent("session", "plan", "/repo")
        fixture.selections.updateMode("session", Json.obj("mode" to "auto", "preconfigured" to true), "/repo")
        val saved = fixture.session.obj("metadata")!!
        assertEquals(model("low"), saved.obj("varroModel"))
        assertEquals("build", saved.str("varroAgent"))
        assertEquals("full", saved.str("varroPermissionMode"))
        assertEquals(model("high"), fixture.store.sessionSelectedModels.get("session"))
        assertEquals("plan", fixture.store.sessionPlanAgents.str("session"))
        assertEquals("auto", fixture.store.sessionPermissionModes.str("session"))
        assertEquals(1, saved.obj("varro").int("schemaVersion"))
    }

    @Test fun `reading and reselecting nested metadata without a version does not rewrite it`() {
        val fixture = Fixture()
        val metadata = Json.obj("varro" to Json.obj("model" to storedModel("high"),
            "agent" to "plan", "permissionMode" to "auto"))
        fixture.session.add("metadata", metadata.deepCopy())
        fixture.selections.observe(fixture.session)
        assertEquals(model("high"), fixture.store.sessionSelectedModels.get("session"))
        assertEquals("plan", fixture.store.sessionPlanAgents.str("session"))
        assertEquals("auto", fixture.store.sessionPermissionModes.str("session"))
        fixture.selections.updateModel("session", model("high"), "/repo")
        fixture.selections.updateAgent("session", "plan", "/repo")
        fixture.selections.updateMode("session", Json.obj("mode" to "auto", "preconfigured" to true), "/repo")
        assertTrue(fixture.patches.isEmpty())
        assertEquals(metadata, fixture.session.obj("metadata"))
    }

    private fun model(variant: String?) = Json.obj("providerID" to "openai", "modelID" to "test").apply {
        variant?.let { addProperty("variant", it) }
    }

    private fun storedModel(variant: String?) = Json.obj("provider" to "openai", "model" to "test").apply {
        variant?.let { addProperty("variant", it) }
    }
}
