package com.bydassistantng.audio

/**
 * Turns the microphone's 16 kHz audio into 24 kHz, the one rate every live model behind OpenRouter takes (some take nothing
 * else). 16-bit little-endian mono in and out, three samples for every two, by straight-line interpolation: plenty for speech
 * that a model is going to listen to, and cheap enough to run on every chunk.
 *
 * It keeps its place between chunks (the last sample and how far past it the next output falls), so a stream cut into chunks
 * of any size comes out the same as if it had been converted in one piece. [reset] starts a new stream.
 */
class Pcm16kTo24k {
    // The last sample of the previous chunk, which the first outputs of the next one are interpolated from.
    private var last = 0

    // Where the next output falls, in thirds of an input sample, counted from [last] (so 3 is the chunk's first sample).
    private var position = FIRST_SAMPLE

    fun reset() {
        last = 0
        position = FIRST_SAMPLE
    }

    fun convert(input: ByteArray): ByteArray {
        val count = input.size / 2
        if (count == 0) return ByteArray(0)
        // s(0) is the sample kept from before, s(1)..s(count) are this chunk's.
        fun sample(index: Int): Int = if (index == 0) last else {
            val at = (index - 1) * 2
            (input[at].toInt() and 0xFF) or (input[at + 1].toInt() shl 8)
        }
        val out = ByteArray((count * 3 / 2 + 2) * 2)
        var written = 0
        while (true) {
            val index = position / 3
            val fraction = position % 3
            // An output between two samples needs the later one too; stop when it is not in this chunk yet.
            if (index + (if (fraction == 0) 0 else 1) > count) break
            val value = if (fraction == 0) sample(index) else (sample(index) * (3 - fraction) + sample(index + 1) * fraction) / 3
            out[written++] = value.toByte()
            out[written++] = (value shr 8).toByte()
            position += 2
        }
        last = sample(count)
        position -= count * 3
        return if (written == out.size) out else out.copyOf(written)
    }

    private companion object {
        const val FIRST_SAMPLE = 3
    }
}
