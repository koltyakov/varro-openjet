package varro.store

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.intellij.openapi.components.PersistentStateComponent
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import com.intellij.openapi.components.StoragePathMacros
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import varro.protocol.Json
import varro.protocol.asArrayOrNull
import varro.protocol.asObjectOrNull
import varro.protocol.strings
import varro.protocol.str
import varro.protocol.text
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Project-scoped persistence for the state upstream keeps in VS Code's workspace
 * Memento.
 *
 * Everything here is stored as a JSON string rather than a typed bean. The
 * shapes - queued-message snapshots with their image and PDF
 * attachments, plan state - are owned and versioned by the webview, and upstream
 * treats the host as a dumb durable store for them too. Modelling them in Kotlin
 * would add a second schema to keep in sync for no benefit, and would drop
 * fields whenever the webview added one.
 *
 * The [XmlSerializer][com.intellij.util.xmlb.XmlSerializer] only sees `String`
 * fields, which keeps the on-disk format stable and diffable.
 */
@Service(Service.Level.PROJECT)
// Drafts, queued prompts with attachments and the recycle bin are per-user state,
// so they belong in the workspace file rather than shared `.idea/varro-openjet.xml`,
// which teams commonly commit. The deprecated storage migrates existing state on
// first load and is removed after the next save.
@State(
    name = "VarroOpenJetStore",
    storages = [
        Storage(StoragePathMacros.WORKSPACE_FILE),
        Storage("varro-openjet.xml", deprecated = true),
    ],
)
class VarroStore : PersistentStateComponent<VarroStore.StoreState> {

    class StoreState {
        /** `Record<sessionId, PermissionMode>` */
        @JvmField var sessionPermissionModes: String = "{}"

        /** `Record<sessionId, ChatModelSelection>` */
        @JvmField var sessionSelectedModels: String = "{}"

        /** Browser-only selections from older versions have been imported. */
        @JvmField var sessionSelectionsMigrated: Boolean = false

        /** `Record<sessionId, number | null>` - plan-skip markers. */
        @JvmField var sessionPlanState: String = "{}"

        /** `Record<sessionId, string>` - agent per session, paired with plan state. */
        @JvmField var sessionPlanAgents: String = "{}"

        /** Legacy project preferences, retained only for migration to VarroModelStore. */
        @JvmField var modelPreferences: String = "{}"

        /** `string[]` of pinned root session ids, in display order. */
        @JvmField var pinnedSessionIds: String = "[]"

        /** `Record<sessionId, markedAt>` of sessions the user marked to come back to. */
        @JvmField var todoSessions: String = "{}"


        /** `string[]` of sessions hidden from the user-visible catalog (helper sessions). */
        @JvmField var hiddenSessionIds: String = "[]"

        /** `QueuedMessageSnapshot[]` - the authoritative copy, including attachments. */
        @JvmField var queuedMessages: String = "[]"

        /** `RecycleBinEntry[]` - recycled session trees awaiting restore or expiry. */
        @JvmField var recycleBin: String = "[]"

        /** Server-bound links to conversations moved out of this project. */
        @JvmField var sessionTransfers: String = "[]"

        /** Native saved-permission IDs observed after approval, scoped by server and project. */
        @JvmField var serverMemoryPermissions: String = "[]"

        /** `string[]` of servers with another or an unknown owner that always connect in this project. */
        @JvmField var trustedServers: String = "[]"

        /** `directory` | `descendants` | `project` */
        @JvmField var sessionHistoryScope: String = "directory"

        /** Mirror of the webview's `vscode.getState()` snapshot, per surface. */
        @JvmField var viewStates: String = "{}"
        @JvmField var browserStorage: String = "{}"
        @JvmField var editorRoutes: String = "{}"

        /** Session ids whose run was interrupted by a reload and can be resumed. */
        @JvmField var interruptedSessionIds: String = "[]"

        /** Ralph orchestration runs, keyed by manager session id. */
        @JvmField var ralphRuns: String = "{}"
    }

    private var state = StoreState()
    enum class SessionSelection { MODEL, PERMISSION_MODE }

    private val selectionListeners = CopyOnWriteArrayList<(SessionSelection) -> Unit>()
    /** Marks this project saved before every host shared them. Shown until [migrateMarks] succeeds. */
    val legacyPinnedSessionIds: List<String>
        @Synchronized get() = readArray(state.pinnedSessionIds).strings().distinct()

    val legacyTodoSessions: Map<String, Long>
        @Synchronized get() = SharedMarksFile.times(readObject(state.todoSessions))

    /** Moves old marks through [import], keeping them when it fails so a later attempt can retry. */
    fun migrateMarks(import: (pins: List<String>, todos: Map<String, Long>) -> Unit) {
        val pins = legacyPinnedSessionIds
        val todos = legacyTodoSessions
        if (pins.isEmpty() && todos.isEmpty()) return
        import(pins, todos)
        synchronized(this) {
            state.pinnedSessionIds = "[]"
            state.todoSessions = "{}"
        }
    }

    override fun getState(): StoreState = state

    override fun loadState(state: StoreState) {
        this.state = state
    }

    // --- Object-valued entries ------------------------------------------------

    /** Saves that the server has not confirmed. Replaced once, before the first use, by a durable record. */
    @Volatile var permissionModeFallbacks = PermissionModeFallbacks()

    fun stagePermissionModeFallback(sessionId: String) {
        permissionModeFallbacks.stage(sessionId)
        selectionListeners.forEach { it(SessionSelection.PERMISSION_MODE) }
    }

    fun settlePermissionModeFallback(sessionId: String) {
        if (sessionId !in permissionModeFallbacks.pending()) return
        permissionModeFallbacks.settle(sessionId)
        selectionListeners.forEach { it(SessionSelection.PERMISSION_MODE) }
    }

    /** The last mode read from the server or confirmed by it, also while a newer save is unconfirmed. */
    @Synchronized
    fun confirmedPermissionMode(sessionId: String): String? = readObject(state.sessionPermissionModes).str(sessionId)

    /** An unconfirmed session counts as `default`, so nothing is approved for it automatically. */
    var sessionPermissionModes: JsonObject
        @Synchronized get() = readObject(state.sessionPermissionModes).apply {
            permissionModeFallbacks.pending().forEach { addProperty(it, "default") }
        }
        @Synchronized set(value) {
            state.sessionPermissionModes = Json.stringify(value)
            selectionListeners.forEach { it(SessionSelection.PERMISSION_MODE) }
        }

    var sessionSelectedModels: JsonObject
        @Synchronized get() = readObject(state.sessionSelectedModels)
        @Synchronized set(value) {
            state.sessionSelectedModels = Json.stringify(value)
            selectionListeners.forEach { it(SessionSelection.MODEL) }
        }

    fun addSelectionListener(listener: (SessionSelection) -> Unit): () -> Unit {
        selectionListeners.add(listener)
        return { selectionListeners.remove(listener) }
    }

    @Synchronized
    fun updateSessionPermissionMode(sessionId: String, mode: JsonElement?) {
        sessionPermissionModes = updateSelection(readObject(state.sessionPermissionModes), sessionId, mode)
    }

    @Synchronized
    fun updateSessionModel(sessionId: String, model: JsonElement?) {
        sessionSelectedModels = updateSelection(sessionSelectedModels, sessionId, model)
    }

    /** Each view has its own default model, so the view that opens a chat elsewhere passes on the one it shows. */
    @Synchronized
    fun addMissingSessionModel(sessionId: String, model: JsonObject?) {
        if (model.text("providerID") == null || model.text("modelID") == null || sessionSelectedModels.has(sessionId)) return
        updateSessionModel(sessionId, model)
    }

    @Synchronized
    fun migrateSessionPermissionModes(modes: JsonObject) {
        sessionPermissionModes = mergeMissingSelections(readObject(state.sessionPermissionModes), modes)
    }

    @Synchronized
    fun migrateSessionModels(models: JsonObject) {
        sessionSelectedModels = mergeMissingSelections(sessionSelectedModels, models)
    }

    /** Import before boot snapshots can replace browser-only selections with an empty host map. */
    @Synchronized
    fun migrateBrowserSessionSelections() {
        if (state.sessionSelectionsMigrated) return
        val browser = browserStorage()
        migrateSessionPermissionModes(readObject(browser.str("varro.sessionPermissionModes") ?: "{}"))
        migrateSessionModels(readObject(browser.str("varro.sessionSelectedModels") ?: "{}"))
        state.sessionSelectionsMigrated = true
    }

    private fun updateSelection(record: JsonObject, sessionId: String, value: JsonElement?): JsonObject {
        if (value == null || value.isJsonNull) record.remove(sessionId) else record.add(sessionId, value)
        return record
    }

    private fun mergeMissingSelections(current: JsonObject, legacy: JsonObject): JsonObject {
        legacy.entrySet().forEach { (id, value) ->
            if (!current.has(id) && !value.isJsonNull) current.add(id, value)
        }
        return current
    }

    var sessionPlanState: JsonObject
        get() = readObject(state.sessionPlanState)
        set(value) { state.sessionPlanState = Json.stringify(value) }

    var sessionPlanAgents: JsonObject
        @Synchronized get() = readObject(state.sessionPlanAgents)
        @Synchronized set(value) { state.sessionPlanAgents = Json.stringify(value) }

    @Synchronized
    fun updateSessionAgent(sessionId: String, agent: String) {
        sessionPlanAgents = sessionPlanAgents.apply { addProperty(sessionId, agent) }
    }

    var legacyModelPreferences: JsonObject
        get() = readObject(state.modelPreferences)
        set(value) { state.modelPreferences = Json.stringify(value) }

    /** Chats with an unread reply, as the view reports them. It reports them all again when it loads. */
    private val unreadCompletions = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    /** The view does not report an unread chat again when it is restored, so archived ones are only left out. */
    private class ArchiveState(val archived: Boolean, val order: Long)
    private val archiveStates = java.util.concurrent.ConcurrentHashMap<String, ArchiveState>()
    val unreadCompletionCount: Int get() = unreadCompletions.count { archiveStates[it]?.archived != true }

    fun setUnreadCompletion(sessionId: String, unread: Boolean) {
        if (unread) unreadCompletions.add(sessionId) else unreadCompletions.remove(sessionId)
    }

    /** [order] is the [varro.server.ReadOrder] of the event, or from before the request that read the session. */
    fun setArchived(sessionId: String, archived: Boolean, order: Long = varro.server.ReadOrder.next()) {
        archiveStates.compute(sessionId) { _, known -> if (known != null && known.order > order) known else ArchiveState(archived, order) }
    }

    /** Most sessions were never archived, so only a change is kept. */
    fun observeArchived(sessionId: String, archived: Boolean, order: Long) {
        if (archived || archiveStates.containsKey(sessionId)) setArchived(sessionId, archived, order)
    }

    fun forgetArchived(sessionId: String) { archiveStates.remove(sessionId) }

    fun forgetUnreadCompletions(sessionIds: Collection<String>) { sessionIds.forEach(unreadCompletions::remove) }

    var ralphRuns: JsonObject
        get() = readObject(state.ralphRuns)
        set(value) { state.ralphRuns = Json.stringify(value) }

    var editorRoutes: JsonObject
        get() = readObject(state.editorRoutes)
        set(value) { state.editorRoutes = Json.stringify(value) }

    // --- Array-valued entries -------------------------------------------------

    /**
     * Helper sessions (permission judges, follow-ups) kept out of every surface.
     * Read for every server event, so the parsed set is cached against the raw
     * persisted string, which is replaced on every write and on [loadState].
     */
    var hiddenSessionIds: Set<String>
        get() {
            val raw = state.hiddenSessionIds
            hiddenCache?.takeIf { it.first === raw }?.let { return it.second }
            return readArray(raw).strings().toSet().also { hiddenCache = raw to it }
        }
        set(value) {
            // Newest last; deleted helpers are pruned, and the cap bounds any leftovers.
            val bounded = if (value.size > MAX_HIDDEN_SESSIONS) value.toList().takeLast(MAX_HIDDEN_SESSIONS).toSet() else value
            state.hiddenSessionIds = Json.stringify(Json.array(bounded))
        }

    @Volatile private var hiddenCache: Pair<String, Set<String>>? = null

    @Synchronized fun hideSession(id: String) {
        val current = hiddenSessionIds
        if (id !in current) hiddenSessionIds = current + id
    }

    @Synchronized fun forgetHiddenSession(id: String): Boolean {
        val current = hiddenSessionIds
        if (id !in current) return false
        hiddenSessionIds = current - id
        return true
    }

    var interruptedSessionIds: List<String>
        get() = readArray(state.interruptedSessionIds).strings()
        set(value) { state.interruptedSessionIds = Json.stringify(Json.array(value.distinct())) }

    var queuedMessages: JsonArray
        get() = readArray(state.queuedMessages)
        set(value) { state.queuedMessages = Json.stringify(value) }

    var recycleBin: JsonArray
        get() = readArray(state.recycleBin)
        set(value) { state.recycleBin = Json.stringify(value) }

    var sessionTransfers: JsonArray
        @Synchronized get() = readArray(state.sessionTransfers)
        @Synchronized set(value) { state.sessionTransfers = Json.stringify(value) }

    var trustedServers: List<String>
        @Synchronized get() = readArray(state.trustedServers).strings()
        @Synchronized set(value) { state.trustedServers = Json.stringify(Json.array(value)) }

    var serverMemoryPermissions: JsonArray
        @Synchronized get() = readArray(state.serverMemoryPermissions)
        @Synchronized set(value) { state.serverMemoryPermissions = Json.stringify(value) }

    // --- Scalars --------------------------------------------------------------

    var sessionHistoryScope: String
        get() = state.sessionHistoryScope.takeIf { it in HISTORY_SCOPES } ?: "directory"
        set(value) { if (value in HISTORY_SCOPES) state.sessionHistoryScope = value }

    // --- Per-surface view state -----------------------------------------------

    @Synchronized
    fun browserStorage(): JsonObject = readObject(state.browserStorage)

    @Synchronized
    fun updateBrowserStorage(key: String, value: String?) {
        val storage = readObject(state.browserStorage)
        if (value == null) storage.remove(key) else storage.addProperty(key, value)
        state.browserStorage = Json.stringify(storage)
    }

    /** The webview's `vscode.getState()` snapshot for one surface. */
    @Synchronized
    fun viewState(viewId: String): JsonObject {
        val saved = readObject(state.viewStates).get(viewId).asObjectOrNull() ?: JsonObject()
        // Read snapshots produced before the bridge envelope was unwrapped.
        return saved.get("state").asObjectOrNull() ?: saved
    }

    @Synchronized
    fun setViewState(viewId: String, value: JsonObject) {
        val all = readObject(state.viewStates)
        all.add(viewId, value)
        state.viewStates = Json.stringify(all)
    }

    // --- Helpers --------------------------------------------------------------

    /**
     * A malformed or hand-edited entry degrades to empty rather than failing the
     * whole component load, which would take the tool window down with it.
     */
    private fun readObject(raw: String): JsonObject =
        Json.parseOrNull(raw).asObjectOrNull() ?: JsonObject()

    private fun readArray(raw: String): JsonArray =
        Json.parseOrNull(raw).asArrayOrNull() ?: JsonArray()

    companion object {
        private val HISTORY_SCOPES = setOf("directory", "descendants", "project")
        private const val MAX_HIDDEN_SESSIONS = 5_000

        fun getInstance(project: Project): VarroStore = project.service()
    }
}
