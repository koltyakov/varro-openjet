package varro.store

import com.google.gson.JsonObject
import com.intellij.openapi.components.Service
import com.intellij.util.xmlb.XmlSerializer
import org.junit.Assert.*
import org.junit.Test
import varro.protocol.*

class VarroModelStoreTest {
    @Test fun `legacy agent pins are normalized but malformed updates do not remove pins`() {
        val store = VarroModelStore()
        store.migrate(Json.obj("pinnedAgents" to listOf("plan", 42, "plan", "x".repeat(4097))))
        val base = store.modelPreferences
        assertEquals(listOf("plan"), base.arr("pinnedAgents")!!.strings())
        for (invalid in listOf(42, listOf(false), listOf("x".repeat(4097)), List(10_001) { "a" })) {
            val malformed = Json.obj("pinnedAgents" to invalid)
            store.update(malformed, JsonObject())
            store.update(base, malformed)
            assertEquals(base, store.modelPreferences)
        }
    }

    @Test fun `agent pins from stale views merge and unpinning persists across restart`() {
        val base = Json.obj("pinnedModels" to listOf("provider:model"))
        val store = VarroModelStore().apply { migrate(base) }
        store.update(base, base)
        assertFalse(store.modelPreferences.has("pinnedAgents"))

        store.update(base, base.deepCopy().apply { add("pinnedAgents", Json.array(listOf("team/reviewer"))) })
        store.update(base, base.deepCopy().apply { add("pinnedAgents", Json.array(listOf("plan"))) })
        val pinned = store.modelPreferences
        assertEquals(listOf("team/reviewer", "plan"), pinned.arr("pinnedAgents")!!.strings())

        store.update(pinned, pinned.deepCopy().apply { add("pinnedAgents", Json.array(listOf("plan"))) })
        store.update(base, base)
        assertEquals(listOf("plan"), restore(store).modelPreferences.arr("pinnedAgents")!!.strings())
    }

    @Test fun `concurrent provider pin renames additions and removals survive stale views and restart`() {
        val base = Json.obj("providerLimitPins" to Json.obj("openai" to "", "anthropic" to "Claude"))
        val store = VarroModelStore().apply { modelPreferences = base }
        store.update(base, base.deepCopy().apply { obj("providerLimitPins")!!.addProperty("openai", "Codex") })
        store.update(base, base.deepCopy().apply { obj("providerLimitPins")!!.addProperty("google", "Gemini") })
        store.update(base, base.deepCopy().apply { obj("providerLimitPins")!!.remove("anthropic") })
        assertEquals(Json.obj("openai" to "Codex", "google" to "Gemini"), restore(store).modelPreferences.obj("providerLimitPins"))
        assertFalse(base.obj("providerLimitPins")!!.has("google"))
    }
    @Test fun `last model persists and stale unrelated preference updates do not overwrite it`() {
        val base = Json.obj("lastSelectedModel" to Json.obj("providerID" to "one", "modelID" to "first", "variant" to "high"))
        val store = VarroModelStore().apply { modelPreferences = base }
        val next = Json.obj("providerID" to "two", "modelID" to "second")
        store.update(base, base.deepCopy().apply { add("lastSelectedModel", next) })
        store.update(base, base.deepCopy().apply { add("pinnedModels", Json.array(listOf("one:first"))) })
        assertEquals(next, restore(store).modelPreferences.obj("lastSelectedModel"))
    }
    @Test
    fun `model preferences are application scoped`() {
        assertArrayEquals(arrayOf(Service.Level.APP), VarroModelStore::class.java.getAnnotation(Service::class.java).value)
    }

    @Test
    fun `first project preferences migrate and later projects cannot overwrite them`() {
        val first = VarroStore()
        first.loadState(VarroStore.StoreState().apply {
            modelPreferences = """{"pinned":["provider/first"],"customNames":{"provider/first":"My model"}}"""
        })
        val second = VarroStore()
        second.loadState(VarroStore.StoreState().apply {
            modelPreferences = """{"pinned":["provider/second"]}"""
        })
        val global = VarroModelStore()
        assertFalse(global.migrate(JsonObject()))
        assertTrue(global.migrate(first.legacyModelPreferences))
        assertFalse(global.migrate(second.legacyModelPreferences))
        assertEquals(first.legacyModelPreferences, global.modelPreferences)

        val updated = Json.parse("""{"hidden":["provider/first"],"order":["provider/second"]}""").asJsonObject
        global.modelPreferences = updated
        val restored = restore(global)
        assertEquals(updated, restored.modelPreferences)
        assertFalse(restored.migrate(first.legacyModelPreferences))
    }

    @Test
    fun `clearing preferences remains authoritative after restart`() {
        val global = VarroModelStore()
        global.modelPreferences = JsonObject()
        val restored = restore(global)
        assertFalse(restored.migrate(Json.obj("pinned" to listOf("provider/old"))))
        assertEquals(JsonObject(), restored.modelPreferences)
    }

    @Test
    fun `reading and writing preferences does not retain mutable JSON references`() {
        val global = VarroModelStore()
        val preferences = Json.obj("custom" to "saved")
        global.modelPreferences = preferences
        preferences.addProperty("custom", "changed")
        global.modelPreferences.addProperty("custom", "also changed")
        assertEquals(Json.obj("custom" to "saved"), global.modelPreferences)
    }

    @Test fun `stale views preserve explicit removals while changing other model preferences`() {
        val base = Json.obj("addedModels" to listOf("provider:one", "provider:two"),
            "removedModels" to emptyList<String>(), "pinnedModels" to emptyList<String>())
        val store = VarroModelStore().apply { modelPreferences = base }
        store.update(base, base.deepCopy().apply {
            add("addedModels", Json.array(listOf("provider:two")))
            add("removedModels", Json.array(listOf("provider:one")))
        })
        store.update(base, base.deepCopy().apply { add("pinnedModels", Json.array(listOf("provider:two"))) })
        val restored = VarroModelStore().apply { loadState(store.getState()) }.modelPreferences
        assertEquals(listOf("provider:one"), restored.arr("removedModels")!!.strings())
        assertEquals(listOf("provider:two"), restored.arr("addedModels")!!.strings())
        assertEquals(listOf("provider:two"), restored.arr("pinnedModels")!!.strings())
        store.update(restored, restored.deepCopy().apply {
            add("removedModels", Json.array(emptyList<String>()))
            add("addedModels", base.get("addedModels"))
        })
        assertTrue(store.modelPreferences.arr("removedModels")!!.isEmpty)
        assertEquals(setOf("provider:one", "provider:two"), store.modelPreferences.arr("addedModels")!!.strings().toSet())
    }

    private fun restore(store: VarroModelStore): VarroModelStore = VarroModelStore().apply {
        loadState(XmlSerializer.deserialize(XmlSerializer.serialize(store.state), VarroModelStore.StoreState::class.java))
    }
}
