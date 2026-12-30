package varro.host

import com.google.gson.JsonObject
import com.intellij.openapi.components.Service
import varro.host.HandyIntegration.Action
import varro.host.HandyIntegration.Status
import varro.protocol.*
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletableFuture.completedFuture
import java.util.concurrent.CompletionException

private typealias ProviderRequest = (Action, ((Status) -> Unit)?) -> CompletableFuture<Status>

/** One app-wide command guard and capture owner, shared across every project/view. */
@Service(Service.Level.APP)
internal class DictationIntegration(
    private val handy: ProviderRequest,
    private val hex: (Action, ((Status) -> Unit)?, HexRecording?) -> CompletableFuture<Status>,
    private val wispr: ProviderRequest,
    private val newRecording: (DictationTarget, (HexRecording, Exception) -> Unit) -> HexRecording,
    private val hexCliViewId: () -> String? = { null },
    private val hexViewClosed: (String) -> Unit = {},
    private val closeIntegrations: () -> Unit = {},
    private val localHost: () -> Boolean = { true },
) : com.intellij.openapi.Disposable {
    constructor() : this(HandyIntegration(), HexIntegration(), WisprIntegration(), { !IdeHostEnvironment.current.isRemoteHost() })
    internal constructor(handy: HandyIntegration, hex: HexIntegration, wispr: WisprIntegration, localHost: () -> Boolean) : this(
        handy::request, hex::request, wispr::request, hex::recording, hex::recordingViewId, hex::viewClosed,
        { handy.dispose(); hex.close(); wispr.close() }, localHost)

    private var recording: HexRecording? = null
    private var queuedStart: DictationTarget? = null
    private var pending: CompletableFuture<Status>? = null
    private var pendingAction: Action? = null
    private var owner: String? = null
    /** View that started the current Handy or Wispr Flow recording. Hex tracks its own. */
    private var ownerViewId: String? = null
    private var selected: String? = null
    private var generation = 0L
    private var revision = 0L
    private var disposed = false
    private val observations = mutableMapOf<String, Pair<Long, Status>>()

    /**
     * [viewId] must be unique across projects. [post] also receives `dictation/phrase` until the recording ends.
     * [isOnScreen] must turn false before [release] is called for the view.
     */
    fun handleRequest(viewId: String, payload: JsonObject?, post: (JsonObject) -> Unit, isOnScreen: () -> Boolean = { true }) {
        val request = HandyIntegration.parseRequest(payload) ?: return
        if (payload?.has("provider") == true && payload.str("provider") !in PROVIDER_NAMES) return
        val recordingId = payload.str("recordingId")
        if (payload?.has("recordingId") == true &&
            (recordingId.isNullOrEmpty() || recordingId.length > 128 || request.action !in setOf(Action.STOP, Action.CANCEL))) return
        val reply = { status: Status -> post(Json.message("dictation/result", status.payload(request.requestId))) }
        val target = DictationTarget(viewId, request.requestId, isOnScreen) { text ->
            post(Json.message("dictation/phrase", Json.obj("recordingId" to request.requestId, "text" to text)))
        }
        request(request.action, reply, payload.str("provider"), target, recordingId).thenAccept(reply)
    }

    @Synchronized fun request(
        action: Action, onState: ((Status) -> Unit)? = null, provider: String? = null, target: DictationTarget? = null, recordingId: String? = null,
    ): CompletableFuture<Status> {
        if (disposed || !localHost()) return completedFuture(UNAVAILABLE)
        // The click can still wait in the view's message queue when release() has already run.
        if (action == Action.START && target?.isOnScreen?.invoke() == false) return completedFuture(idle())
        val current = recording
        if (recordingId != null) {
            if (action == Action.CANCEL && queuedStart?.requestId == recordingId && queuedStart?.viewId == target?.viewId) {
                queuedStart = null
                return completedFuture(idle())
            }
            // A late cleanup must never reach the CLI or stop a newer recording.
            if (current?.target?.requestId != recordingId || current.target.viewId != target?.viewId) return completedFuture(idle())
        }
        recordingElsewhere(target?.viewId)?.let { return completedFuture(it) }
        if (current != null && action == Action.CANCEL && recordingId != null) {
            release(current.target.viewId)
            return completedFuture(idle())
        }
        pending?.let { operation ->
            if (action != Action.STATUS && pendingAction == Action.STATUS) {
                // Discovery may belong to a different view. The originating view can
                // disappear or cancel its click before that probe completes.
                if (action == Action.START && target != null) {
                    if (queuedStart != null) return completedFuture(idle(PENDING))
                    queuedStart = target
                }
                return operation.thenCompose { synchronized(this) {
                    if (action == Action.START && target != null) {
                        if (queuedStart !== target) return@thenCompose completedFuture(idle())
                        queuedStart = null
                    }
                    request(action, onState, provider, target, recordingId)
                } }
            }
            return operation.thenApply { status -> synchronized(this) {
                // The pending command may have just started recording for another view.
                recordingElsewhere(target?.viewId) ?: if (action == Action.STATUS) status else status.copy(error = PENDING)
            } }
        }
        val result = CompletableFuture<Status>()
        pending = result
        pendingAction = action
        val operation = try { perform(action, onState, provider, target, recordingId) } catch (failure: Exception) { CompletableFuture.failedFuture(failure) }
        operation.whenComplete { status, failure ->
            synchronized(this) {
                if (pending === result) { pending = null; pendingAction = null }
                if (failure != null && current == null) { recording?.cancel(); recording = null }
            }
            result.complete(status ?: Status(false, false, "Dictation failed: ${message(failure)}"))
        }
        return result
    }

    private fun perform(action: Action, onState: ((Status) -> Unit)?, provider: String?, target: DictationTarget?, recordingId: String?): CompletableFuture<Status> {
        recording?.let { current ->
            if (action == Action.STATUS || action == Action.START) return completedFuture(
                Status(true, true, state = "recording", revision = ++revision, provider = "hex", recordingId = current.target.requestId))
            if (recordingId != current.target.requestId) return completedFuture(idle("This recording belongs to another composer."))
            return current.finish().handle { _, failure -> synchronized(this) {
                if (recording === current) release(current.target.viewId)
                idle(failure?.let { "Hex dictation failed: ${message(it)}" })
            } }
        }
        val started = if (action == Action.START && target != null) newRecording(target) { failed, error ->
            synchronized(this) {
                if (recording === failed) {
                    release(target.viewId)
                    onState?.invoke(idle("Hex dictation failed: ${message(error)}"))
                }
            }
        } else null
        recording = started
        val chosen = owner ?: provider?.takeIf { action != Action.START }
        val discovery = if (chosen != null) completedFuture(chosen to null) else {
            val statuses = listOf("hex" to hex(Action.STATUS, null, null), "handy" to handy(Action.STATUS, null), "wispr" to wispr(Action.STATUS, null))
            CompletableFuture.allOf(*statuses.map { it.second }.toTypedArray()).thenApply {
                val found = statuses.map { (id, status) -> id to status.join() }
                found.firstOrNull { it.second.running } ?: found.firstOrNull { it.second.available } ?: found.first { it.first == "handy" }
            }
        }
        return discovery.thenCompose { (id, observed) ->
            val epoch = synchronized(this) {
                if (disposed) return@thenCompose completedFuture(UNAVAILABLE)
                if (recording !== started) return@thenCompose completedFuture(idle())
                if (id != "hex") recording = null
                if (action != Action.STATUS || selected != id) generation++
                selected = id
                generation
            }
            val startedBy = target?.viewId.takeIf { action == Action.START && id != "hex" }
            val observe = { update: Status -> synchronized(this) {
                if (!disposed && epoch == generation) publish(id, update, startedBy).let { onState?.invoke(it) }
                Unit
            } }
            val operation = if (action == Action.STATUS && observed != null) completedFuture(observed) else when (id) {
                "handy" -> handy(action, observe)
                "wispr" -> wispr(action, observe)
                else -> hex(action, observe, started)
            }
            operation.thenApply { status -> synchronized(this) {
                if (disposed) return@thenApply UNAVAILABLE
                if (id == "hex" && started != null) {
                    if (recording !== started) return@thenApply idle()
                    if (!started.active) recording = null
                }
                publish(id, status, startedBy)
            } }
        }
    }

    private fun publish(provider: String, status: Status, startedBy: String?): Status {
        observations[provider]?.let { (raw, previous) -> if (status.revision != null && status.revision < raw) return previous }
        // Keep finish/cancel routed to the app that accepted the start, even if
        // another app starts running meanwhile.
        if (status.state in setOf("recording", "processing")) owner = provider
        else if (status.state == "idle" && status.error == null) owner = null
        if (status.state != "recording") ownerViewId = null
        else if (startedBy != null) ownerViewId = startedBy
        return status.copy(provider = provider, revision = ++revision).also { observations[provider] = (status.revision ?: -1) to it }
    }

    /** What a view sees while a different view is recording. */
    private fun recordingElsewhere(viewId: String?): Status? {
        val hexViewId = recording?.target?.viewId ?: hexCliViewId()
        val provider = if (hexViewId == null) owner else "hex"
        val recordingViewId = hexViewId ?: ownerViewId
        if (provider == null || recordingViewId == null || recordingViewId == viewId) return null
        return Status(true, false, provider = provider, disabledReason = "${PROVIDER_NAMES[provider]} is recording in another Varro view.")
    }

    private fun idle(error: String? = null) = Status(true, true, error, revision = ++revision, provider = "hex")

    /** Call when a view is gone for good. Nothing can ask it to stop its recording any more, so any other view may. */
    @Synchronized fun closed(viewId: String) {
        release(viewId)
        hexViewClosed(viewId)
    }

    /** Call when a view is hidden or not ready. Ends its Hex phrase recording without waiting for text. */
    @Synchronized fun release(viewId: String) {
        if (queuedStart?.viewId == viewId) queuedStart = null
        // Handy may never report the end of a recording, so let another view stop it.
        // Flow's end is always observed, and a hidden chat still owns its recording.
        if (ownerViewId == viewId && owner == "handy") ownerViewId = null
        val current = recording?.takeIf { it.target.viewId == viewId } ?: return
        current.cancel()
        recording = null
        owner = null
        observations.remove("hex")
    }

    @Synchronized override fun dispose() {
        disposed = true
        generation++
        queuedStart = null
        recording?.cancel()
        recording = null
        closeIntegrations()
    }

    private fun message(failure: Throwable) = (if (failure is CompletionException) failure.cause ?: failure else failure).let { it.message ?: it.javaClass.simpleName }

    private companion object {
        val PROVIDER_NAMES = mapOf("handy" to "Handy", "hex" to "Hex", "wispr" to "Wispr Flow")
        val UNAVAILABLE = Status(false, false)
        const val PENDING = "Another dictation command is still pending."
    }
}
