package varro.host

import com.google.gson.GsonBuilder
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.Strictness
import com.intellij.openapi.application.ApplicationManager
import varro.host.HandyIntegration.Action
import varro.host.HandyIntegration.Status
import varro.protocol.*
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * Read-only discovery, fixed idempotent control commands and phrase recordings through Hex's local
 * API. Never launches the Hex listener.
 */
internal class HexIntegration(
    private val runtime: Runtime = Runtime(),
    private val localHost: () -> Boolean = { !IdeHostEnvironment.current.isRemoteHost() },
    private val executor: Executor = Executor { ApplicationManager.getApplication().executeOnPooledThread(it) },
    private val watchIntervalMs: Long = 1_000,
    timing: HexLocalApi.Timing = HexLocalApi.Timing(),
) : AutoCloseable {
    private class Model(val id: String, val language: String)
    private class Observation(val status: Status, val model: Model? = null)
    private class CliOwner(@Volatile var viewId: String?) {
        /** Hex did not answer the last check, so nobody knows whether this recording still runs. */
        @Volatile var isUnconfirmed = false
    }

    private val api = HexLocalApi(runtime, timing)
    private val scheduler = Executors.newSingleThreadScheduledExecutor { Thread(it, "varro-hex-state").apply { isDaemon = true } }
    private val revision = AtomicLong()
    private val generation = AtomicLong()
    private val json = GsonBuilder().setStrictness(Strictness.STRICT).create()
    @Volatile private var disposed = false
    @Volatile private var cliOwner: CliOwner? = null

    /** View that started the current CLI recording. Null when any view may check or stop it. */
    val recordingViewId: String? get() = cliOwner?.takeUnless { it.isUnconfirmed }?.viewId

    /** The recording can go on in Hex, but its view can no longer stop it. */
    fun viewClosed(viewId: String) { cliOwner?.let { if (it.viewId == viewId) it.viewId = null } }

    fun recording(target: DictationTarget, onFailure: (HexRecording, Exception) -> Unit) = HexRecording(api, target, onFailure)

    fun request(action: Action, onState: ((Status) -> Unit)? = null, recording: HexRecording? = null): CompletableFuture<Status> {
        if (disposed || !localHost()) return CompletableFuture.completedFuture(Status(false, false))
        if (action != Action.STATUS) generation.incrementAndGet()
        return CompletableFuture.supplyAsync({
            var status = Status(false, false)
            try {
                val executable = findExecutable() ?: return@supplyAsync status
                if (disposed) return@supplyAsync status
                status = Status(true, false)
                val initial = readStatus(executable)
                status = initial.status
                if (action == Action.STATUS || disposed) return@supplyAsync status
                if (!status.running) return@supplyAsync status.copy(error = status.disabledReason ?: "Start Hex to dictate.")
                if (action == Action.START && recording != null) {
                    val model = initial.model
                    if (status.state == "idle" && model != null && recording.start(executable, model.id, model.language))
                        return@supplyAsync status.copy(state = "recording", recordingId = recording.target.requestId)
                    if (recording.cancelled) return@supplyAsync status
                }
                val reply = runCli(executable, listOf("dictation", action.wireName, "--json"))
                check(reply.str("status") == "done" || (reply.str("status") == "error" && reply.str("code") == "discarded")) {
                    reply.str("message") ?: "Unexpected Hex dictation reply. Update Hex to a build with control CLI support."
                }
                if (action != Action.START) cliOwner = null
                else if (reply.str("status") == "done" && reply.bool("changed") != false) cliOwner = CliOwner(recording?.target?.viewId)
                status = status.copy(state = if (cliOwner != null) "recording" else "idle")
                status = try { readStatus(executable).status } catch (failure: Exception) {
                    // The recording started. Keep looking for its end.
                    if (cliOwner != null && onState != null) watch(executable, generation.get(), onState)
                    throw failure
                }
                if (onState != null && status.running && status.state in setOf("recording", "processing")) watch(executable, generation.get(), onState)
                status
            } catch (failure: Exception) {
                cliOwner?.isUnconfirmed = true
                status.copy(error = "Hex ${action.wireName} failed: ${failure.message}")
            }
        }, executor)
    }

    private fun watch(executable: Path, epoch: Long, onState: (Status) -> Unit, failures: Int = 0) {
        if (disposed || generation.get() != epoch) return
        scheduler.schedule({
            val status = runCatching { readStatus(executable).status }.getOrNull()
            if (disposed || generation.get() != epoch) return@schedule
            if (status == null) {
                // One missed answer says nothing. After several, the next request of any view asks Hex again.
                if (failures + 1 < MAX_WATCH_FAILURES) watch(executable, epoch, onState, failures + 1)
                return@schedule
            }
            onState(status)
            if (status.running && status.state in setOf("recording", "processing")) watch(executable, epoch, onState)
        }, watchIntervalMs, TimeUnit.MILLISECONDS)
    }

    private fun readStatus(executable: Path): Observation {
        val observed = try { probe(executable) } catch (failure: Exception) {
            cliOwner?.isUnconfirmed = true
            throw failure
        }
        cliOwner?.isUnconfirmed = false
        return observed
    }

    private fun probe(executable: Path): Observation {
        val sequence = revision.incrementAndGet()
        val reply = runCli(executable, listOf("status", "--json"))
        fun ended() { if (revision.get() == sequence) cliOwner = null }
        if (reply.str("status") == "error") {
            if (reply.str("code") == "not-running") {
                ended()
                return Observation(Status(true, false, revision = sequence))
            }
            error(reply.str("message") ?: "Invalid Hex error reply")
        }
        val running = reply.obj("listener").bool("running")
        val state = reply.obj("capture").str("state")
        check(reply.str("status") == "status" && running != null && state in setOf("idle", "recording", "transcribing", "unknown")) {
            "Invalid Hex status reply. Update Hex to a build with control CLI support."
        }
        if (state != "recording") ended()
        // Hex reports one desktop-wide capture, even to other IDEs and applications.
        // Only a successful local CLI start can claim it, and CLI stop or cancel must
        // never target a capture owned by someone else. Streamed recordings have their
        // own handle and never infer ownership from this probe.
        else if (reply.obj("capture").str("recording") == "service") {
            ended()
            return Observation(Status(true, false, revision = sequence, disabledReason = "Another app is using Hex dictation."))
        } else if (cliOwner == null) return Observation(Status(true, false, revision = sequence, disabledReason = "Hex is recording elsewhere."))
        val model = reply.obj("model").takeIf {
            it.bool("installed") == true && !truthy(it?.get("fallback")) && !truthy(reply.obj("remote").obj("use_for")?.get("dictation"))
        }
        val id = model.str("id")
        val language = model.str("language")
        return Observation(Status(true, running == true, state = if (state == "transcribing") "processing" else state!!, revision = sequence,
            disabledReason = if (running == true) null else disabledReason(reply.obj("listener").str("status"), reply.obj("permissions"))),
            if (id != null && language != null) Model(id, language) else null)
    }

    private fun truthy(value: JsonElement?) = value != null && !value.isJsonNull && value != com.google.gson.JsonPrimitive(false)

    /** A status reply means Hex is open. Its listener can still be waiting for setup. */
    private fun disabledReason(listenerStatus: String?, permissions: JsonObject?): String {
        val accessibility = permissions.str("accessibility")
        val microphone = permissions.str("microphone")
        return when {
            accessibility == "needs-settings" -> "Turn on Hex in System Settings → Privacy & Security → Accessibility."
            microphone == "needs-settings" -> if (runtime.mac) "Turn on Hex in System Settings → Privacy & Security → Microphone."
                else "Allow Hex to use the microphone in system settings."
            accessibility == "needs-request" -> "Grant Accessibility access in Hex setup."
            microphone == "needs-request" -> "Allow microphone access in Hex setup."
            accessibility == "needs-restart" || microphone == "needs-restart" -> "Quit and reopen Hex to apply permission changes."
            permissions.bool("transcription_model") == false -> "Set up a transcription model in Hex."
            listenerStatus == "No microphone" -> "Connect a microphone or select one in Hex."
            listenerStatus == "Waiting for setup" -> "Finish dictation setup in Hex."
            else -> "Hex is open. Check its dictation settings."
        }
    }

    private fun runCli(executable: Path, args: List<String>): JsonObject {
        val result = runtime.run(listOf(executable.toString()) + args, if (args.first() == "status") 2_000 else 12_000)
        val reply = runCatching { json.fromJson(result.output, JsonElement::class.java).asObjectOrNull() }.getOrNull()
        val version = reply.num("version")
        check(version != null && version.isFinite() && version >= 1 && version <= 9_007_199_254_740_991.0 && version % 1.0 == 0.0) {
            "Invalid Hex CLI reply. Update Hex to a build with control CLI support."
        }
        check(result.exitCode == 0 || (reply.str("status") == "error" && reply.str("code") != null && reply.str("message") != null)) {
            "Hex command exited with code ${result.exitCode}."
        }
        return reply!!
    }

    internal fun findExecutable(): Path? {
        val deadline = runtime.nanoTime() + TimeUnit.SECONDS.toNanos(2)
        fun checkDeadline() = check(runtime.nanoTime() < deadline) { "Hex discovery timed out." }
        val standard = when {
            runtime.mac -> listOf(Path.of("/Applications/Hex.app/Contents/MacOS/hex"), Path.of(runtime.home, "Applications/Hex.app/Contents/MacOS/hex"))
            runtime.windows -> runtime.environment["APPDATA"]?.let { root ->
                val directory = Path.of(root, "hex")
                val version = runtime.readVersion(directory.resolve("current-version"))?.trim()
                if (version != null && version.length <= 128 && Regex("^[\\w.-]+$").matches(version) && version !in setOf(".", ".."))
                    listOf(directory.resolve("versions").resolve(version).resolve("hex.exe")) else emptyList()
            }.orEmpty()
            else -> listOf(Path.of(runtime.home, ".local/bin/hex"), Path.of("/usr/bin/hex"), Path.of("/usr/local/bin/hex"))
        }
        val name = if (runtime.windows) "hex.exe" else "hex"
        val paths = runtime.environment["PATH"].orEmpty().split(if (runtime.windows) ';' else ':')
            .filter(String::isNotEmpty).map(Path::of).filter(Path::isAbsolute).map { it.resolve(name) }
        for (candidate in (standard + paths).distinct()) {
            checkDeadline()
            val exists = runCatching { runtime.isExecutable(candidate) }.getOrDefault(false)
            checkDeadline()
            if (exists) return candidate
        }
        checkDeadline()
        return null
    }

    private companion object { const val MAX_WATCH_FAILURES = 5 }

    override fun close() { disposed = true; generation.incrementAndGet(); scheduler.shutdownNow(); api.close() }

    internal open class Runtime(os: String = System.getProperty("os.name"), val home: String = System.getProperty("user.home"),
                                val environment: Map<String, String> = System.getenv()) {
        val windows = os.lowercase().contains("windows")
        val mac = os.lowercase().contains("mac")
        open fun nanoTime(): Long = System.nanoTime()
        open fun isExecutable(path: Path) = Files.isRegularFile(path) && (windows || Files.isExecutable(path))
        open fun readVersion(path: Path): String? = runCatching {
            Files.newInputStream(path).use { it.readNBytes(130).toString(Charsets.UTF_8) }
        }.getOrNull()
        open fun readLocalApi(path: Path): String = Files.newInputStream(path).use { it.readNBytes(64 * 1024).toString(Charsets.UTF_8) }
        open fun startHelper(executable: Path): Process =
            ProcessBuilder(executable.toString(), "service", "--embedded").redirectError(ProcessBuilder.Redirect.DISCARD).start()
        open fun run(command: List<String>, timeoutMs: Long): HandyIntegration.CommandResult {
            val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
            val process = ProcessBuilder(command).start()
            process.outputStream.close()
            val output = CompletableFuture.supplyAsync { process.inputStream.use {
                val bytes = it.readNBytes(1024 * 1024 + 1)
                check(bytes.size <= 1024 * 1024) { "Hex command output exceeded the safety limit." }
                bytes.toString(Charsets.UTF_8)
            } }
            val errors = CompletableFuture.runAsync { process.errorStream.use { it.transferTo(java.io.OutputStream.nullOutputStream()) } }
            try {
                check(process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)) { "Hex command timed out." }
                val remaining = deadline - System.nanoTime()
                check(remaining > 0) { "Hex command timed out." }
                return HandyIntegration.CommandResult(process.exitValue(), output.get(remaining, TimeUnit.NANOSECONDS))
            } finally {
                if (process.isAlive) process.destroyForcibly()
                process.inputStream.close(); process.errorStream.close()
                output.cancel(true); errors.cancel(true)
            }
        }
    }
}
