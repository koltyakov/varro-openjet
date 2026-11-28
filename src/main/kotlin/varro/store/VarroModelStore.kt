package varro.store

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.intellij.openapi.components.PersistentStateComponent
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import com.intellij.openapi.components.service
import com.intellij.util.messages.Topic
import varro.protocol.Json
import varro.protocol.asObjectOrNull
import varro.protocol.arr
import varro.protocol.obj
import varro.protocol.strings

// Match the shared model-preference decoder for both persisted and incoming agent pins.
private const val MAX_PINS = 10_000
private const val MAX_INSPECTED_PINS = 20_000
private fun validAgentPin(value: JsonElement) =
    value.isJsonPrimitive && value.asJsonPrimitive.isString && value.asString.length <= 4_096

private fun JsonObject.hasValidAgentPins(): Boolean {
    if (!has("pinnedAgents")) return true
    val pins = arr("pinnedAgents") ?: return false
    return pins.size() <= MAX_PINS && pins.all(::validAgentPin)
}

private fun JsonObject.normalizeAgentPins(): JsonObject = apply {
    if (has("pinnedAgents")) {
        val pins = arr("pinnedAgents")?.asSequence().orEmpty().take(MAX_INSPECTED_PINS)
            .filter(::validAgentPin).map { it.asString }.distinct().take(MAX_PINS)
        add("pinnedAgents", Json.array(pins.asIterable()))
    }
}

/** Apply this view's additions and removals to the latest ordered list of pins or models. */
internal fun mergePreferenceList(key: String, base: JsonObject, next: JsonObject, merged: JsonObject) {
    val before = base.arr(key)?.strings().orEmpty().toSet()
    val after = next.arr(key)?.strings().orEmpty()
    val removed = before - after.toSet()
    merged.add(key, Json.array((merged.arr(key)?.strings().orEmpty().filterNot { it in removed } +
        after.filterNot { it in before }).distinct()))
}

/** IDE-local model cache, synchronized across products by OpenJetSharedSettings once initialized. */
@Service(Service.Level.APP)
@State(name = "VarroOpenJetModelStore", storages = [Storage("varro-openjet.xml")])
class VarroModelStore : PersistentStateComponent<VarroModelStore.StoreState> {
    class StoreState {
        @JvmField var modelPreferences: String = "{}"
        @JvmField var initialized: Boolean = false
    }

    private var state = StoreState()

    override fun getState(): StoreState = state

    override fun loadState(state: StoreState) {
        this.state = state
    }

    var modelPreferences: JsonObject
        @Synchronized get() = Json.parseOrNull(state.modelPreferences).asObjectOrNull()?.normalizeAgentPins() ?: JsonObject()
        @Synchronized set(value) {
            state.modelPreferences = Json.stringify(value)
            state.initialized = true
        }

    /** Apply only the changes made by this view, retaining concurrent edits from other chats. */
    @Synchronized
    fun update(base: JsonObject?, next: JsonObject) {
        if (base?.hasValidAgentPins() == false || !next.hasValidAgentPins()) return
        if (base == null) {
            modelPreferences = next
            return
        }
        val merged = modelPreferences
        if (base.get("lastSelectedModel") != next.get("lastSelectedModel")) {
            if (next.has("lastSelectedModel")) merged.add("lastSelectedModel", next.get("lastSelectedModel").deepCopy())
            else merged.remove("lastSelectedModel")
        }
        for (key in listOf("hiddenProviders", "hiddenModels", "addedModels", "removedModels", "pinnedModels")) {
            mergePreferenceList(key, base, next, merged)
        }
        if (base.has("pinnedAgents") || next.has("pinnedAgents")) {
            mergePreferenceList("pinnedAgents", base, next, merged)
        }
        for (key in listOf("providerOrder", "modelOrder")) {
            val order = if (base.get(key) != next.get(key)) next.arr(key) else merged.arr(key)
            merged.add(key, order?.deepCopy() ?: Json.array(emptyList<String>()))
        }
        for (key in listOf("modelVariantSelections", "modelDisplayNames", "providerLimitPins")) {
            val before = base.obj(key) ?: JsonObject()
            val after = next.obj(key) ?: JsonObject()
            val values = merged.obj(key) ?: JsonObject()
            for (name in before.keySet() + after.keySet()) {
                if (before.get(name) == after.get(name)) continue
                if (after.has(name)) values.add(name, after.get(name).deepCopy()) else values.remove(name)
            }
            merged.add(key, values)
        }
        modelPreferences = merged
    }

    /** An old project or browser snapshot must never replace established global preferences. */
    @Synchronized
    fun migrate(preferences: JsonObject): Boolean {
        if (state.initialized || modelPreferences.size() > 0 || preferences.size() == 0) return false
        modelPreferences = preferences.deepCopy().normalizeAgentPins()
        return true
    }

    fun interface Listener {
        fun preferencesChanged()
    }

    companion object {
        val TOPIC = Topic.create("Varro model preferences changed", Listener::class.java)

        fun getInstance(): VarroModelStore = service()
    }
}
