package varro.host

import com.google.gson.GsonBuilder
import com.google.gson.JsonElement
import com.google.gson.Strictness
import varro.protocol.*
import java.io.InputStream
import java.io.OutputStream
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpRequest.BodyPublishers
import java.net.http.HttpResponse
import java.net.http.HttpResponse.BodyHandlers
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit.MILLISECONDS
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger

/** Releases everything a recording holds, from any thread. Hooks must not block. */
internal class HexLifetime {
    private val hooks = LinkedHashSet<() -> Unit>()
    private var reason: Exception? = null

    fun check() { synchronized(this) { reason }?.let { throw it } }

    fun abort(error: Exception = IllegalStateException("Hex dictation was canceled.")) {
        val pending = synchronized(this) {
            if (reason != null) return
            reason = error
            hooks.toList().also { hooks.clear() }
        }
        pending.forEach { runCatching(it) }
    }

    /** Runs the hook at once when already aborted. */
    fun onAbort(hook: () -> Unit): AutoCloseable {
        if (!synchronized(this) { reason == null && hooks.add(hook) }) hook()
        return AutoCloseable { synchronized(this) { hooks.remove(hook) } }
    }
}

/**
 * Hex local API v2. The desktop owns the microphone. A separate child owns inference because the
 * desktop queues transcriptions until dictation ends. Errors never quote tokens or response data.
 */
internal class HexLocalApi(private val runtime: HexIntegration.Runtime, val timing: Timing = Timing()) : AutoCloseable {
    data class Timing(
        val startMs: Long = 8_000, val limitMs: Long = 10 * 60_000, val finishMs: Long = 18_000, val transcribeMs: Long = 30_000,
        val heartbeatMs: Long = 3_000, val controlMs: Long = 2_000, val killMs: Long = 6_000,
    )

    class Endpoint(val port: Int, val token: String)

    val executor: ExecutorService = Executors.newCachedThreadPool { Thread(it, "varro-hex-dictation").apply { isDaemon = true } }
    private val scheduler = ScheduledThreadPoolExecutor(1) { Thread(it, "varro-hex-timer").apply { isDaemon = true } }
        .apply { removeOnCancelPolicy = true }
    private val client = lazy {
        // The IDE's default proxy selector must not see loopback requests and their tokens.
        HttpClient.newBuilder().proxy(HttpClient.Builder.NO_PROXY).followRedirects(HttpClient.Redirect.NEVER)
            .version(HttpClient.Version.HTTP_1_1).build()
    }

    fun schedule(delayMs: Long, task: () -> Unit): Future<*> = scheduler.schedule(task, delayMs, MILLISECONDS)

    fun findMicrophone(lifetime: HexLifetime): Endpoint? {
        val file = supportDirectory()?.resolve("local-api.json") ?: return null
        val desktop = parseEndpoint(runtime.readLocalApi(file))
        val capabilities = json(send(desktop, "/capabilities", lifetime, BodyHandlers.ofByteArray())).asObjectOrNull()
        return desktop.takeIf { capabilities.bool("serviceCapture") == true }
    }

    private fun supportDirectory(): Path? {
        fun variable(name: String) = runtime.environment[name]?.takeIf(String::isNotEmpty)
        return variable("HEX_APPLICATION_SUPPORT_DIR")?.let(Path::of) ?: when {
            runtime.mac -> Path.of(runtime.home, "Library", "Application Support", "hex")
            runtime.windows -> variable("APPDATA")?.let { Path.of(it, "hex") }
            else -> (variable("XDG_DATA_HOME")?.let(Path::of) ?: Path.of(runtime.home, ".local", "share")).resolve("hex")
        }
    }

    private fun parseEndpoint(document: String, childPid: Long? = null): Endpoint {
        val info = parse(document).asObjectOrNull()
        val token = info.str("token")
        check(info.str("apiVersion") == "2" && token != null && TOKEN.matches(token)) { "Invalid Hex local API response." }
        val port = if (childPid == null) info.num("port") else {
            val url = info.str("url")
            check(info.str("type") == "ready" && info.num("pid") == childPid.toDouble() && url != null) { "Hex helper did not identify itself." }
            HELPER_URL.matchEntire(url)?.groupValues?.get(1)?.toDoubleOrNull()
        }
        check(port != null && port % 1.0 == 0.0 && port in 1.0..65535.0) { "Invalid Hex local API port." }
        return Endpoint(port.toInt(), token)
    }

    private fun <T> send(
        endpoint: Endpoint, path: String, lifetime: HexLifetime, handler: HttpResponse.BodyHandler<T>, timeoutMs: Long? = null,
        configure: HttpRequest.Builder.() -> Unit = {},
    ): T {
        lifetime.check()
        val request = HttpRequest.newBuilder(URI("http://127.0.0.1:${endpoint.port}$path"))
            .apply(configure).setHeader("authorization", "Bearer ${endpoint.token}").build()
        val pending = client.value.sendAsync(request, handler)
        val response = lifetime.onAbort { pending.cancel(true) }.use {
            try {
                if (timeoutMs == null) pending.get() else pending.get(timeoutMs, MILLISECONDS)
            } catch (failure: Exception) {
                pending.cancel(true)
                if (failure is InterruptedException) Thread.currentThread().interrupt()
                lifetime.check()
                // The HTTP client's own messages can quote private response data.
                error(if (failure is TimeoutException) "Hex did not respond." else "Could not reach Hex.")
            }
        }
        if (response.statusCode() !in 200..299) {
            (response.body() as? InputStream)?.close()
            error("Hex rejected ${path.substringBefore('?')} (HTTP ${response.statusCode()}).")
        }
        return response.body()
    }

    /** The ready line is private to this child. Closing stdin releases its lease. */
    private fun startHelper(executable: Path, lifetime: HexLifetime): Endpoint {
        lifetime.check()
        val process = runtime.startHelper(executable)
        val ready = CompletableFuture<String>()
        val hook = lifetime.onAbort {
            ready.completeExceptionally(IllegalStateException("Hex dictation was canceled."))
            stopHelper(process)
        }
        process.onExit().thenRun(hook::close)
        executor.execute {
            try {
                process.inputStream.use { output ->
                    val reader = output.reader()
                    val text = StringBuilder()
                    while (!ready.isDone) {
                        val next = reader.read()
                        check(next >= 0) { "Hex helper closed before startup." }
                        if (next == '\n'.code) ready.complete(text.toString())
                        check(text.append(next.toChar()).length <= 16_384) { "Unexpected Hex helper output." }
                    }
                    // A full pipe would block the helper.
                    output.transferTo(OutputStream.nullOutputStream())
                }
            } catch (failure: Exception) { ready.completeExceptionally(failure) }
        }
        val line = try { ready.get() } catch (_: Exception) {
            lifetime.check()
            error("Hex helper did not start.")
        }
        return parseEndpoint(line, process.pid())
    }

    private fun stopHelper(process: Process) {
        runCatching { process.outputStream.close() }
        if (!process.isAlive) return
        try {
            val kill = schedule(timing.killMs) { process.destroyForcibly() }
            process.onExit().thenRun { kill.cancel(false) }
        } catch (_: RejectedExecutionException) { process.destroyForcibly() }
    }

    inner class Transcriber(private val model: String, private val language: String) {
        private lateinit var helper: Endpoint

        fun start(executable: Path, lifetime: HexLifetime): Boolean {
            helper = startHelper(executable, lifetime)
            // Never prepare or download a model. An older helper may not support the
            // model selected in the running application.
            val catalog = json(send(helper, "/models", lifetime, BodyHandlers.ofByteArray())).asArrayOrNull() ?: return false
            return catalog.any { it.asObjectOrNull().str("id") == model && it.asObjectOrNull().bool("installed") == true }
        }

        fun transcribe(wav: ByteArray, lifetime: HexLifetime): String {
            val query = "model=${URLEncoder.encode(model, Charsets.UTF_8)}&language=${URLEncoder.encode(language, Charsets.UTF_8)}"
            val body = send(helper, "/transcriptions?$query", lifetime, BodyHandlers.ofByteArray(), timing.transcribeMs) {
                header("content-type", "audio/wav").POST(BodyPublishers.ofByteArray(wav))
            }
            return checkNotNull(json(body).asObjectOrNull().str("transcript")) { "Missing transcript from Hex." }.trim()
        }
    }

    fun startCapture(desktop: Endpoint, lifetime: HexLifetime): Capture {
        val started = json(send(desktop, "/dictations", lifetime, BodyHandlers.ofByteArray()) {
            header("content-type", "application/json").POST(BodyPublishers.ofString("{\"source\":\"Varro\"}"))
        }).asObjectOrNull()
        val id = started.num("id")
        val token = started.str("ownerToken")
        val sampleRate = started.num("sampleRate")
        check(id != null && id % 1.0 == 0.0 && id in 0.0..9_007_199_254_740_991.0 && token != null && TOKEN.matches(token) && sampleRate != null) {
            "Invalid Hex recording response."
        }
        return Capture(desktop, "/dictations/${id.toLong()}", token, sampleRate, lifetime)
    }

    /** One microphone lease. Audio is read by a single thread. */
    inner class Capture(private val desktop: Endpoint, private val path: String, private val token: String, val sampleRate: Double, lifetime: HexLifetime) {
        private val lease = HexLifetime()
        private val missed = AtomicInteger()
        private var heartbeat: Future<*>? = null
        private var released = false
        private var audio: InputStream? = null
        private val buffer = ByteArray(32 * 1024)
        private var carried = 0

        init {
            lifetime.onAbort { lease.abort(runCatching(lifetime::check).exceptionOrNull() as Exception) }
        }

        @Synchronized fun keepAlive() {
            if (released) return
            heartbeat = scheduler.scheduleAtFixedRate({
                executor.execute {
                    // One missed renewal can recover within Hex's ten-second lease.
                    try { control("heartbeat"); missed.set(0) }
                    catch (_: Exception) { if (missed.incrementAndGet() >= 2) lease.abort(IllegalStateException("Lost the Hex microphone connection.")) }
                }
            }, timing.heartbeatMs, timing.heartbeatMs, MILLISECONDS)
        }

        /** Blocks for the next samples. Null means that Hex ended the stream. */
        fun read(): FloatArray? {
            val input = audio ?: open().also { audio = it }
            while (true) {
                // HTTP chunks can split a little-endian Float32 anywhere, even mid-sample.
                val count = try { input.read(buffer, carried, buffer.size - carried) } catch (_: java.io.IOException) { -1 }
                lease.check()
                if (count < 0) return null
                val length = carried + count
                val samples = FloatArray(length / 4)
                ByteBuffer.wrap(buffer, 0, length).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer().get(samples)
                carried = length % 4
                buffer.copyInto(buffer, 0, length - carried, length)
                if (samples.isNotEmpty()) return samples
            }
        }

        private fun open(): InputStream {
            val input = send(desktop, "$path/audio", lease, { response ->
                val audio = response.statusCode() !in 200..299 ||
                    response.headers().firstValue("content-type").orElse("").startsWith("application/octet-stream")
                if (audio) BodyHandlers.ofInputStream().apply(response) else HttpResponse.BodySubscribers.replacing(null)
            }) { header("x-hex-dictation-token", token) }
            checkNotNull(input) { "Hex did not return a microphone stream." }
            lease.onAbort { input.close() }
            return input
        }

        fun cancel(): CompletableFuture<Void> {
            synchronized(this) { released = true; heartbeat }?.cancel(false)
            // Close the audio request too, even when nobody is reading it anymore.
            lease.abort()
            return try { CompletableFuture.runAsync({ control("cancel") }, executor) }
            catch (rejected: RejectedExecutionException) { CompletableFuture.failedFuture(rejected) }
        }

        private fun control(action: String) {
            send(desktop, "$path/$action", HexLifetime(), BodyHandlers.discarding(), timing.controlMs) {
                header("x-hex-dictation-token", token).POST(BodyPublishers.noBody())
            }
        }
    }

    /** Pending releases and helper deadlines still run, then the threads end. */
    override fun close() {
        val teardown = { executor.shutdownNow(); if (client.isInitialized()) client.value.shutdownNow() }
        if (!client.isInitialized()) teardown() else runCatching { schedule(timing.killMs + 100) { teardown() } }
        scheduler.shutdown()
    }

    private companion object {
        val TOKEN = Regex("hex_[\\w-]+")
        val HELPER_URL = Regex("http://127\\.0\\.0\\.1:(\\d+)")
        val strict: com.google.gson.Gson = GsonBuilder().setStrictness(Strictness.STRICT).create()

        /** Parsing errors may quote private response data. */
        fun parse(text: String): JsonElement? = try { strict.fromJson(text, JsonElement::class.java) }
            catch (_: Exception) { error("Invalid JSON from Hex.") }
        fun json(body: ByteArray): JsonElement? = parse(body.toString(Charsets.UTF_8))
    }
}
