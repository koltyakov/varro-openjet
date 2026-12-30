package varro.host

import com.google.gson.JsonObject
import varro.protocol.*
import java.util.concurrent.atomic.AtomicBoolean

/** Answers the polls of the screen that waits for running chats, and restarts OpenCode once none are left. */
internal class RestartCheck(
    private val isAttachOnly: () -> Boolean,
    private val readBlockers: () -> JsonObject,
    /** Never forced. Returns false when no restart started and no chat blocks one. */
    private val restart: () -> Boolean,
    private val showBlockers: (JsonObject) -> Unit,
    private val closeScreen: () -> Unit,
) {
    private val checking = AtomicBoolean()

    /** Every open view polls. A poll that arrives during another one is dropped. */
    fun check(checkId: Int) {
        if (!checking.compareAndSet(false, true)) return
        try {
            val blockers = if (isAttachOnly()) null else readBlockers().takeIf { (it.int("totalSessionCount") ?: 0) > 0 }
            if (blockers != null) showBlockers(blockers.apply { addProperty("checkId", checkId) })
            // Without this the screen would poll again and repeat the same notification.
            else if (!restart()) closeScreen()
        } finally { checking.set(false) }
    }
}
