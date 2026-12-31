package varro.server

import com.google.gson.JsonObject
import varro.protocol.*

internal object OpenCodeV2Events {
    fun project(event: JsonObject, context: JsonObject): List<JsonObject> {
        val type = event.str("type") ?: return emptyList()
        val data = event.obj("data") ?: return emptyList()
        val properties = data.deepCopy().apply { add("timestamp", event.get("created")) }
        val sessionID = data.str("sessionID").orEmpty()
        val base = Json.obj("id" to event.get("id"), "seq" to event.obj("durable")?.get("seq"),
            "workspaceDirectory" to ((event.obj("location") ?: data.obj("location")).str("directory") ?: context.str("directory")))
        fun emit(name: String, props: JsonObject = properties) = base.deepCopy().apply { addProperty("type", name); add("properties", props) }
        fun next(props: JsonObject = properties) = listOf(emit(type.replaceFirst("session.", "session.next."), props))
        fun status(type: String) = Json.obj("type" to type).apply {
            if (context.hasNonNull("backgroundServices")) add("backgroundServices", context.get("backgroundServices"))
        }
        val background = status("busy").apply {
            addProperty("background", true)
            add("backgroundStartedAt", context.get("backgroundStartedAt"))
            add("backgroundCommand", context.get("backgroundCommand"))
            for (key in listOf("backgroundKind", "backgroundSessionID", "backgroundStuck")) if (context.hasNonNull(key)) add(key, context.get(key))
        }
        when (type) {
            "server.connected" -> return listOf(emit(type))
            "rpc.opencode.goal.changed" -> {
                val goal = SessionGoal.parse(data.get("goal"))
                if (sessionID.isEmpty() || data.get("goal")?.isJsonNull != true && goal == null) return emptyList()
                return listOf(emit("session.goal.updated", Json.obj("sessionID" to sessionID, "goal" to goal)))
            }
            "session.created" -> return listOf(emit(type, Json.obj("info" to data.deepCopy().apply {
                addProperty("id", sessionID); addProperty("title", data.str("title").orEmpty()); add("directory", base.get("workspaceDirectory"))
                add("time", Json.obj("created" to event.get("created"), "updated" to event.get("created")))
            })))
            "session.renamed" -> return listOf(emit("session.updated", Json.obj("info" to Json.obj("id" to sessionID, "title" to data.get("title"), "time" to Json.obj("updated" to event.get("created"))))))
            "session.deleted" -> return listOf(emit(type, Json.obj("sessionID" to sessionID, "info" to Json.obj("id" to sessionID))))
            "session.archived", "session.unarchived" -> return listOf(emit(type))
            "session.status.updated" -> return listOf(emit("session.status", properties.apply {
                if (context.bool("backgroundPending") == true && data.obj("status").str("type") == "idle") add("status", background)
            }))
            "session.execution.started" -> return listOf(emit("session.status", Json.obj("sessionID" to sessionID, "status" to if (context.bool("backgroundPending") == true) background else status("busy"))))
            // The server's completion time lets every window agree on the same read marker.
            "session.execution.succeeded" -> return listOf(emit("session.status", Json.obj("sessionID" to sessionID,
                "status" to if (context.bool("backgroundPending") == true) background else status("idle")).apply {
                event.long("created")?.let { addProperty("timestamp", it) }
            }))
            "session.execution.interrupted" -> return listOf(
                emit("session.error", Json.obj("sessionID" to sessionID, "error" to Json.obj("name" to "MessageAbortedError", "data" to Json.obj()))),
                emit("session.status", Json.obj("sessionID" to sessionID, "status" to if (context.bool("backgroundPending") == true) background else status("idle"))).apply {
                    addProperty("id", "${event.str("id")}:idle"); remove("seq")
                },
            )
            "session.execution.failed" -> {
                val result = mutableListOf<JsonObject>()
                val error = OpenCodeV2Projection.normalizeError(data.get("error"))
                if (context.bool("hasAssistant") != true && event.str("id") != null) {
                    val message = OpenCodeV2Projection.message(Json.obj("id" to event.str("id")!!.replaceFirst("evt_", "msg_"), "type" to "idle", "outcome" to "failed",
                        "time" to Json.obj("created" to event.get("created"))), sessionID, context.str("directory").orEmpty(), context.str("parentID").orEmpty(), context.deepCopy().apply { add("error", data.get("error")) })
                    result.add(emit("message.updated", Json.obj("info" to message.get("info"))).apply { addProperty("id", "${event.str("id")}:message"); remove("seq") })
                }
                result.add(emit("session.error", Json.obj("sessionID" to sessionID, "error" to Json.obj("name" to "APIError", "data" to Json.obj(
                    "message" to (error.str("message") ?: "OpenCode execution failed"), "statusCode" to error?.get("status"))))))
                result.add(emit("session.status", Json.obj("sessionID" to sessionID, "status" to status("idle"))).apply { addProperty("id", "${event.str("id")}:idle"); remove("seq") })
                return result
            }
            "permission.asked" -> return listOf(emit(type, OpenCodeV2Projection.permission(data)))
            "permission.replied" -> return listOf(emit(type))
            "form.created" -> return data.obj("form")?.takeIf { it.str("sessionID") != "global" }?.let { listOf(emit("question.asked", OpenCodeV2Projection.form(it))) }.orEmpty()
            "form.replied", "form.cancelled" -> return if (sessionID == "global") emptyList() else listOf(emit(if (type == "form.replied") "question.replied" else "question.rejected",
                Json.obj("sessionID" to data.get("sessionID"), "requestID" to data.get("id"))))
            "session.inbox.enqueued" -> return listOf(emit("session.next.prompt.admitted", properties.apply {
                val item = data.obj("item")
                if (item.str("type") == "user") OpenCodeV2Projection.promptOrigin(item.obj("payload").obj("metadata"), sessionID)
                    ?.let { addProperty("originSessionID", it) }
                add("messageID", data.get("inboxID"))
            }))
            "session.inbox.delivered" -> return listOf(emit("session.next.prompted", properties.apply { add("messageID", data.get("inboxID")) }))
            // Another client can remove a waiting message or change when it is delivered.
            "session.inbox.cancelled", "session.inbox.delivery.changed" ->
                return listOf(emit("session.next.inbox.updated", Json.obj("sessionID" to sessionID, "messageID" to data.get("inboxID"))))
            "session.skill.activated" -> return listOf(emit("session.next.synthetic"))
            "session.shell.started", "session.shell.ended" -> return next(properties.apply { add("callID", data.obj("shell")?.get("id")); add("output", data.obj("output")?.get("output")) })
            "session.agent.selected" -> return listOf(emit("session.next.agent.switched"))
            "session.model.selected" -> return listOf(emit("session.next.model.switched", properties.apply { add("model", data.obj("model")?.deepCopy()?.apply { add("modelID", get("id")) }) }))
            "session.retry.scheduled" -> return listOf(emit("session.status", Json.obj("sessionID" to sessionID, "status" to Json.obj("type" to "retry", "attempt" to data.get("attempt"), "next" to data.get("at"), "message" to (data.obj("error").str("message") ?: "Retrying")))))
            "session.step.streamed" -> return listOf(emit("session.next.context.updated", Json.obj("sessionID" to sessionID)))
            "session.compaction.failed" -> return listOf(emit("session.next.compaction.ended"), emit("session.error", Json.obj("sessionID" to sessionID,
                "error" to Json.obj("name" to "APIError", "data" to Json.obj("message" to (data.obj("error").str("message") ?: "Compaction failed"))))).apply { addProperty("id", "${event.str("id")}:error"); remove("seq") })
            "provider.updated", "model.updated", "agent.updated", "integration.updated", "credential.updated", "command.updated", "skill.updated" -> return listOf(emit("catalog.updated"))
            "config.updated" -> return listOf(emit("global.disposed"))
            // OpenCode reconciled a project's saved worktrees; the host drops its cached inventory.
            "worktree.updated" -> return listOf(emit(type))
        }
        if (Regex("^session\\.(text|reasoning)\\.").containsMatchIn(type)) {
            val id = data.str("assistantMessageID") ?: return emptyList()
            val ordinal = data.int("ordinal") ?: return emptyList()
            val kind = if (type.startsWith("session.text.")) "text" else "reasoning"
            return next(properties.apply { addProperty("textID", "$id:$kind:$ordinal"); addProperty("reasoningID", "$id:$kind:$ordinal") })
        }
        if (type in toolEvents) return next(properties.apply {
            add("callID", data.get("id")); add("structured", data.get("metadata"))
            OpenCodeV2Projection.toolTitle(data.get("metadata"))?.let { addProperty("title", it) } ?: remove("title")
            val native = data.get("native")?.takeUnless { it.isJsonNull }
            add("provider", if (type == "session.tool.called") native ?: data.get("state") else data.get("state"))
            add("result", if (type == "session.tool.called") data.get("resultState") else native ?: data.get("resultState"))
            addProperty("name", OpenCodeV2Projection.legacyAction(data.str("name"))); addProperty("output", OpenCodeV2Projection.toolOutput(data.get("content")))
        })
        if (type in setOf("session.step.started", "session.step.ended", "session.step.failed")) return next(properties.apply {
            if (type == "session.step.started" && data.num("started") != null) add("timestamp", data.get("started"))
            add("model", data.obj("model")?.deepCopy()?.apply { add("modelID", get("id")) }); addProperty("executionContinues", true)
        }) + if (type == "session.step.ended" && context.bool("backgroundPending") == true)
            listOf(emit("session.status", Json.obj("sessionID" to sessionID, "status" to background)).apply { addProperty("id", "${event.str("id")}:waiting"); remove("seq") }) else emptyList()
        if (Regex("^session\\.(compaction|revert)\\.").containsMatchIn(type) || type in setOf("session.synthetic", "session.moved")) return next()
        return if (sessionID.isNotEmpty() && event.obj("durable").long("seq") != null)
            listOf(emit("session.next.context.updated", Json.obj("sessionID" to sessionID)).apply { addProperty("sequenceOnly", true) }) else emptyList()
    }

    private val toolEvents = setOf("session.tool.input.started", "session.tool.input.delta", "session.tool.input.ended",
        "session.tool.called", "session.tool.progress", "session.tool.success", "session.tool.failed")
}
