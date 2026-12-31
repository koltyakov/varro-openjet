package varro.host

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.diagnostic.logger
import varro.protocol.*
import varro.server.ParsedServerEvent
import java.text.NumberFormat
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Locale
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Opt-in total of the tokens used today, read from the local OpenCode database. Widgets tick it every
 * second, so a new day is noticed even after the computer slept through midnight.
 */
internal class DailyUsage(
    private val read: (now: Long, checkCancelled: () -> Unit) -> UsageReport.Today?,
    private val clock: () -> Long = System::currentTimeMillis,
    private val execute: (() -> Unit) -> Unit = { task -> ApplicationManager.getApplication().executeOnPooledThread(Runnable { task() }) },
) : AutoCloseable {
    data class Display(val text: String = "", val tooltip: String = "")

    private var active = false
    private var closed = false
    private var day = today()
    private var usage: UsageReport.Today? = null
    private var updatedAt: Long? = null
    private var error: String? = null
    /** Set to cancel the read in progress. */
    private var reading: AtomicBoolean? = null
    private var refreshWanted = false
    private var lastReadAt: Long? = null

    @Synchronized fun tick(enabled: Boolean): Display {
        if (!enabled || closed) {
            if (active) deactivate()
            return Display()
        }
        if (!active) { active = true; refreshWanted = true }
        checkDay()
        val now = clock()
        if (refreshWanted && reading == null && lastReadAt.let { it == null || now - it !in 0 until REFRESH_INTERVAL_MS }) refresh(now)
        return render()
    }

    @Synchronized fun event(event: ParsedServerEvent) {
        if (active && !event.sequenceOnly && finishesResponse(event)) refreshWanted = true
    }

    @Synchronized override fun close() { closed = true; deactivate() }

    private fun deactivate() {
        active = false
        reading?.set(true)
        reading = null
        refreshWanted = false
        error = null
    }

    private fun today(): LocalDate = Instant.ofEpochMilli(clock()).atZone(ZoneId.systemDefault()).toLocalDate()

    private fun checkDay() {
        val today = today()
        if (today == day) return
        day = today
        if (usage != null) usage = UsageReport.Today(0, emptyList())
        updatedAt = null
        refreshWanted = true
    }

    private fun refresh(now: Long) {
        val cancelled = AtomicBoolean()
        val startedDay = day
        reading = cancelled
        refreshWanted = false
        lastReadAt = now
        execute {
            val result = runCatching { read(now) { if (cancelled.get()) throw CancellationException("Usage read cancelled") } }
            synchronized(this) {
                if (reading !== cancelled) return@synchronized
                reading = null
                checkDay()
                result.onSuccess {
                    // A read that crossed midnight counted the previous day. checkDay() asked for another one.
                    if (day == startedDay) { usage = it; updatedAt = clock(); error = null }
                }.onFailure {
                    val message = it.message ?: it.javaClass.simpleName
                    if (message != error) logger<DailyUsage>().warn("Could not refresh today's token usage: $message")
                    error = message
                }
            }
        }
    }

    private fun render(): Display {
        val usage = usage
        if (usage == null && error == null) return Display()
        val lines = mutableListOf<String>()
        if (usage != null) {
            lines += "Tokens used today: ${NumberFormat.getIntegerInstance().format(usage.total)}"
            usage.providers.mapTo(lines) { (name, total) -> "$name: ${UsageReport.formatTokens(total)}" }
            lines += ""
        }
        updatedAt?.let {
            lines += "Updated at ${Instant.ofEpochMilli(it).atZone(ZoneId.systemDefault()).format(DateTimeFormatter.ofLocalizedTime(FormatStyle.SHORT))}"
        }
        error?.let { lines += "Could not refresh: $it" }
        lines += "Click to open the usage report"
        return Display(if (usage != null) compact(usage.total) else "⚠ Tokens", lines.joinToString("\n"))
    }

    companion object {
        private const val REFRESH_INTERVAL_MS = 30_000L

        /** Whole units keep the widget short. The tooltip has the exact total. */
        internal fun compact(value: Long): String {
            val unit = generateSequence(1L) { it * 1000 }.first { value / it < 1000 || it >= 1_000_000_000_000 }
            // Java formats 999,999 as 1000K instead of 1M.
            val rounded = if (value + unit / 2 >= unit * 1000) unit * 1000 else value
            return NumberFormat.getCompactNumberInstance(Locale.US, NumberFormat.Style.SHORT)
                .apply { roundingMode = java.math.RoundingMode.HALF_UP }.format(rounded)
        }

        /** Steps and compactions record usage as they finish, before a long turn goes idle. */
        internal fun finishesResponse(event: ParsedServerEvent): Boolean = when (event.type) {
            "session.idle", "session.compacted", "session.next.step.ended", "session.next.compaction.ended" -> true
            "session.status" -> event.properties.obj("status").str("type") == "idle"
            "message.updated" -> event.properties.obj("info").let { it.str("role") == "assistant" && it.obj("time").num("completed") != null }
            else -> false
        }
    }
}
