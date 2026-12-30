package varro.host

import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class HexPhrasesTest {
    private val clips = mutableListOf<ByteArray>()
    private val phrases = HexPhrases(RATE.toDouble(), clips::add)
    private fun push(seconds: Double, volume: Float = 0f) = phrases.push(FloatArray(Math.round(seconds * RATE).toInt()) { volume })
    private fun seconds(clip: ByteArray) = (clip.size - 44) / 2.0 / RATE

    @Test fun `starts transcription after 600 ms of quiet and ignores clicks`() {
        push(2.0); push(2.0, 0.006f); push(0.04, 0.6f); push(1.5, 0.006f); push(0.6, 0.2f); push(0.58, 0.006f)
        assertEquals(0, clips.size)
        push(0.02, 0.006f)
        // Retain 300 ms before speech and 200 ms after, without the long pause.
        assertEquals(1.1, seconds(clips.single()), 0.0)
        push(4.0); phrases.finish()
        assertEquals(1, clips.size)
    }

    @Test fun `does not restart the pause for isolated clicks or a rise in background noise`() {
        push(0.6, 0.0005f); push(0.6, 0.1f); push(0.42, 0.005f); push(0.04, 0.15f); push(0.14, 0.005f)
        assertEquals(1, clips.size)
        push(4.0, 0.005f); phrases.finish()
        assertEquals(1, clips.size)
    }

    @Test fun `keeps soft speech that resumes just before the pause ends`() {
        push(0.6, 0.0005f); push(0.6, 0.04f); push(0.58, 0.0005f); push(0.4, 0.008f)
        assertEquals(0, clips.size)
        push(0.6, 0.0005f)
        assertEquals(2.08, seconds(clips.single()), 0.0)
    }

    @Test fun `keeps a breath within a phrase and flushes the last incomplete frame on stop`() {
        push(0.4, 0.1f); push(0.5); push(0.5, 0.2f); push(1.0)
        assertEquals(1.6, seconds(clips.single()), 0.0)
        val more = FloatArray(4001) { -0.5f }
        for (i in more.indices step 127) phrases.push(more.copyOfRange(i, minOf(i + 127, more.size)))
        phrases.finish(); phrases.finish()
        assertEquals(2, clips.size)
        val wav = ByteBuffer.wrap(clips[1]).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals("RIFF", String(clips[1], 0, 4)); assertEquals("WAVEfmt ", String(clips[1], 8, 8)); assertEquals("data", String(clips[1], 36, 4))
        assertEquals(clips[1].size - 8, wav.getInt(4))
        assertEquals(listOf<Short>(1, 1), listOf(wav.getShort(20), wav.getShort(22)))
        assertEquals(RATE, wav.getInt(24)); assertEquals(RATE * 2, wav.getInt(28)); assertEquals(16.toShort(), wav.getShort(34))
        assertEquals((4800 + more.size) * 2, wav.getInt(40))
        assertEquals((-16384).toShort(), wav.getShort(clips[1].size - 2))
    }

    @Test fun `splits long speech at a quiet moment and preserves all following samples`() {
        push(22.0, 0.2f); push(0.02); push(4.0, 0.2f); phrases.finish()
        assertEquals(listOf(22.02, 4.0), clips.map(::seconds))
    }

    @Test fun `clamps loud samples and survives invalid ones`() {
        phrases.push(FloatArray(RATE / 2) { 2f }); phrases.push(floatArrayOf(-2f, Float.NaN)); phrases.finish()
        val wav = ByteBuffer.wrap(clips.single()).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(listOf(Short.MAX_VALUE, Short.MIN_VALUE, 0.toShort()), listOf(6, 4, 2).map { wav.getShort(clips[0].size - it) })
    }

    private companion object { const val RATE = 16_000 }
}
