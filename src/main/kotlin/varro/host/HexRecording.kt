package varro.host

import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.Future

/** The view and start request that receive a recording's text. View IDs are unique across projects. */
internal class DictationTarget(
    val viewId: String,
    val requestId: String,
    /** False once the page that asked was hidden or reloaded. Nobody could see or stop a recording it starts. */
    val isOnScreen: () -> Boolean = { true },
    val onPhrase: (String) -> Unit,
)

/**
 * Owns a single desktop capture, including its microphone lease and in-memory audio. Callbacks run
 * without holding this recording's lock, so their owner may cancel it while holding its own.
 */
internal class HexRecording(private val api: HexLocalApi, val target: DictationTarget, private val onFailure: (HexRecording, Exception) -> Unit) {
    private val lifetime = HexLifetime()
    private val lock = Any()
    private var capture: HexLocalApi.Capture? = null
    @Volatile private var phrases: HexPhrases? = null
    private var limit: Future<*>? = null
    private var closed = false
    @Volatile private var stopping = false
    private var pendingBytes = 0L
    private var queue: CompletableFuture<Void> = CompletableFuture.completedFuture(null)
    private var release: CompletableFuture<Void>? = null
    private var failure: Exception? = null

    val active: Boolean get() = synchronized(lock) { capture != null && !closed }
    val cancelled: Boolean get() = synchronized(lock) { closed }

    /** Blocks until the microphone is open. False means no capture was requested, so the CLI may be used instead. */
    fun start(executable: Path, model: String, language: String): Boolean {
        lifetime.check()
        val helper = api.Transcriber(model, language)
        val timeout = api.schedule(api.timing.startMs) { lifetime.abort(IllegalStateException("Hex did not respond.")) }
        try {
            val desktop = try {
                api.findMicrophone(lifetime)?.takeIf { helper.start(executable, lifetime) }
            } catch (_: Exception) {
                // Older versions can still use CLI dictation before a capture request.
                null
            }
            lifetime.check()
            if (desktop == null) return false
            // From here on, never retry via the CLI: capture may have started.
            var opened = open(desktop)
            if (opened.sampleRate == 0.0) {
                // Hex reports 0 until its microphone has opened once since launch, and
                // canceling earlier would keep it from ever learning the rate. Retry
                // only once: HexPhrases rejects a second 0 like any unsupported rate.
                checkNotNull(opened.read()) { NO_AUDIO }
                await(releaseMicrophone())
                synchronized(lock) { capture = null; release = null }
                lifetime.check()
                opened = open(desktop)
            }
            val splitter = HexPhrases(opened.sampleRate) { transcribe(helper, it) }
            phrases = splitter
            synchronized(lock) {
                if (!closed) limit = api.schedule(api.timing.limitMs) { fail(IllegalStateException("Hex dictation reached the 10-minute limit.")) }
            }
            timeout.cancel(false)
            lifetime.check()
            api.executor.execute { listen(opened, splitter) }
            return true
        } catch (error: Exception) {
            cancel()
            throw error
        } finally {
            timeout.cancel(false)
            if (synchronized(lock) { capture == null }) lifetime.abort()
        }
    }

    private fun open(desktop: HexLocalApi.Endpoint): HexLocalApi.Capture {
        val opened = api.startCapture(desktop, lifetime)
        synchronized(lock) { capture = opened }
        lifetime.check()
        opened.keepAlive()
        return opened
    }

    private fun transcribe(helper: HexLocalApi.Transcriber, wav: ByteArray) = synchronized(lock) {
        pendingBytes += wav.size
        check(pendingBytes <= MAX_PENDING_BYTES) { "Hex could not keep up with dictation." }
        queue = queue.thenRunAsync({
            try {
                if (cancelled) return@thenRunAsync
                val text = helper.transcribe(wav, lifetime)
                synchronized(lock) { pendingBytes -= wav.size }
                if (!cancelled && text.isNotEmpty()) target.onPhrase(text)
            } catch (error: Exception) { fail(error) }
        }, api.executor)
    }

    private fun listen(capture: HexLocalApi.Capture, phrases: HexPhrases) {
        try {
            while (true) {
                val samples = capture.read() ?: break
                synchronized(phrases) {
                    if (stopping || !active) return
                    phrases.push(samples)
                }
            }
            if (!stopping && active) error(NO_AUDIO)
        } catch (error: Exception) {
            // Releasing the mic can also close its audio socket with an error.
            if (!stopping) fail(error)
        }
    }

    private fun fail(error: Exception) { if (close(error) && !stopping) onFailure(this, error) }

    /**
     * Only individual phrases are submitted. Finishing the whole capture in Hex would transcribe
     * them a second time. Release the mic before waiting for text.
     */
    private fun releaseMicrophone(): CompletableFuture<Void> = synchronized(lock) {
        limit?.cancel(false)
        val current = capture ?: return CompletableFuture.completedFuture(null)
        release ?: current.cancel().also { release = it }
    }

    /** Completes after the last phrase was delivered. */
    fun finish(): CompletableFuture<Void> {
        stopping = true
        return CompletableFuture.runAsync({
            val timeout = api.schedule(api.timing.finishMs) { fail(IllegalStateException("Hex timed out transcribing the last phrase.")) }
            try {
                phrases?.let { synchronized(it) { it.finish() } }
                await(releaseMicrophone())
                await(synchronized(lock) { queue })
                synchronized(lock) { failure }?.let { throw it }
            } finally {
                timeout.cancel(false)
                cancel()
            }
        }, api.executor)
    }

    fun cancel() { close(null) }

    /** Returns whether this call ended the recording. */
    private fun close(error: Exception?): Boolean {
        val first = synchronized(lock) {
            val first = !closed
            closed = true
            if (first) failure = error
            // An overlapping start can still return a handle after cancellation. If this
            // release fails, Hex expires the capture when its heartbeat stops.
            if (capture != null) releaseMicrophone()
            capture = null
            first
        }
        // Only the caller that closed it aborts. Otherwise the audio thread, woken by the released
        // microphone, could still be running the hooks after dispose() returns from cancel().
        if (first) lifetime.abort()
        return first
    }

    private fun await(operation: CompletableFuture<Void>) {
        try { operation.get() } catch (failure: ExecutionException) { throw failure.cause as? Exception ?: failure }
    }

    private companion object {
        const val MAX_PENDING_BYTES = 24L * 1024 * 1024
        const val NO_AUDIO = "Hex stopped sending microphone audio."
    }
}
