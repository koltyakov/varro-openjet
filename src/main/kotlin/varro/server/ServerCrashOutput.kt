package varro.server

/** Only completed, credential-filtered stderr lines from the last ten seconds can explain an exit. */
internal class ServerCrashOutput(private val clock: () -> Long = System::currentTimeMillis) {
    private data class Line(val text: String, val at: Long)
    private val lines = ArrayDeque<Line>()
    private var length = 0

    @Synchronized fun write(text: String) {
        val now = clock()
        for (raw in text.lineSequence()) {
            val line = raw.replace(ANSI, "").trim()
            if (line.isEmpty() || line.startsWith("server password") || FRAME.containsMatchIn(line)) continue
            lines.addLast(Line(line, now))
            length += line.length
            while (length > 16_384 || lines.size > 256) length -= lines.removeFirst().text.length
        }
    }

    @Synchronized fun reason(): String? {
        val recent = lines.filter { clock() - it.at in 0..10_000 }
        val line = (recent.lastOrNull { ERROR.containsMatchIn(it.text) } ?: recent.lastOrNull())?.text ?: return null
        return line.replace(URL, "[URL]").replace(AUTH, "$1 [redacted]").replace(SECRET, "$1=[redacted]").take(300)
    }

    private companion object {
        val ANSI = Regex("\\u001b\\[[0-?]*[ -/]*[@-~]")
        val FRAME = Regex("""^(?:at\s|\d+:\s+0x)""")
        val ERROR = Regex("""(?i)\b(?:panic|fatal|exception|segmentation fault|out of memory)\b|error\b""")
        val AUTH = Regex("""(?i)\b(Bearer|Basic)\s+[^\s"'`,;<>]+""")
        val SECRET = Regex("""(?i)\b(authorization|x-api-key|api[_-]?key|(?:access|refresh|id)[_-]?token|token|client[_-]?secret|password|secret|cookie|signature|credential|oauth[_-]?code)["']?\s*[:=]\s*(?:"[^"\n]*(?:"|$)|'[^'\n]*(?:'|$)|[^\s,;\n`]+)""")
        val URL = Regex("""(?i)https?://[^\s<>`"'()\[\]]+""")
    }
}
