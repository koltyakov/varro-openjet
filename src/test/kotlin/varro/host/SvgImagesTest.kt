package varro.host

import org.junit.Assert.*
import org.junit.Test
import java.util.Base64

class SvgImagesTest {
    private val ns = """xmlns="http://www.w3.org/2000/svg""""

    @Test fun `standalone vectors pass through unchanged after an optional prolog`() {
        for (svg in listOf("<svg $ns/>", "\uFEFF<svg $ns/>", "  <?xml version=\"1.0\"?>\n<!-- a > b -->\n<!DOCTYPE svg PUBLIC \"x\" \"y\">\n<svg width=\"1\" $ns></svg>",
            "<svg xmlns = 'http://www.w3.org/2000/svg'></svg>")) {
            val url = SvgImages.dataUrl(svg.toByteArray())!!
            assertTrue(url.startsWith("data:image/svg+xml;base64,"))
            assertEquals(svg, String(Base64.getDecoder().decode(url.substringAfter(','))))
        }
    }

    @Test fun `other markup custom entities broken text and oversized files are rejected`() {
        for (text in listOf("", "<html><svg $ns/></html>", "<svg></svg>", "<svgx $ns/>", "<?xml", "<!-- <svg $ns/>",
            "<!DOCTYPE svg [<!ENTITY a \"b\">]><svg $ns/>", "text")) assertNull(text, SvgImages.dataUrl(text.toByteArray()))
        assertNull(SvgImages.dataUrl("<svg $ns/>".toByteArray() + 0xff.toByte()))
        val full = "<svg $ns>".toByteArray()
        assertNotNull(SvgImages.dataUrl(full + ByteArray(ImageThumbnails.MAX_OUTPUT_BYTES - full.size) { ' '.code.toByte() }))
        assertNull(SvgImages.dataUrl(full + ByteArray(ImageThumbnails.MAX_OUTPUT_BYTES - full.size + 1) { ' '.code.toByte() }))
    }
}
