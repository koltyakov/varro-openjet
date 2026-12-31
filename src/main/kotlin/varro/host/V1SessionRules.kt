package varro.host

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.intellij.openapi.diagnostic.logger
import varro.protocol.*
import java.security.SecureRandom

/** A message or slash command that is about to be sent. */
class SessionSend(
    val body: JsonObject? = null,
    /** The configuration of a slash command can select another agent than the request names. */
    val isCommand: Boolean = false,
    /** The sender gets a held message back and repeats it under a new ID. */
    val returnsHeld: Boolean = false,
    val isCancelled: () -> Boolean = { false },
) {
    /** When [SessionRules] started to expect the turn of this message. */
    internal var startedAt: Long? = null
    fun checkCancelled() { if (isCancelled()) throw java.util.concurrent.CancellationException("OpenCode request cancelled") }
}

/**
 * Replaces the rules of a V1 session. An update only appends to the list. A prompt with a `tools`
 * record replaces it, so this adds an empty message without running the model and then deletes it.
 *
 * The list is empty in between, so the new rules are first stored in the session metadata, which
 * the message does not change. If this fails after that, [finish] continues, also after a restart.
 *
 * Port of `v1-session-rules.ts`. Callers hold the session's lock.
 */
internal class V1SessionRules(
    private val request: (String, String, JsonElement?) -> JsonElement?,
    /** A turn that started without the session's rules was stopped. */
    private val onTurnStopped: () -> Unit,
) {
    private data class Replacement(val sessionID: String, val messageID: String, val rules: List<PermissionRule>, val ownStart: Int) {
        fun toJson() = Json.obj("sessionID" to sessionID, "messageID" to messageID, "rules" to rules.toJson(), "ownStart" to ownStart)
    }

    /**
     * Returns false when the session cannot be changed now: a running turn would pick the message up,
     * and any prompt discards undone messages. Throws when the new rules are not confirmed.
     */
    fun replace(session: JsonObject, mode: String?, own: List<PermissionRule>): Boolean {
        val id = session.str("id")!!
        val model = session.obj("model") ?: return false
        val agent = session.str("agent") ?: return false
        if (session.hasNonNull("revert") || !isIdle(id)) return false

        val messageID = OpenCodeId.message()
        val modeRules = if (mode == "default") SessionPermissionRules.FALLBACK else SessionPermissionRules.forMode(mode)
        val replacement = Replacement(id, messageID, modeRules + own, modeRules.size)
        val saved = attempt("store session rules") {
            request("PATCH", path(id), Json.obj("metadata" to
                varroMetadata(session.obj("metadata"), "permissionRulesReplacement" to replacement.toJson()))).asObjectOrNull()
        }
        if (saved == null || read(saved)?.messageID != messageID) return false
        // An undo or a turn can have started meanwhile.
        if (saved.hasNonNull("revert") || !isIdle(id)) return false

        val placeholder = Json.obj("messageID" to messageID, "noReply" to true,
            // The session's current selection, so the message does not change it.
            "agent" to agent, "model" to Json.obj("providerID" to model.get("providerID"), "modelID" to model.get("id")),
            "tools" to Json.obj(placeholderRule(messageID) to true), "parts" to JsonArray())
        model.str("variant")?.takeIf { it != "default" }?.let { placeholder.addProperty("variant", it) }
        val cleared = try {
            request("POST", "${path(id)}/message", placeholder)
            saved.deepCopy().apply {
                add("permission", listOf(PermissionRule(placeholderRule(messageID), "*", "allow")).toJson())
            }
        } catch (failure: Exception) {
            log.warn("Could not replace session rules: ${failure.message}")
            // Only the reply can be missing. The list tells whether the server applied the message.
            val current = try { session(id) } catch (cause: Exception) { throw unconfirmed(cause) }
            if (!wasCleared(current, replacement)) return false
            current
        }
        finish(cleared)
        return true
    }

    /**
     * Writes the rules of a replacement that cleared the list and did not finish. Returns the current
     * session. Throws when the rules are not confirmed. No message may be sent then.
     */
    fun finish(session: JsonObject): JsonObject {
        val replacement = read(session)?.takeIf { wasCleared(session, it) } ?: return session
        val id = replacement.sessionID
        try {
            val (restored, start) = restore(session, replacement)
            stopTurnWithoutRules(id)
            attempt("remove the rule placeholder message") {
                request("DELETE", "${path(id)}/message/${replacement.messageID}", null)
            }
            // V1 writes metadata before rules, so removing the copy in the same request could lose both.
            return request("PATCH", path(id), Json.obj("metadata" to varroMetadata(restored.obj("metadata"),
                "permissionRulesStart" to Json.obj("sessionID" to id, "index" to start + replacement.ownStart),
                "permissionRulesReplacement" to null))).asObjectOrNull()?.takeIf { it.str("id") == id }
                ?: error("404 Session not found")
        } catch (cause: Exception) { throw unconfirmed(cause) }
    }

    enum class Settled { UNCHANGED, REPLACED, BLOCKED }

    /** @property own The user's rules, which follow the [installed] ones. */
    private class Reset(val mode: String?, val own: List<PermissionRule>, val installed: List<PermissionRule>,
        /** False when only new subagents would notice the leftover rules. */
        val isRequired: Boolean)

    /**
     * Removes rules that must not affect the next message or its subagents, and keeps the user's.
     * [Settled.BLOCKED] means that the message must wait, because a running turn prevents the change.
     */
    fun settle(session: JsonObject, isBusy: Boolean, hasRemovedRules: Boolean, send: SessionSend?): Settled {
        val reset = send?.let { findReset(session) }
        if (reset == null && !hasRemovedRules) return Settled.UNCHANGED
        val layers = SessionPermissionRules.split(session)
        val own = SessionPermissionRules.mergeLatest(reset?.own ?: layers.own)
        if (!isBusy && replace(withSelection(session, send), if (reset != null) reset.mode else layers.mode, own)) return Settled.REPLACED
        if (send == null || reset?.isRequired != true || appliesLeftovers(session, reset, send)) return Settled.UNCHANGED
        check(!session.hasNonNull("revert")) {
            "This chat still has permission rules of another agent, and Varro cannot remove them while messages are undone. Redo them, then send again."
        }
        return Settled.BLOCKED
    }

    /**
     * Finds agent rules that a change to Default left in the session. They override the rules of
     * whichever agent runs next: Build's would lift the limits of Ask. OpenCode already applies the
     * agent's own rules, so the next message needs none of them.
     */
    private fun findReset(session: JsonObject): Reset? {
        val rules = SessionPermissionRules.read(session.get("permission"))
        val layers = SessionPermissionRules.split(session)
        var mode = layers.mode
        var own = layers.own
        if (!layers.exact) {
            // An older Varro version did not record where the agent rules end.
            val agents = agentRules().values.toList()
            val end = NativePermissionRules.agentRulesEnd(own, agents)
            if (end > 0 || session.obj("metadata").obj("varro").str("permissionMode") == "default") {
                mode = null
                own = if (end > 0) own.drop(end) else NativePermissionRules.denials(NativePermissionRules.withoutAgentRules(own, agents))
            }
        }
        val installed = rules.take(rules.size - own.size).filterNot { it.permission.startsWith(PLACEHOLDER_RULE) }
        val isRequired = mode == null && installed.isNotEmpty()
        // Subagents of any later mode still get the denials.
        val isInherited = installed.any { rule -> rule.action == "deny" && own.none(rule::isSame) }
        return if (isRequired || isInherited) Reset(mode, own, installed, isRequired) else null
    }

    private fun agentRules(): Map<String, List<PermissionRule>> {
        val agents = request("GET", "/agent", null).asArrayOrNull()?.takeUnless { it.isEmpty }
            ?: error("OpenCode returned no agents, so the rules of this session cannot be checked")
        return agents.associate { it.asObjectOrNull().str("name").orEmpty() to SessionPermissionRules.read(it.asObjectOrNull()?.get("permission")) }
    }

    /**
     * Whether a message can be sent although its session still has agent rules. They must be those of
     * the message's own agent, and nothing that only another agent denies may reach its subagents.
     */
    private fun appliesLeftovers(session: JsonObject, reset: Reset, send: SessionSend): Boolean {
        val name = send.body.str("agent")
        if (send.isCommand || name == null) return false
        // V1 reads the rules when a turn starts. A message that joins it cannot bring another agent.
        if (!session.hasNonNull("revert") && session.str("agent") != name) return false
        val agents = agentRules()
        val current = agents[name].orEmpty()
        if (current.isEmpty() || NativePermissionRules.agentRulesEnd(reset.installed, listOf(current)) != reset.installed.size) return false
        return reset.installed.none { rule ->
            rule.action == "deny" && current.none(rule::isSame) && agents.values.any { rules -> rules.any(rule::isSame) }
        }
    }

    /** A chat without messages has no agent and model yet. It gets those of the message anyway. */
    private fun withSelection(session: JsonObject, send: SessionSend?): JsonObject {
        val body = send?.body ?: return session
        val selected = session.deepCopy()
        if (!session.hasNonNull("agent")) body.str("agent")?.let { selected.addProperty("agent", it) }
        if (!session.hasNonNull("model")) {
            val route = body.str("model")
            val provider = if (route != null) route.substringBefore('/') else body.obj("model").text("providerID")
            val model = if (route != null) route.substringAfter('/', "") else body.obj("model").text("modelID")
            if (!provider.isNullOrBlank() && !model.isNullOrBlank())
                selected.add("model", Json.obj("providerID" to provider, "id" to model, "variant" to body.str("variant")))
        }
        return selected
    }

    private fun restore(session: JsonObject, replacement: Replacement): Pair<JsonObject, Int> {
        var current = session
        repeat(RESTORE_ATTEMPTS) {
            restoredAt(current, replacement)?.let { return current to it }
            current = attempt("write session rules") {
                request("PATCH", path(replacement.sessionID), Json.obj("permission" to replacement.rules.toJson())).asObjectOrNull()
            } ?: session(replacement.sessionID)
        }
        return current to (restoredAt(current, replacement) ?: error("The session list does not contain the rules"))
    }

    /** V1 reads the rules when a turn starts. A turn that started too early never sees the new ones. */
    private fun stopTurnWithoutRules(id: String) {
        if (isIdle(id)) return
        request("POST", "${path(id)}/abort", null)
        check(isIdle(id)) { "A turn without the rules still runs" }
        onTurnStopped()
    }

    private fun isIdle(id: String): Boolean {
        val statuses = request("GET", "/session/status", null).asObjectOrNull() ?: return false
        return (statuses.obj(id).str("type") ?: "idle") == "idle"
    }

    private fun session(id: String): JsonObject =
        request("GET", path(id), null).asObjectOrNull()?.takeIf { it.str("id") == id } ?: error("404 Session not found")

    private fun <T> attempt(action: String, run: () -> T): T? =
        try { run() } catch (failure: Exception) { log.warn("Could not $action: ${failure.message}"); null }

    companion object {
        /**
         * Names no tool. A replaced list always starts with this rule, because V1 needs one entry. The
         * message ID that follows it tells which replacement cleared the list.
         */
        private const val PLACEHOLDER_RULE = "varro-rule-reset"
        private const val RESTORE_ATTEMPTS = 2
        private val log = logger<V1SessionRules>()
        private fun placeholderRule(messageID: String) = "$PLACEHOLDER_RULE-$messageID"
        private fun path(id: String) = "/session/$id"

        /** The empty message that [replace] adds and deletes again. */
        fun isPlaceholderMessage(info: JsonObject?): Boolean =
            info.obj("tools")?.keySet().orEmpty().any { it.startsWith(PLACEHOLDER_RULE) }

        /**
         * Subagents get a copy of every denial and external-directory rule in the parent's list, whether or
         * not a later rule replaced it. Appending a rule therefore cannot undo one of these for them.
         */
        fun leavesInherited(stored: List<PermissionRule>, next: List<PermissionRule>): Boolean =
            stored.any { (it.action == "deny" || it.permission == "external_directory") && it !in next }

        /** Session metadata with updated `varro` fields. A null value removes the field. */
        fun varroMetadata(metadata: JsonObject?, vararg fields: Pair<String, Any?>): JsonObject {
            val result = metadata?.deepCopy() ?: JsonObject()
            val varro = result.obj("varro") ?: JsonObject()
            varro.addProperty("schemaVersion", 1)
            fields.forEach { (name, value) -> if (value == null) varro.remove(name) else varro.add(name, Json.toElement(value)) }
            result.add("varro", varro)
            return result
        }

        private fun read(session: JsonObject): Replacement? {
            val stored = session.obj("metadata").obj("varro").obj("permissionRulesReplacement") ?: return null
            // V1 copies the metadata of a session into its forks.
            val id = stored.str("sessionID")?.takeIf { it == session.str("id") } ?: return null
            return Replacement(id, stored.str("messageID") ?: return null,
                SessionPermissionRules.read(stored.get("rules")), stored.int("ownStart") ?: return null)
        }

        private fun wasCleared(session: JsonObject, replacement: Replacement): Boolean =
            SessionPermissionRules.read(session.get("permission")).firstOrNull()?.permission == placeholderRule(replacement.messageID)

        /** Where the stored rules are in the session's list again. */
        private fun restoredAt(session: JsonObject, replacement: Replacement): Int? {
            // Paths in a response can be spelled differently than in the request, but alike within it.
            val rules = (read(session) ?: replacement).rules
            val current = SessionPermissionRules.read(session.get("permission"))
            return (1..current.size - rules.size).firstOrNull { start -> rules.indices.all { current[start + it].isSame(rules[it]) } }
        }

        private fun unconfirmed(cause: Exception) = IllegalStateException(
            "OpenCode did not confirm the rules of this session. Varro keeps a copy and does not send messages here until the rules are back. Try again.", cause)
    }
}

/** Message IDs that sort after every earlier message, as OpenCode generates them. Port of `opencode-id.ts`. */
internal object OpenCodeId {
    private const val BASE62 = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz"
    private const val AUTOMATIC_SUFFIX = "VrAuto"
    fun automaticMessage() = message().dropLast(AUTOMATIC_SUFFIX.length) + AUTOMATIC_SUFFIX
    fun isAutomatic(id: String?) = id?.endsWith(AUTOMATIC_SUFFIX) == true
    /** A newer ID for the same prompt. */
    fun renew(id: String) = if (isAutomatic(id)) automaticMessage() else message()
    private val random = SecureRandom()
    private var last = 0L

    @Synchronized fun message(now: Long = System.currentTimeMillis()): String {
        // After the preceding server message, and in order within one millisecond.
        last = maxOf(now + 1, last + 1)
        // OpenCode stores timestamp * 0x1000 in six bytes, leaving 36 timestamp bits.
        val encoded = (last % (1L shl 36)) * 0x1000 + 1
        return "msg_" + encoded.toString(16).padStart(12, '0') + String(CharArray(14) { BASE62[random.nextInt(BASE62.length)] })
    }
}
