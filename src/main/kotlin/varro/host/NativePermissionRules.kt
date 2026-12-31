package varro.host

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import varro.protocol.*

internal data class NativePermissionRule(val action: String, val resource: String, val effect: String) {
    fun toJson() = Json.obj("action" to action, "resource" to resource, "effect" to effect)
}

/** Native last-match semantics. Unknown rules cannot preserve an earlier grant. */
internal object NativePermissionRules {
    fun parse(value: JsonElement?): NativePermissionRule? {
        val rule = value.asObjectOrNull()
        return NativePermissionRule(rule.str("action") ?: return null, rule.str("resource") ?: return null,
            rule.str("effect")?.takeIf { it in setOf("allow", "ask", "deny") } ?: return null)
    }
    private val windows = System.getProperty("os.name").lowercase().contains("windows")
    private fun normalize(value: String) = value.replace('\\', '/').let { if (windows) it.lowercase() else it }
    private fun matches(value: String, pattern: String): Boolean {
        val normalized = normalize(pattern)
        val optionalArguments = normalized.endsWith(" *")
        val source = (if (optionalArguments) normalized.dropLast(2) else normalized).map {
            when (it) { '*' -> ".*"; '?' -> "."; else -> Regex.escape(it.toString()) }
        }.joinToString("") + if (optionalArguments) "( .*)?" else ""
        return Regex("^$source$", RegexOption.DOT_MATCHES_ALL).matches(normalize(value))
    }

    fun resolve(rules: JsonArray, action: String, resource: String): String? {
        var last: NativePermissionRule? = null
        var matchedAllow = false
        for (value in rules) {
            val rule = parse(value) ?: return null
            if (matches(action, rule.action) && matches(resource, rule.resource)) {
                last = rule
                if (rule.effect == "allow") matchedAllow = true
            }
        }
        val rule = last ?: return null
        // Ask-by-default leaves the decision to Auto. An exception to a grant is manual.
        if (rule.effect == "ask" && !matchedAllow) return null
        if (rule.effect == "allow") {
            if (rule.action.none(Char::isLetterOrDigit)) return null
            if (action == "shell" && rule.resource.all { it.isWhitespace() || it in "*?" }) return null
        }
        return rule.effect
    }

    /** The server already merged configured and agent rules. Every resource must be granted. */
    fun resolveAgent(rules: JsonArray, action: String, resources: List<String>): String? {
        val parsed = rules.map { parse(it) ?: return null }
        var effect = "allow"
        for (resource in resources) {
            when (parsed.lastOrNull { matches(action, it.action) && matches(resource, it.resource) }?.effect) {
                "deny" -> return "deny"
                "allow" -> Unit
                else -> effect = "ask"
            }
        }
        return effect
    }

    fun covers(existing: String, proposed: String): Boolean {
        val left = normalize(existing)
        val right = normalize(proposed)
        if (left == right || left == "*") return true
        if (right.none { it == '*' || it == '?' }) return matches(right, left)
        if (!left.endsWith('*') || left.dropLast(1).any { it == '*' || it == '?' }) return false
        return right.startsWith(left.dropLast(1))
    }

    fun mayOverlap(left: String, right: String): Boolean {
        val a = normalize(left)
        val b = normalize(right)
        if (a.none { it == '*' || it == '?' }) return matches(a, b)
        if (b.none { it == '*' || it == '?' }) return matches(b, a)
        val prefixA = a.takeWhile { it != '*' && it != '?' }
        val prefixB = b.takeWhile { it != '*' && it != '?' }
        return prefixA.startsWith(prefixB) || prefixB.startsWith(prefixA)
    }

    fun appendAllows(existing: JsonArray, action: String, patterns: List<String>): JsonArray {
        val result = existing.deepCopy()
        for (resource in patterns.distinct()) {
            val covered = result.withIndex().any { (index, value) ->
                val rule = parse(value)
                rule?.effect == "allow" && matches(action, rule.action) && covers(rule.resource, resource) &&
                    result.drop(index + 1).all { later ->
                        parse(later)?.let {
                            it.effect == "allow" || !matches(action, it.action) || !mayOverlap(resource, it.resource)
                        } == true
                    }
            }
            if (!covered) result.add(Json.obj("action" to action, "resource" to resource, "effect" to "allow"))
        }
        return result
    }

    /**
     * Patterns that a session approval still has to add. An earlier approval counts until a later `ask`
     * can override it, for example after a mode change. A later denial is an exception to keep, so it
     * does not cause another allowance.
     */
    fun missingAllowPatterns(rules: List<PermissionRule>, permission: String, patterns: List<String>): List<String> =
        patterns.filter { pattern ->
            val approved = rules.indexOfLast { it == PermissionRule(permission, pattern, "allow") }
            approved < 0 || rules.drop(approved + 1).any {
                it.action == "ask" && matches(permission, it.permission) && mayOverlap(pattern, it.pattern)
            }
        }

    private fun covers(rule: PermissionRule, other: PermissionRule) =
        covers(rule.permission, other.permission) && covers(rule.pattern, other.pattern)

    private fun mayOverlap(left: PermissionRule, right: PermissionRule) =
        mayOverlap(left.permission, right.permission) && mayOverlap(left.pattern, right.pattern)

    /** The selected denials, with each later rule that can change their result, in order. */
    private fun withLaterExceptions(rules: List<PermissionRule>, selectDenial: (PermissionRule, Int) -> Boolean): List<PermissionRule> {
        val kept = mutableListOf<PermissionRule>()
        rules.forEachIndexed { index, rule ->
            if ((rule.action == "deny" && selectDenial(rule, index)) || kept.any { mayOverlap(it, rule) }) kept.add(rule)
        }
        return kept
    }

    /**
     * The user's session denials that stay in force when a mode change resets the other rules. A denial
     * that a later rule fully replaces is no longer in force.
     */
    fun denials(own: List<PermissionRule>): List<PermissionRule> {
        val rules = SessionPermissionRules.mergeLatest(own)
        return withLaterExceptions(rules) { denial, index ->
            rules.drop(index + 1).none { it.action != "deny" && covers(it, denial) }
        }
    }

    /** Whether an approval that OpenCode checks after the session rules would override a denial. */
    fun overridesDenial(denials: List<PermissionRule>, permission: String, patterns: List<String>): Boolean =
        denials.any { rule -> rule.action == "deny" && patterns.any { mayOverlap(rule, PermissionRule(permission, it, "allow")) } }

    /** Where the last complete copy of an agent's rules ends in a list, or 0. */
    fun agentRulesEnd(rules: List<PermissionRule>, agents: List<List<PermissionRule>>): Int {
        var end = 0
        for (agent in agents) {
            if (agent.isEmpty()) continue
            val start = (rules.size - agent.size downTo 0).firstOrNull { offset ->
                agent.indices.all { agent[it].isSame(rules[offset + it]) }
            } ?: continue
            end = maxOf(end, start + agent.size)
        }
        return end
    }

    /**
     * The user's rules in a list that also has agent rules without a recorded end, as older Varro
     * versions left it. When no agent matches exactly, its rules changed since. Rules that an agent
     * still has are then not the user's.
     */
    fun withoutAgentRules(rules: List<PermissionRule>, agents: List<List<PermissionRule>>): List<PermissionRule> {
        val end = agentRulesEnd(rules, agents)
        if (end > 0) return rules.drop(end)
        val known = agents.flatten()
        return rules.filter { rule -> known.none(rule::isSame) }
    }

    /**
     * Rules to add for a session approval. OpenCode uses the last match, so the user's narrower denials
     * have to follow the approval again.
     */
    fun approvalRules(session: List<PermissionRule>, own: List<PermissionRule>, permission: String, patterns: List<String>): List<PermissionRule> {
        val added = mutableListOf<PermissionRule>()
        for (pattern in missingAllowPatterns(session, permission, patterns)) {
            val approval = PermissionRule(permission, pattern, "allow")
            val current = own + added
            val replaced = current.indexOfLast { it.action != "deny" && covers(it, approval) }
            // OpenCode asked, so a denial of the whole approved scope was not in force.
            val exceptions = withLaterExceptions(current.drop(replaced + 1)) { denial, _ ->
                mayOverlap(denial, approval) && !covers(denial, approval)
            }
            added.add(approval)
            exceptions.mapTo(added) { if (it.action == "ask" && covers(approval, it)) it.copy(action = "allow") else it }
        }
        return SessionPermissionRules.mergeLatest(added)
    }
}
