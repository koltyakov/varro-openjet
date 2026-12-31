package varro.server

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import varro.host.NativePermissionRule
import varro.host.NativePermissionRules
import varro.host.SessionPermissionRules
import varro.host.toJson
import varro.protocol.*

/**
 * Auto approve starts its session rules with `* -> ask`. OpenCode applies session rules after the
 * agent's, so that rule also lifts every configured denial: denied tools and skills are offered
 * again, and directly allowed actions run. Denials that hold for every agent therefore follow the
 * Auto rules on the server.
 *
 * Only the V2 adapter knows about them. It adds them when it writes the Auto rules and removes them
 * when it reads a session, so they never count as the user's own session rules. A leading marker
 * tells how many rules belong to the block. The Auto catch-all directly after it replaces it.
 *
 * Port of `auto-permission-rules.ts`.
 */
internal object AutoPermissionRules {
    data class AgentRules(val id: String, val rules: List<NativePermissionRule>)

    private val MARKER = Regex("varro_auto_v1_(\\d{1,9})")
    /** The OpenCode plugin that adds the configured rules to the agents. */
    private const val CONFIG_PLUGIN = "opencode.config.agent"
    private val HOME_FOLDER = Regex("""^(?:~|[$]HOME)([\\/].*)?$""", RegexOption.DOT_MATCHES_ALL)
    private val ROOTED = Regex("^(?:[\\\\/~]|\\w+:)")
    private val AUTO = native(SessionPermissionRules.forMode("auto").toJson())
    /** Actions that Auto approve lets OpenCode run without asking. */
    private val DIRECT = AUTO.filter { it.effect == "allow" }.map { it.action }.distinct()
    /** Varro answers these at once without a review, so asking for them cannot enforce anything. */
    private val UNREVIEWED = setOf("todowrite", "question")
    private val MANAGED_ASK = native(Json.array(AskAgentConfig.definition().obj("permission")!!.entrySet().map { (name, action) ->
        Json.obj("permission" to name, "pattern" to "*", "action" to action)
    }))
    private val BUILT_IN_AGENTS = setOf("build", "plan", "general", "explore", "title", "summary", "compaction")
    private val PATH_ACTIONS = listOf("read", "edit", "external_directory")

    fun native(rules: JsonElement?): List<NativePermissionRule> =
        OpenCodeV2Projection.rules(rules).asJsonArray.mapNotNull(NativePermissionRules::parse)
    fun toJson(rules: List<NativePermissionRule>): JsonArray = Json.array(rules.map(NativePermissionRule::toJson))

    private fun same(left: NativePermissionRule, right: NativePermissionRule) =
        OpenCodeV2Projection.nativeAction(left.action) == OpenCodeV2Projection.nativeAction(right.action) &&
            left.resource == right.resource && left.effect == right.effect

    private fun startsWith(rules: List<NativePermissionRule>, start: Int, expected: List<NativePermissionRule>) =
        start >= 0 && start + expected.size <= rules.size && expected.indices.all { same(rules[start + it], expected[it]) }

    private fun findLast(rules: List<NativePermissionRule>, expected: List<NativePermissionRule>): Int =
        (rules.size - expected.size downTo 0).firstOrNull { startsWith(rules, it, expected) } ?: -1

    /** Whether the server already stores exactly these rules. */
    fun isStored(rules: List<NativePermissionRule>, stored: JsonArray?): Boolean {
        val current = stored?.map { NativePermissionRules.parse(it) ?: return false } ?: return false
        return rules.size == current.size && startsWith(current, 0, rules)
    }

    private fun covers(rule: NativePermissionRule, other: NativePermissionRule) =
        NativePermissionRules.covers(rule.action, other.action) && NativePermissionRules.covers(rule.resource, other.resource)

    /** Errs towards an overlap: OpenCode can ignore case and match a path in more than one form. */
    private fun mayOverlap(left: NativePermissionRule, right: NativePermissionRule): Boolean {
        fun overlap(a: String, b: String) = NativePermissionRules.mayOverlap(a.lowercase(), b.lowercase())
        if (!overlap(left.action, right.action)) return false
        if (overlap(left.resource, right.resource)) return true
        return ROOTED.containsMatchIn(left.resource) != ROOTED.containsMatchIn(right.resource) &&
            PATH_ACTIONS.any { overlap(it, left.action) && overlap(it, right.action) }
    }

    /** Varro's own Ask agent allows all skills and reads. That is not a user's exception to a denial. */
    private fun withoutManagedAsk(rules: List<NativePermissionRule>): List<NativePermissionRule> {
        // OpenCode's own plugins can add rules after them.
        val start = findLast(rules, MANAGED_ASK)
        return if (start < 0) rules else rules.take(start) + rules.drop(start + MANAGED_ASK.size)
    }

    fun agents(agents: List<JsonObject>): List<AgentRules> = agents.map { agent ->
        val id = agent.str("id")
        val rules = agent.arr("permissions")
        require(id != null && rules != null) { "OpenCode returned an invalid agent" }
        AgentRules(id, rules.map { requireNotNull(NativePermissionRules.parse(it)) { "OpenCode returned an invalid rule for the $id agent" } })
    }

    /** OpenCode replaces a leading home folder, so only the rest of such a rule can be compared. */
    private fun isApplied(rule: NativePermissionRule, applied: NativePermissionRule) =
        same(if (HOME_FOLDER.containsMatchIn(rule.resource)) rule.copy(resource = applied.resource) else rule, applied)

    /**
     * Whether OpenCode has added the configured rules to its agents. It lists agents without them while
     * it loads a folder, and again while it reloads plugins.
     *
     * The plugin list stays empty during the first load. A reload keeps the old list, so the rules
     * themselves have to be compared too.
     */
    fun hasConfigured(agents: List<AgentRules>, plugins: List<JsonElement>, config: List<JsonElement>): Boolean {
        if (agents.isEmpty() || plugins.isEmpty()) return false
        // A user can turn this plugin off. Default has no configured rules then either.
        if (plugins.none { it.asObjectOrNull().str("id") == CONFIG_PLUGIN && it.asObjectOrNull().obj("state").str("status") == "active" }) return true

        val shared = mutableListOf<NativePermissionRule>()
        val own = mutableMapOf<String, List<NativePermissionRule>>()
        for (entry in config) {
            val info = entry.asObjectOrNull().obj("info")
            shared += configRules(info)
            info.obj("agents")?.entrySet()?.forEach { (id, value) ->
                val agent = value.asObjectOrNull()
                // Some versions drop the earlier rules of an agent that a later file enables again.
                own[id] = if (agent.bool("disabled") == true) emptyList() else own[id].orEmpty() + configRules(agent)
            }
        }
        return agents.all { (id, rules) -> (shared + own[id].orEmpty()).all { rule -> rules.any { isApplied(rule, it) } } }
    }

    private fun configRules(source: JsonObject?) = source.arr("permissions")?.mapNotNull(NativePermissionRules::parse).orEmpty()

    /**
     * The rules that keep denials in force after the Auto rules.
     *
     * Child sessions copy the rules of their parent and can run another agent. A denial is therefore
     * only kept when every agent has it and no agent makes an exception of its own. Exceptions that all
     * agents share, such as later config rules, follow the denial and still need a review.
     */
    fun carried(agents: List<AgentRules>): List<NativePermissionRule> {
        val effective = agents.map { it.copy(rules = withoutManagedAsk(it.rules)) }
        val reference = effective.firstOrNull()?.rules.orEmpty()
        val kept = sortedSetOf<Int>()
        fun lastIndex(rules: List<NativePermissionRule>, rule: NativePermissionRule) = rules.indexOfLast { same(it, rule) }
        reference.forEachIndexed { index, denial ->
            if (denial.effect != "deny" || lastIndex(reference, denial) != index) return@forEachIndexed
            val exceptions = effective.map { (_, rules) ->
                val position = lastIndex(rules, denial)
                if (position < 0) return@forEachIndexed
                rules.drop(position + 1).filter { it.effect != "deny" && mayOverlap(it, denial) }
            }
            val inForce = exceptions.all { own -> own.all { rule ->
                !covers(rule, denial) && exceptions.all { other -> other.any { same(it, rule) } }
            } }
            if (!inForce) return@forEachIndexed
            kept += index
            exceptions.first().mapTo(kept) { lastIndex(reference, it) }
        }
        val carried = kept.map(reference::get)
        val disputed = disputed(effective, carried)
        // The disputed ones come before the denials, which these must not lift.
        return disputed + carried.map { rule ->
            val direct = rule.action in DIRECT && disputed.none { it.action == rule.action }
            if (rule.effect == "allow" && !direct) rule.copy(effect = "ask") else rule
        }
    }

    /**
     * Directly allowed actions that only some agents deny. Asking lets the reviewer check the rules of
     * the agent that made the request. The standard limits of built-in agents do not count, or every
     * subagent launch would have to wait for a review.
     */
    private fun disputed(agents: List<AgentRules>, carried: List<NativePermissionRule>): List<NativePermissionRule> {
        val disputed = mutableListOf<NativePermissionRule>()
        for ((id, rules) in agents) rules.forEachIndexed { index, denial ->
            if (denial.effect != "deny" || carried.any { same(it, denial) }) return@forEachIndexed
            if (id in BUILT_IN_AGENTS && denial.resource == "*" && denial.action in setOf("*", "subagent")) return@forEachIndexed
            for (action in DIRECT) {
                if (action in UNREVIEWED || !NativePermissionRules.covers(denial.action, action)) continue
                val ask = NativePermissionRule(action, denial.resource, "ask")
                val lifted = rules.drop(index + 1).any { it.effect != "deny" && covers(it, ask) }
                if (!lifted && disputed.none { same(it, ask) }) disputed += ask
            }
        }
        return disputed
    }

    /** Where the last complete set of Auto rules starts, or -1. */
    fun findAuto(rules: List<NativePermissionRule>): Int = findLast(rules, AUTO)

    fun add(rules: List<NativePermissionRule>, carried: List<NativePermissionRule>): List<NativePermissionRule> {
        val start = findAuto(rules)
        if (start < 0 || carried.isEmpty()) return rules
        val end = start + AUTO.size
        return rules.take(start) + NativePermissionRule("varro_auto_v1_${carried.size}", "*", "ask") +
            rules.subList(start, end) + carried + rules.drop(end)
    }

    /** The stored session rules without the marker and the rules that it counts. */
    fun remove(stored: JsonArray): JsonArray {
        val result = stored.toMutableList()
        for (index in result.indices.reversed()) {
            val count = MARKER.matchEntire(result.getOrNull(index).asObjectOrNull().str("action").orEmpty())?.groupValues?.get(1)?.toInt() ?: 0
            val start = index + 1 + AUTO.size
            if (count == 0 || start + count > result.size) continue
            val block = result.subList(index + 1, start + count).map(NativePermissionRules::parse)
            if (null in block || !startsWith(block.filterNotNull(), 0, AUTO)) continue
            // Varro never carries another allowance, so these rules would be someone else's.
            if (block.drop(AUTO.size).any { it!!.effect == "allow" && it.action !in DIRECT }) continue
            repeat(count) { result.removeAt(start) }
            result.removeAt(index)
        }
        return Json.array(result)
    }
}
