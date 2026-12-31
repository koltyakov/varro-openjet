package varro.host

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.intellij.openapi.diagnostic.logger
import varro.protocol.*
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Writes the permission rules of a session: the ones a mode installs, and the user's own that follow
 * them. V1 appends the rules of an update to the session's list, and V2 replaces the list.
 *
 * Port of the session rule methods of `sidebar-provider.ts`.
 */
class SessionRules(
    private val apiVersion: () -> Int = { 1 },
    /** Whether an event reported a running turn. */
    private val isBusy: (String) -> Boolean = { false },
    /** Binned chats and internal helper sessions. */
    private val isHidden: (String) -> Boolean = { false },
    /** Approvals that the server holds for a whole project. */
    private val serverApprovals: (String) -> List<JsonObject> = { emptyList() },
    private val notify: (message: String, warning: Boolean) -> Unit = { _, _ -> },
    private val nanoTime: () -> Long = System::nanoTime,
    private val pause: (Long) -> Unit = Thread::sleep,
    /** Like [request], but ends when its last argument reports a cancellation. V2 can wait for configured rules. */
    private val cancellable: ((String, String, JsonElement?, String?, () -> Boolean) -> JsonElement?)? = null,
    private val request: (String, String, JsonElement?, String?) -> JsonElement?,
) {
    val locks = SessionLocks()
    /** V1 sessions whose list still has removed rules that new subagents would inherit. */
    private val withRemovedRules = ConcurrentHashMap.newKeySet<String>()
    private val startingTurns = ConcurrentHashMap<String, List<Long>>()

    /** When a turn of the session last failed before it was reported. */
    private val failedStarts = ConcurrentHashMap<String, Long>()
    private val log = logger<SessionRules>()

    private class Loaded(val session: JsonObject) {
        val rules = SessionPermissionRules.read(session.get("permission"))
        val layers = SessionPermissionRules.split(session)
    }

    /**
     * Installs a mode and keeps the user's denials. [agentRules] are the selected agent's, for the default mode.
     * [approve] gets the session that the new rules are based on, right before they are sent. Returns null when it refuses.
     */
    fun installMode(id: String, mode: String, agentRules: List<PermissionRule>?, directory: String?,
        approve: (JsonObject) -> Boolean = { true }): JsonObject? = locks.write(id) {
        val loaded = load(id, directory)
        val rules = if (mode == "default") defaultModeRules(agentRules) else SessionPermissionRules.forMode(mode)
        val offset = if (isV1()) loaded.rules.size else 0
        val update = Json.obj(
            "metadata" to V1SessionRules.varroMetadata(loaded.session.obj("metadata"), "permissionMode" to mode,
                "permissionRulesStart" to boundary(id, offset + rules.size)),
            "permission" to (rules + denials(loaded.layers, directory)).toJson(),
        )
        if (approve(loaded.session)) patch(id, update, directory) else null
    }

    /** Records the mode of a session that was created with its rules. [beforePatch] runs only when that changes it. */
    fun recordMode(id: String, mode: String, directory: String?, beforePatch: () -> Unit = {}): JsonObject = locks.write(id) {
        val session = load(id, directory).session
        if (session.obj("metadata").obj("varro").str("permissionMode") == mode) session
        else {
            beforePatch()
            patch(id, Json.obj("metadata" to
                V1SessionRules.varroMetadata(session.obj("metadata"), "permissionMode" to mode)), directory)
        }
    }

    /** The user's own rules of a session. */
    fun own(id: String, directory: String?): List<PermissionRule> {
        // An unfinished replacement has no rules to show, and saving that view would remove them.
        settle(id, directory)
        return SessionPermissionRules.mergeLatest(Loaded(read(id, directory)).layers.own)
    }

    /** Replaces the user's own session rules and returns the ones now in force. */
    fun update(id: String, requested: List<PermissionRule>, agentRules: List<PermissionRule>?, directory: String?): List<PermissionRule> = locks.write(id) {
        val loaded = load(id, directory)
        val layers = loaded.layers
        val next = SessionPermissionRules.mergeLatest(requested)
        if (!isV1()) return@write save(id, loaded, loaded.rules.take(layers.start) + next, layers.start.takeIf { layers.exact }, next, directory)

        warnAboutOverriddenDenials(loaded.session, next.filter { rule -> layers.own.none(rule::isSame) })
        if (layers.exact && V1SessionRules.leavesInherited(layers.own, next)) {
            if (replaceV1(loaded.session, layers.mode, next, directory)) {
                withRemovedRules.remove(id)
                return@write next
            }
            withRemovedRules.add(id)
        }
        val own = SessionPermissionRules.mergeLatest(layers.own)
        val unchanged = own.indices.firstOrNull { own[it] != next.getOrNull(it) } ?: own.size
        val changes = next.drop(unchanged)
        if (own.drop(unchanged).any { rule -> changes.none(rule::hasScopeOf) }) {
            // V1 keeps every rule, so install the mode again to override the ones being removed.
            val mode = if (layers.mode != null && layers.mode != "default") SessionPermissionRules.forMode(layers.mode)
                else defaultModeRules(agentRules.takeIf { layers.mode == null })
            return@write save(id, loaded, mode + next, loaded.rules.size + mode.size, next, directory)
        }
        if (changes.isEmpty()) next else save(id, loaded, changes, layers.start.takeIf { layers.exact }, next, directory)
    }

    /** Without an exact boundary, recording a [start] would claim older agent rules as the user's own. */
    private fun save(id: String, loaded: Loaded, permission: List<PermissionRule>, start: Int?, next: List<PermissionRule>, directory: String?): List<PermissionRule> {
        val body = Json.obj("permission" to permission.toJson())
        if (start != null) body.add("metadata",
            V1SessionRules.varroMetadata(loaded.session.obj("metadata"), "permissionRulesStart" to boundary(id, start)))
        val updated = patch(id, body, directory)
        return if (updated.str("id") == id) SessionPermissionRules.mergeLatest(Loaded(updated).layers.own) else next
    }

    /** Adds a standing approval to the session and repeats the narrower denials it would override. */
    fun allow(id: String, permission: String, patterns: List<String>, directory: String?): List<PermissionRule> = locks.write(id) {
        val loaded = load(id, directory)
        val layers = loaded.layers
        val additions = NativePermissionRules.approvalRules(loaded.rules, layers.own, permission, patterns)
        val own = SessionPermissionRules.mergeLatest(layers.own + additions)
        if (additions.isNotEmpty()) patch(id, Json.obj("permission" to
            (if (isV1()) additions else loaded.rules.take(layers.start) + own).toJson()), directory)
        own
    }

    /**
     * V1 checks its server-wide approvals after all session rules, so one can override a denial in any
     * chat of the folder. Adds such an approval to the asking session instead and returns true. The
     * request then needs a single approval.
     */
    fun limitV1Approval(id: String, permission: String, patterns: List<String>, directory: String?): Boolean {
        if (!isV1()) return false
        val loaded = locks.write(id) { load(id, directory) }
        val listed = request("GET", "/session?roots=true&limit=1000000", null, directory).asArrayOrNull()
            ?: error("Cannot check the deny rules of other sessions")
        fun overrides(denials: List<PermissionRule>) = NativePermissionRules.overridesDenial(denials, permission, patterns)
        val source = if (overrides(denials(loaded.layers, directory))) "this session" else {
            val other = listed.mapNotNull { it.asObjectOrNull() }.firstOrNull { session ->
                // Nobody can open a binned chat to run it or to change its rules.
                if (session.str("id")?.let(isHidden) != false) return@firstOrNull false
                val layers = SessionPermissionRules.split(session)
                layers.exact && overrides(NativePermissionRules.denials(layers.own))
            } ?: return false
            "the session \"${other.str("title") ?: other.str("id")}\""
        }
        allow(id, permission, patterns, directory)
        notify("Allowed in this session. Other sessions still ask, because a deny rule in $source covers part of this approval and OpenCode v1 would ignore it.", false)
        return true
    }

    /**
     * Waits until the V1 rules of a session are complete. Also finishes a rule removal that had to wait
     * for a running turn, because new subagents inherit it. Throws when no message may be sent.
     */
    fun settle(id: String, directory: String?) {
        if (isV1()) locks.write(id) { settleLocked(id, directory, null) }
    }

    private fun settleLocked(id: String, directory: String?, send: SessionSend?): V1SessionRules.Settled {
        val session = load(id, directory).session
        return v1(session, directory).settle(session, isBusy(id) || isTurnStarting(id), id in withRemovedRules, send)
            .also { if (it == V1SessionRules.Settled.REPLACED) withRemovedRules.remove(id) }
    }

    /**
     * Settles the rules before a message. On V1 it also removes agent rules from a change to Default, or they
     * would apply to any other agent, and keeps the list in place until the turn of the message is reported.
     * On V2, saving the Auto rules again makes the adapter add the denials that are configured now.
     *
     * Returns true if the message waited for another turn. It then needs a new ID: V1 before 1.18.15 does
     * not answer a message whose ID is older than the last reply. Throws when no message may be sent.
     */
    fun prepareTurn(id: String, directory: String?, send: SessionSend = SessionSend()): Boolean {
        send.checkCancelled()
        if (apiVersion() == 2) {
            locks.write(id) {
                send.checkCancelled()
                val loaded = load(id, directory)
                if (loaded.layers.mode == "auto") {
                    val body = Json.obj("permission" to loaded.rules.toJson())
                    if (cancellable == null) patch(id, body, directory)
                    else cancellable.invoke("PATCH", "/session/$id", body, directory, send.isCancelled)
                }
            }
            return false
        }
        if (!isV1()) return false
        val started = nanoTime()
        var wasHeld = false
        while (true) {
            val settled = locks.write(id) {
                send.checkCancelled()
                settleLocked(id, directory, send).also {
                    if (it != V1SessionRules.Settled.BLOCKED && !(wasHeld && send.returnsHeld) && send.body.bool("noReply") != true)
                        nanoTime().let { at -> send.startedAt = at; startingTurns.merge(id, listOf(at)) { waiting, new -> waiting + new } }
                }
            }
            if (settled != V1SessionRules.Settled.BLOCKED) return wasHeld
            check(nanoTime() - started < V1_WAIT_NANOS) {
                "This chat still has permission rules of another agent, and Varro cannot remove them now. If a response is running, wait for it to finish or stop it. Then send again."
            }
            // Outside the lock, so the running turn can still get its approvals.
            pause(V1_RETRY_MS)
            wasHeld = true
        }
    }

    /** The message of [prepareTurn] did not reach OpenCode, so no turn will be reported for it. */
    fun turnNotSent(id: String, send: SessionSend) { send.startedAt?.let { at -> startingTurns.computeIfPresent(id) { _, turns -> (turns - at).ifEmpty { null } } } }

    /** An event reported a turn of the session, so [isBusy] knows about it from here on. */
    fun turnReported(id: String) { startingTurns.remove(id) }

    /**
     * V1 reports only errors, and no status, for a turn that fails before it starts. They do not name the turn, so
     * the hold stays until it expires when the error can belong to another one: an abort can be about the turn
     * before, and any of several prepared turns can have failed.
     */
    fun turnFailed(id: String, error: JsonObject?) {
        if (error.str("name") == "MessageAbortedError") return
        val now = nanoTime()
        // V1 can send the reason first and then a general error, whose message is a stack trace.
        val isRepeated = "\n    at " in error.obj("data").str("message").orEmpty() &&
            failedStarts[id]?.let { now - it < REPEATED_ERROR_NANOS } == true
        if (isRepeated) return
        startingTurns.computeIfPresent(id) { _, turns ->
            val waiting = turns.filter { now - it < TURN_REPORT_NANOS }
            if (waiting.size == 1) { failedStarts[id] = now; null } else waiting.ifEmpty { null }
        }
    }

    fun forget(id: String) {
        startingTurns.remove(id)
        failedStarts.remove(id)
        withRemovedRules.remove(id)
    }

    /** V1 can take seconds to report the turn of a message that it already accepted. */
    private fun isTurnStarting(id: String): Boolean {
        val now = nanoTime()
        return startingTurns.computeIfPresent(id) { _, turns -> turns.filter { now - it < TURN_REPORT_NANOS }.ifEmpty { null } } != null
    }

    private fun isV1() = apiVersion() == 1
    private fun boundary(id: String, index: Int) = Json.obj("sessionID" to id, "index" to index)

    private fun read(id: String, directory: String?): JsonObject {
        require(id.matches(Regex("[A-Za-z0-9_-]+"))) { "Invalid session id" }
        return request("GET", "/session/$id", null, directory).asObjectOrNull()?.takeIf { it.str("id") == id }
            ?: error("404 Session not found")
    }

    /** A rule change must not start from the empty list that an interrupted V1 replacement leaves. */
    private fun load(id: String, directory: String?): Loaded {
        val session = read(id, directory)
        return Loaded(if (isV1()) v1(session, directory).finish(session) else session)
    }

    private fun patch(id: String, body: JsonObject, directory: String?): JsonObject =
        request("PATCH", "/session/$id", body, directory).asObjectOrNull() ?: error("Could not save the session's permission rules")

    /** V1 keeps the state of running turns under the session's own directory. */
    private fun v1(session: JsonObject, directory: String?): V1SessionRules {
        val owner = session.text("directory") ?: directory
        return V1SessionRules({ method, path, body -> request(method, path, body, owner) }) {
            notify("Varro stopped a turn that started while the rules of its session were being replaced. Send the message again.", true)
        }
    }

    private fun replaceV1(session: JsonObject, mode: String?, own: List<PermissionRule>, directory: String?): Boolean {
        val id = session.str("id")!!
        return !isBusy(id) && !isTurnStarting(id) && v1(session, directory).replace(session, mode, own)
    }

    /**
     * V1 cannot remove the rules of an earlier mode, so the agent's own rules have to follow them. V2
     * applies those rules itself once the session list is empty.
     */
    private fun defaultModeRules(agentRules: List<PermissionRule>?): List<PermissionRule> =
        if (!isV1() && agentRules != null) emptyList()
        // An empty V1 update changes nothing and would leave the earlier mode in force.
        else agentRules?.takeIf { it.isNotEmpty() } ?: SessionPermissionRules.FALLBACK

    private fun denials(layers: SessionPermissionRules.Layers, directory: String?): List<PermissionRule> {
        if (layers.exact) return NativePermissionRules.denials(layers.own)
        val agents = try {
            request("GET", "/agent", null, directory).asArrayOrNull()
                ?.map { SessionPermissionRules.read(it.asObjectOrNull()?.get("permission")) }.orEmpty()
        } catch (failure: Exception) {
            // Every denial is then kept: too strict is visible and can be undone, a lost one is not.
            log.warn("Could not separate agent rules from session rules: ${failure.message}")
            emptyList()
        }
        return NativePermissionRules.denials(NativePermissionRules.withoutAgentRules(layers.own, agents))
    }

    /** An approval that V1 already holds for the whole server cannot be removed or overridden. */
    private fun warnAboutOverriddenDenials(session: JsonObject, denials: List<PermissionRule>) {
        val approval = serverApprovals(session.str("projectID") ?: return).firstOrNull {
            NativePermissionRules.overridesDenial(denials, it.str("permission") ?: return@firstOrNull false,
                listOf(it.str("pattern") ?: return@firstOrNull false))
        } ?: return
        notify("The approval \"${approval.str("permission")} ${approval.str("pattern")}\" overrides the new deny rule until the OpenCode server restarts.", true)
    }

    private companion object {
        val TURN_REPORT_NANOS: Long = TimeUnit.SECONDS.toNanos(30)
        /** V1 sends the errors of one failed start together. */
        private const val REPEATED_ERROR_NANOS = 2_000_000_000L
        /** How long a message waits for a running turn. The view gives up on a request after 35 s. */
        val V1_WAIT_NANOS: Long = TimeUnit.SECONDS.toNanos(10)
        const val V1_RETRY_MS = 500L
    }
}
