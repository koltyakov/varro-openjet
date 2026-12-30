package varro.host

import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.util.Base64

/**
 * Bounded, standalone SVG for an `<img>` source. Browsers disable scripts, interaction and external
 * resources there, so this markup must never be inserted into a document. ImageIO has no SVG
 * decoder, so the original vector is passed through instead of a thumbnail.
 *
 * Port of `svg-images.ts`.
 */
internal object SvgImages {
    private val doctype = Regex("^<!doctype\\s", RegexOption.IGNORE_CASE)
    /** Images require the namespace, unlike SVG embedded in HTML. */
    private val root = Regex("^<svg\\s[^>]*\\bxmlns\\s*=\\s*[\"']http://www\\.w3\\.org/2000/svg[\"']")

    fun dataUrl(bytes: ByteArray): String? {
        if (bytes.isEmpty() || bytes.size > ImageThumbnails.MAX_OUTPUT_BYTES) return null
        // The decoder keeps a byte order mark, which the browser accepts before the prolog.
        var text = try { Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString().removePrefix("\uFEFF").trimStart() }
            catch (_: CharacterCodingException) { return null }
        // A DOCTYPE with an internal subset leaves its declarations behind and is rejected below,
        // which also excludes custom entity expansion.
        while (true) {
            val end = when {
                text.startsWith("<?") -> "?>"
                text.startsWith("<!--") -> "-->"
                doctype.containsMatchIn(text) -> ">"
                else -> break
            }
            val index = text.indexOf(end)
            if (index < 0) return null
            text = text.substring(index + end.length).trimStart()
        }
        if (!root.containsMatchIn(text)) return null
        return "data:image/svg+xml;base64," + Base64.getEncoder().encodeToString(bytes)
    }
}
