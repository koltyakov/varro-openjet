package varro.host

import com.google.gson.JsonObject
import varro.protocol.Json
import varro.protocol.arr
import varro.protocol.asObjectOrNull
import varro.protocol.bool
import varro.protocol.num
import varro.protocol.str

/**
 * Lets one view show connection trouble for all of them. While the tool window can display notices it
 * covers every view, so editor chats beside it do not repeat the same notice.
 *
 * Port of `shared/connection-notices.ts` and `postConnectionNotices` of `sidebar-provider.ts`.
 */
internal class ConnectionNotices<View : Any> {
    data class SlowRequest(val method: String, val path: String, val startedAt: Double)
    data class Report(val canShow: Boolean, val reconnecting: Boolean, val slowRequests: List<SlowRequest>)
    data class OnScreen<View>(val view: View, val sidebar: Boolean)

    private val reports = HashMap<View, Report>()
    private val posted = HashMap<View, JsonObject>()
    /** Notices the user closed, until the trouble behind them ends in every view. */
    private val dismissed = LinkedHashSet<String>()

    @Synchronized fun report(view: View, payload: JsonObject?): Boolean {
        reports[view] = parse(payload) ?: return false
        return true
    }

    @Synchronized fun dismiss(kind: String?): Boolean = kind in KINDS && dismissed.add(kind!!)

    /** The document is gone, and with it the requests it was waiting on. */
    @Synchronized fun documentGone(view: View) {
        reports.remove(view)
        posted.remove(view)
    }

    /** Sends each ready view on screen its notices, skipping those that already have them. */
    @Synchronized fun publish(onScreen: List<OnScreen<View>>, post: (View, JsonObject) -> Unit) {
        if (reports.values.none { it.reconnecting }) dismissed.remove("reconnecting")
        if (reports.values.none { it.slowRequests.isNotEmpty() }) dismissed.remove("slow")
        val shownInSidebar = onScreen.any { it.sidebar && reports[it.view]?.canShow == true }
        val reconnecting = onScreen.any { reports[it.view]?.reconnecting == true }
        val editorRequests = compact(onScreen.filterNot { it.sidebar }.flatMap { reports[it.view]?.slowRequests.orEmpty() })
        for ((view, sidebar) in onScreen) {
            val payload = Json.obj(
                "shownInSidebar" to shownInSidebar,
                "reconnecting" to reconnecting,
                "slowRequests" to Json.array(if (sidebar) editorRequests.map {
                    Json.obj("method" to it.method, "path" to it.path, "startedAt" to it.startedAt)
                } else emptyList()),
                "dismissed" to Json.array(dismissed),
            )
            if (posted[view] == payload) continue
            posted[view] = payload
            post(view, payload)
        }
    }

    companion object {
        const val MAX_REQUESTS = 100
        private val KINDS = setOf("slow", "reconnecting")

        /** Keeps the longest wait for each distinct request, longest first, within the shared limit. */
        fun compact(requests: List<SlowRequest>): List<SlowRequest> =
            requests.sortedBy { it.startedAt }.distinctBy { it.method to it.path }.take(MAX_REQUESTS)

        fun parse(payload: JsonObject?): Report? {
            val requests = payload.arr("slowRequests")?.takeIf { it.size() <= MAX_REQUESTS } ?: return null
            return Report(
                canShow = payload.bool("canShow") ?: return null,
                reconnecting = payload.bool("reconnecting") ?: return null,
                slowRequests = requests.map { item ->
                    val request = item.asObjectOrNull()
                    SlowRequest(
                        request.str("method")?.takeIf { it.length <= 16 } ?: return null,
                        request.str("path")?.takeIf { it.length <= 4_096 } ?: return null,
                        request.num("startedAt")?.takeIf { it.isFinite() } ?: return null,
                    )
                },
            )
        }
    }
}
