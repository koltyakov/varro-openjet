package varro.host

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import varro.protocol.*
import varro.server.ReadOrder
import varro.store.VarroStore
import java.util.concurrent.ConcurrentHashMap

/** OpenCode metadata is authoritative; IDE storage remains the fallback for older sessions. */
class SessionSelections(
    private val store: VarroStore,
    private val publishAgent: (String, String?, String?) -> Unit = { _, _, _ -> },
    private val acknowledgeModel: (String, String) -> Unit = { _, _ -> },
    rules: SessionRules? = null,
    private val request: (String, String, JsonElement?, String?) -> JsonElement?,
) {
    /** Rule changes share the selections' locks, so neither can overwrite the other's metadata. */
    val rules: SessionRules = rules ?: SessionRules(request = request)
    private val locks get() = rules.locks
    private fun <T> write(id: String, action: () -> T): T = locks.write(id, action)

    /** Newest read or confirmed write each session's selections came from. */
    private val orders = ConcurrentHashMap<String, Long>()

    fun forget(id: String) {
        orders.remove(id)
        rules.forget(id)
    }

    /** [readOrder] is the [ReadOrder] taken before the session was requested; live events have none. */
    fun observe(session: JsonObject, readOrder: Long? = null) {
        val id = session.text("id") ?: return
        // A response/event during a local write must not publish an unconfirmed selection.
        locks.ifIdle(id) {
            // A read sent before the current selection was confirmed can return after it.
            val stale = readOrder != null && readOrder < (orders[id] ?: 0)
            if (!stale) {
                if (readOrder != null && session.obj("metadata").obj("varro") != null) orders[id] = readOrder
                restore(id, session.obj("metadata"))
            }
        }
    }

    private fun restore(id: String, metadata: JsonObject?, selectionId: String? = null) {
        val varro = metadata.obj("varro")
        model(varro?.get("model"), "provider", "model")?.let {
            if (store.sessionSelectedModels.get(id) != it) store.updateSessionModel(id, it)
        }
        varro.text("agent")?.let { agent ->
            if (store.sessionPlanAgents.str(id) != agent || selectionId != null) {
                store.updateSessionAgent(id, agent)
                publishAgent(id, agent, selectionId)
            }
        }
        varro.str("permissionMode")?.takeIf { it in SessionPermissionRules.MODES }?.let {
            if (store.sessionPermissionModes.str(id) != it) store.updateSessionPermissionMode(id, Json.toElement(it))
        }
    }

    fun updateModel(id: String, value: JsonElement?, directory: String?, selectionId: String? = null) = write(id) {
        require(selectionId == null || selectionId.isNotEmpty() && selectionId.length <= 128) { "Invalid model selection id" }
        if (value == null || value.isJsonNull) store.updateSessionModel(id, null)
        else {
            val selection = model(value) ?: error("Invalid session model")
            val stored = Json.obj("provider" to selection.str("providerID"), "model" to selection.str("modelID")).apply {
                selection.str("variant")?.let { addProperty("variant", it) }
            }
            update(id, Json.obj("model" to stored), directory)
        }
        selectionId?.let { acknowledgeModel(id, it) }
    }

    fun updateAgent(id: String, agent: String, directory: String?, selectionId: String? = null) = write(id) {
        require(agent.isNotBlank()) { "Invalid session agent" }
        require(selectionId == null || selectionId.isNotEmpty() && selectionId.length <= 128) { "Invalid agent selection id" }
        try {
            update(id, Json.obj("agent" to agent), directory, selectionId = selectionId)
        } catch (error: Exception) {
            // Release the renderer's pending selection without confirming an unsaved agent.
            if (selectionId != null) publishAgent(id, null, selectionId)
            throw error
        }
    }

    fun updateMode(id: String, body: JsonObject, directory: String?): JsonObject = write(id) {
        val mode = body.str("mode")
        require(mode in SessionPermissionRules.MODES) { "Invalid permission mode" }
        val confirmed = if (body.bool("preconfigured") == true) rules.recordMode(id, mode!!, directory)
            else rules.installMode(id, mode!!, body.takeIf { mode == "default" && it.has("defaultPermission") }
                ?.let { SessionPermissionRules.read(PermissionService.validateRules(it.get("defaultPermission"))) }, directory)
        orders[id] = ReadOrder.next()
        restore(id, confirmed.obj("metadata"))
        if (store.sessionPermissionModes.str(id) != mode) store.updateSessionPermissionMode(id, Json.toElement(mode))
        confirmed
    }

    /** Installs [mode] in another client's session that passes [verify], and confirms its rules and mode together. */
    fun installExternalMode(id: String, mode: String, directory: String, verify: (JsonObject) -> Boolean): Boolean = write(id) {
        val session = request("GET", "/session/$id", null, directory).asObjectOrNull()
        if (session.str("id") != id || !verify(session!!)) return@write false
        val confirmed = rules.installMode(id, mode, null, directory)
        check(confirmed.str("id") == id && confirmed.obj("metadata").obj("varro").str("permissionMode") == mode &&
            SessionPermissionRules.split(confirmed).mode == mode) { "OpenCode did not confirm the external session permission mode" }
        orders[id] = ReadOrder.next()
        restore(id, confirmed.obj("metadata"))
        true
    }

    private fun update(id: String, selection: JsonObject, directory: String?, selectionId: String? = null) {
        require(id.matches(Regex("[A-Za-z0-9_-]+"))) { "Invalid session id" }
        val path = "/session/$id"
        val session = request("GET", path, null, directory).asObjectOrNull()
        require(session.str("id") == id) { "Cannot verify session selection metadata" }
        val varro = session.obj("metadata").obj("varro")
        val metadata = V1SessionRules.varroMetadata(session.obj("metadata"),
            *selection.entrySet().map { it.key to it.value }.toTypedArray())
        if (selection.entrySet().any { (key, value) -> varro?.get(key) != value })
            request("PATCH", path, Json.obj("metadata" to metadata), directory).asObjectOrNull()
                ?: error("Could not save session selection metadata")
        orders[id] = ReadOrder.next()
        restore(id, metadata, selectionId)
    }

    companion object {
        private fun model(value: JsonElement?, providerKey: String = "providerID", modelKey: String = "modelID"): JsonObject? {
            val record = value.asObjectOrNull() ?: return null
            val provider = record.text(providerKey) ?: return null
            val model = record.text(modelKey) ?: return null
            val variant = record.get("variant")
            if (variant != null && (variant.isJsonPrimitive.not() || !variant.asJsonPrimitive.isString)) return null
            return Json.obj("providerID" to provider, "modelID" to model).apply {
                record.str("variant")?.takeIf { it.isNotEmpty() }?.let { addProperty("variant", it) }
            }
        }
    }
}
