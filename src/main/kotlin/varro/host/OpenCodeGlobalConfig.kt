package varro.host

import com.google.gson.JsonObject
import varro.protocol.*
import varro.server.OpenCodeV2Projection
import varro.store.JsonJournal
import java.nio.file.Files
import java.nio.file.Path

/** V2 has no legacy global-config patch route. Edit only the selected global file. */
internal class OpenCodeGlobalConfig(private val directory: Path) {
    // Every open project writes the same global configuration.
    fun patch(patch: JsonObject) = synchronized(writeLock) {
        val path = directory.resolve("opencode.jsonc").takeIf(Files::exists) ?: directory.resolve("opencode.json")
        val document = if (Files.exists(path)) {
            require(Files.size(path) <= 4 * 1024 * 1024) { "OpenCode configuration is too large" }
            Json.parse(ProjectPermissionConfig.stripJsonComments(Files.readString(path))).asJsonObject
        } else Json.obj()
        val native = listOf("agents", "permissions", "providers", "commands", "plugins").any(document::has)
        patch.entrySet().forEach { (key, value) ->
            if (key == "small_model") {
                updateTitleModel(document, value.asString)
            } else if (key == "agent") {
                value.asJsonObject.entrySet().forEach { (name, fields) ->
                    val useNative = if (fields.asJsonObject.str("model") == "") document.obj("agents").obj(name).hasNonNull("model")
                    else if (name == "vision") document.obj("agents").obj(name) != null || document.obj("agent").obj(name) == null
                    else native
                    val targetKey = if (useNative) "agents" else "agent"
                    val agents = document.obj(targetKey) ?: Json.obj().also { document.add(targetKey, it) }
                    val agent = agents.obj(name) ?: Json.obj().also { agents.add(name, it) }
                    fields.asJsonObject.entrySet().forEach { (field, setting) ->
                        when {
                            field == "model" && setting.asString.isEmpty() -> agent.remove(field)
                            useNative && field == "prompt" -> agent.add("system", setting)
                            useNative && field == "permission" -> agent.add("permissions", OpenCodeV2Projection.rules(PermissionService.fromConfig(setting)))
                            else -> agent.add(field, setting)
                        }
                    }
                }
            } else document.add(key, value)
        }
        JsonJournal(path).write(document)
    }

    private fun updateTitleModel(document: JsonObject, model: String) {
        val legacyTitle = document.obj("agent").obj("title").hasNonNull("model")
        val key = when {
            document.obj("agents").obj("title") != null -> "agents"
            legacyTitle -> "agent"
            document.has("small_model") -> "small_model"
            document.has("agent") && !document.has("agents") -> "small_model"
            else -> "agents"
        }
        if (key == "small_model") {
            if (model.isEmpty()) document.remove(key) else document.addProperty(key, model)
            return
        }
        val agents = document.obj(key) ?: Json.obj().also { document.add(key, it) }
        val title = agents.obj("title") ?: Json.obj().also { agents.add("title", it) }
        if (model.isNotEmpty()) {
            title.addProperty("model", model)
            return
        }
        title.remove("model")
        // An empty native title masks older assignments in a mixed-format file.
        if (title.size() == 0 && !(key == "agents" && (legacyTitle || document.has("small_model")))) {
            agents.remove("title")
            if (agents.size() == 0) document.remove(key)
        }
    }

    private companion object {
        val writeLock = Any()
    }
}
