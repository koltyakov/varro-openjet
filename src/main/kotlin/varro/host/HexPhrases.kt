package varro.host

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Splits microphone audio into phrases, as WAV files, by comparing 20 ms frames with the quietest
 * recent room noise. Port of `src/extension/hex-phrases.ts`. Callers serialize access.
 */
internal class HexPhrases(sampleRate: Double, private val emit: (ByteArray) -> Unit) {
    init {
        check(sampleRate % 1.0 == 0.0 && sampleRate in 8_000.0..192_000.0) { "Unsupported Hex microphone sample rate." }
    }
    private val rate = sampleRate.toInt()
    private val frameSize = Math.round(sampleRate / FRAMES_PER_SECOND).toInt()
    private val samples = FloatArray(MAX_FRAMES * frameSize)
    private val levels = FloatArray(MAX_FRAMES)
    private val room = ArrayDeque<Double>()
    private var length = 0
    private var voiceEnd = 0
    private var speechLevel = 0.0
    private var burst = 0

    fun push(chunk: FloatArray) {
        var offset = 0
        while (offset < chunk.size) {
            val count = min(frameSize - length % frameSize, chunk.size - offset)
            chunk.copyInto(samples, length, offset, offset + count)
            length += count
            offset += count
            if (length % frameSize == 0) frame()
        }
    }

    fun finish() { if (voiceEnd > 0) settle(length) }

    private fun frame() {
        var energy = 0.0
        for (i in length - frameSize until length) energy += samples[i].toDouble() * samples[i]
        val level = sqrt(energy / frameSize)
        val frames = length / frameSize
        levels[frames - 1] = level.toFloat()
        // Ignore zero-filled buffers while the microphone opens. A click alone
        // shouldn't start a phrase, and a breath shouldn't end one.
        if (level > 0.0001) room.addLast(level)
        if (room.size > 3 * FRAMES_PER_SECOND) room.removeFirst()
        // A low hum after loud speech can exceed the old room threshold for three
        // seconds. Compare with recent speech too, capping the influence of peaks.
        val roomThreshold = min(0.02, max(0.003, (room.minOrNull() ?: Double.POSITIVE_INFINITY) * 3))
        val voice = level > max(roomThreshold, speechLevel * 0.08)
        burst = (burst + if (voice) 1 else -1).coerceIn(0, MIN_VOICE)
        // After a gap, require speech again before moving the boundary past a click.
        val continuing = voiceEnd > 0 && frames - voiceEnd <= TAIL
        if (voice && (continuing || burst >= MIN_VOICE)) {
            voiceEnd = frames
            speechLevel += (min(level, 0.1) - speechLevel) * 0.1
        }
        if (voiceEnd == 0) drop(frames - LEAD - burst)
        else if (frames - voiceEnd >= PAUSE && burst == 0) {
            // The pause is a fresher sample of the room than the previous phrase.
            while (room.size > PAUSE) room.removeFirst()
            settle((voiceEnd + TAIL) * frameSize)
        } else if (frames == MAX_FRAMES) {
            // Bound uninterrupted speech, carrying the audio after the cut forward.
            var cut = frames - 1
            for (i in frames - 5 * FRAMES_PER_SECOND until frames) if (levels[i] < levels[cut]) cut = i
            settle((cut + 1) * frameSize)
        }
    }

    private fun drop(frames: Int) {
        if (frames <= 0) return
        val count = frames * frameSize
        samples.copyInto(samples, 0, count, length)
        levels.copyInto(levels, 0, frames, length / frameSize)
        length -= count
        voiceEnd = max(0, voiceEnd - frames)
    }

    private fun settle(count: Int) {
        val wav = ByteBuffer.allocate(44 + count * 2).order(ByteOrder.LITTLE_ENDIAN)
        wav.put("RIFF".toByteArray()).putInt(36 + count * 2).put("WAVEfmt ".toByteArray()).putInt(16)
            .putShort(1).putShort(1).putInt(rate).putInt(rate * 2).putShort(2).putShort(16)
            .put("data".toByteArray()).putInt(count * 2)
        for (i in 0 until count) wav.putShort(Math.round(samples[i] * 32768.0).coerceIn(-32768, 32767).toShort())
        emit(wav.array())
        burst = 0
        speechLevel = 0.0
        if (count == length) {
            length = 0
            voiceEnd = 0
            return
        }
        drop(count / frameSize)
        if (voiceEnd == 0) drop(length / frameSize - LEAD)
    }

    private companion object {
        const val FRAMES_PER_SECOND = 50
        const val LEAD = 15
        const val TAIL = 10
        const val PAUSE = 30 // 600 ms leaves time for Hex to transcribe before the next phrase.
        const val MAX_FRAMES = 25 * FRAMES_PER_SECOND
        const val MIN_VOICE = 5
    }
}
