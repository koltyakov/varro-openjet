package varro.server

import com.google.gson.JsonObject
import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.execution.process.CapturingProcessHandler
import varro.protocol.*

internal data class ProcessSample(val pid: Long, val ppid: Long, val state: String, val ageMs: Long, val cpuMs: Long, val command: String)

/** Inspect command lines only after proving the shell belongs to the local server. */
internal fun sampleBackgroundTree(pid: Long, server: Long?): List<ProcessSample>? {
    if (server == null || server <= 1 || pid <= 1 || pid == server || System.getProperty("os.name").startsWith("Windows")) return null
    val root = ProcessHandle.of(pid).orElse(null) ?: return null
    fun owned() = generateSequence(root) { it.parent().orElse(null) }.drop(1).take(32).any { it.pid() == server }
    if (!owned()) return null
    val tree = listOf(root) + root.descendants().use { it.limit(64).toList() }
    if (tree.size > 64) return null
    val ids = tree.map { it.pid() }
    val ps = CapturingProcessHandler(GeneralCommandLine("/bin/ps", "-ww", "-p", ids.joinToString(","),
        "-o", "pid=,ppid=,stat=,etime=,time=,args=")).runProcess(2000)
    if (ps.exitCode != 0 || ps.isTimeout || !owned()) return null
    val samples = ps.stdout.lines().filter { it.isNotBlank() }.map { line ->
        val fields = line.trim().split(Regex("\\s+"), limit = 6)
        if (fields.size != 6) return null
        ProcessSample(fields[0].toLongOrNull() ?: return null, fields[1].toLongOrNull() ?: return null, fields[2],
            psDuration(fields[3]) ?: return null, psDuration(fields[4]) ?: return null, fields[5].take(300))
    }
    return samples.takeIf { it.map { p -> p.pid }.toSet() == ids.toSet() &&
        it.all { p -> p.pid == pid || p.ppid in ids } && tree.all { p -> p.isAlive } }
}

private val duration = Regex("(?:(\\d+)-)?(?:(\\d+):)?(\\d+):(\\d+(?:[.,]\\d+)?)")
internal fun psDuration(value: String): Long? {
    val parts = duration.matchEntire(value)?.groupValues ?: return null
    val seconds = parts[4].replace(',', '.').toDoubleOrNull() ?: return null
    return (((parts[1].toLongOrNull() ?: 0) * 86400 + (parts[2].toLongOrNull() ?: 0) * 3600 +
        (parts[3].toLongOrNull() ?: return null) * 60 + seconds) * 1000).toLong()
}

internal data class BackgroundProbe(val sample: JsonObject?, val evidence: JsonObject? = null,
    val active: Boolean = false, val baseline: Boolean = false) {
    companion object {
        const val MIN_QUIET_MS = 240_000L

        fun compare(tree: List<ProcessSample>, size: Long, tail: String, saved: JsonObject?, now: Long): BackgroundProbe {
            val cpu = tree.sumOf { it.cpuMs }
            val pids = tree.map { it.pid }.sorted().joinToString(",")
            val previous = saved?.takeIf { it.str("pids") != null &&
                listOf("at", "quietSince", "quietCpuMs", "outputSize", "cpuMs").all { key -> it.long(key) != null } }
            var since = previous.long("quietSince") ?: now
            val delta = cpu - (previous.long("cpuMs") ?: cpu)
            var quietCpu = (previous.long("quietCpuMs") ?: 0) + delta
            fun quiet(cpuMs: Long, age: Long) = cpuMs in 0..maxOf(1000L, age / 100)
            val active = previous != null && (size != previous.long("outputSize") || pids != previous.str("pids") ||
                delta < 0 || !quiet(quietCpu, now - since))
            val age = tree.minOf { it.ageMs }
            val lifetimeQuiet = age >= MIN_QUIET_MS && quiet(cpu, age)
            if (active) { since = now; quietCpu = 0 }
            else if (lifetimeQuiet && now - age < since) { since = now - age; quietCpu = cpu }
            val sample = Json.obj("at" to now, "quietSince" to since, "quietCpuMs" to quietCpu,
                "outputSize" to size, "cpuMs" to cpu, "pids" to pids)
            val evidence = if (now - since < MIN_QUIET_MS) null else Json.obj("quietSeconds" to (now - since) / 1000,
                "quietCpuSeconds" to Math.round(quietCpu / 100.0) / 10.0, "outputBytes" to size, "outputTail" to tail,
                "processTree" to tree.map { Json.obj("pid" to it.pid, "ppid" to it.ppid, "state" to it.state,
                    "ageSeconds" to it.ageMs / 1000, "cpuSeconds" to Math.round(it.cpuMs / 100.0) / 10.0, "command" to it.command) })
            return BackgroundProbe(sample, evidence, active, baseline = previous == null && !lifetimeQuiet)
        }
    }
}
