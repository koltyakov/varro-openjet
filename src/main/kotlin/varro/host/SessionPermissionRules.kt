package varro.host

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import varro.protocol.*

/** One rule of a session, project or agent, in the client's permission names. */
data class PermissionRule(val permission: String, val pattern: String, val action: String) {
    fun toJson(): JsonObject = Json.obj("permission" to permission, "pattern" to pattern, "action" to action)

    /** OpenCode V2 stores `bash` as `shell`, so a rule sent as either name is read back as `bash`. */
    fun isSame(other: PermissionRule): Boolean {
        fun name(rule: PermissionRule) = if (rule.permission == "shell") "bash" else rule.permission
        return name(this) == name(other) && pattern == other.pattern && action == other.action
    }

    fun hasScopeOf(other: PermissionRule?) = other != null && permission == other.permission && pattern == other.pattern
}

internal fun List<PermissionRule>.toJson(): JsonArray = Json.array(map(PermissionRule::toJson))

/** Which of a session's rules Varro installed for a mode, and which are the user's. Port of `permission-rules.ts`. */
internal object SessionPermissionRules {
    val MODES = setOf("default", "auto", "full")
    private val KNOWN = listOf("read", "edit", "glob", "grep", "list", "bash", "shell", "task",
        "external_directory", "todowrite", "question", "webfetch", "websearch", "codesearch", "lsp", "doom_loop", "skill")
    private val DIRECT = setOf("read", "glob", "grep", "list", "codesearch", "lsp", "task", "todowrite", "question")
    private fun all(name: String, action: String) = PermissionRule(name, "*", action)

    /** Asks for everything. V1 needs it when the selected agent's own rules are unknown. */
    val FALLBACK = listOf(all("*", "ask"), all("todowrite", "allow"), all("question", "allow"))
    // OpenCode uses the last matching rule, so the final catch-all overrides earlier agent restrictions.
    private val FULL = KNOWN.map { all(it, "allow") } + all("*", "allow")
    // Specific safe allowances must follow this catch-all under last-match semantics.
    private val AUTO = listOf(all("*", "ask")) + KNOWN.map { all(it, if (it in DIRECT) "allow" else "ask") }

    /** The rules a mode installs. `default` has none, because the agent's own rules apply. */
    fun forMode(mode: String?): List<PermissionRule> = when (mode) {
        "full" -> FULL
        "auto" -> AUTO
        else -> emptyList()
    }

    /** The valid permission rules in a server response. */
    fun read(value: JsonElement?): List<PermissionRule> = value.asArrayOrNull()?.mapNotNull {
        val rule = it.asObjectOrNull()
        PermissionRule(rule.str("permission") ?: return@mapNotNull null, rule.str("pattern") ?: return@mapNotNull null,
            rule.str("action")?.takeIf { action -> action in ACTIONS } ?: return@mapNotNull null)
    }.orEmpty()

    /** Keeps the last rule for each permission and pattern. The others can never apply. */
    fun mergeLatest(rules: List<PermissionRule>): List<PermissionRule> {
        val latest = LinkedHashMap<Pair<String, String>, PermissionRule>()
        for (rule in rules) {
            val key = rule.permission to rule.pattern
            latest.remove(key)
            latest[key] = rule
        }
        return latest.values.toList()
    }

    /**
     * @property start Index of the first rule that Varro did not install.
     * @property mode The mode whose rules end at [start]. `default` is the ask-everything fallback. Null when
     *   Varro installed nothing, or installed the selected agent's rules on V1.
     * @property own Approvals and rules that the user added, in evaluation order.
     * @property exact False when [own] can include agent rules that an older Varro version installed.
     */
    data class Layers(val start: Int, val mode: String?, val own: List<PermissionRule>, val exact: Boolean)

    /**
     * Separates the rules that Varro installed for a mode from the user's own session rules, which
     * always follow them. Mode rules are recognized by content. Agent rules are not, so Varro records
     * where they end in the session metadata.
     */
    fun split(session: JsonObject?): Layers {
        val rules = read(session?.get("permission"))
        val varro = session.obj("metadata").obj("varro")
        val boundary = varro.obj("permissionRulesStart")
        // V1 copies the metadata of a session into its forks, but not the rules.
        val recorded = boundary.num("index")?.takeIf {
            boundary.str("sessionID") != null && boundary.str("sessionID") == session.str("id") &&
                it >= 0 && it <= rules.size && it == Math.floor(it)
        }?.toInt()

        var installedMode: String? = null
        var installedEnd = 0
        for ((mode, expected) in listOf("auto" to AUTO, "full" to FULL, "default" to FALLBACK)) {
            // A send can install mode rules without a record. The fallback is always recorded, so a later
            // match is a set of short rules that the user added.
            val last = if (mode == "default") recorded ?: rules.size else rules.size
            for (end in last downTo maxOf(expected.size, installedEnd)) {
                val offset = end - expected.size
                if (!expected.indices.all { rules[offset + it].isSame(expected[it]) }) continue
                installedMode = mode
                installedEnd = end
                break
            }
        }

        val start = maxOf(installedEnd, recorded ?: 0)
        val own = rules.drop(start)
        val mode = installedMode.takeIf { installedEnd == start }
        return Layers(start, mode, own, exact = recorded != null ||
            (mode != null && mode == varro.str("permissionMode")) ||
            // Every agent's rules contain a catch-all. A user can add one too.
            own.none { it.permission == "*" && it.pattern == "*" })
    }

    private val ACTIONS = setOf("allow", "ask", "deny")
}
