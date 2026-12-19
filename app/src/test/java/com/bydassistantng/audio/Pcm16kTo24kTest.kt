package com.bydassistantng.audio

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

class Pcm16kTo24kTest {
    private fun pcm(vararg samples: Int): ByteArray = ByteArray(samples.size * 2).also { bytes ->
        samples.forEachIndexed { i, s ->
            bytes[i * 2] = s.toByte()
            bytes[i * 2 + 1] = (s shr 8).toByte()
        }
    }

    private fun samples(bytes: ByteArray): List<Int> =
        (0 until bytes.size / 2).map { (bytes[it * 2].toInt() and 0xFF) or (bytes[it * 2 + 1].toInt() shl 8) }

    @Test
    fun threeSamplesComeOutForEveryTwoWithTheOnesBetweenOnTheLine() {
        // 0, 300, 600, 900 at 16 kHz is a straight line: at 24 kHz it is the same line in steps of 200.
        val out = samples(Pcm16kTo24k().convert(pcm(0, 300, 600, 900)))
        assertEquals(listOf(0, 200, 400, 600, 800), out)
    }

    @Test
    fun aStreamCutIntoChunksComesOutAsItWouldInOnePiece() {
        val input = IntArray(1600) { (8000 * sin(2 * PI * 440 * it / 16_000)).toInt() }
        val whole = Pcm16kTo24k().convert(pcm(*input))
        val chunked = Pcm16kTo24k()
        // Odd and even chunk sizes, a single sample, and the 20 ms the microphone delivers.
        val pieces = listOf(1, 2, 3, 320, 7, 320, 320, 5, 622).also { assertEquals(input.size, it.sum()) }
        var at = 0
        val joined = pieces.flatMap { size ->
            chunked.convert(pcm(*input.copyOfRange(at, at + size))).toList().also { at += size }
        }
        assertArrayEquals(whole, joined.toByteArray())
        // One and a half times as many samples, give or take the last one, which waits for the sample after it.
        assertTrue(abs(samples(whole).size - input.size * 3 / 2) <= 1)
    }

    @Test
    fun silenceStaysSilenceAndALevelStaysLevelNegativeIncluded() {
        assertTrue(Pcm16kTo24k().convert(ByteArray(640)).all { it == 0.toByte() })
        assertTrue(samples(Pcm16kTo24k().convert(pcm(*IntArray(100) { -12_345 }))).all { it == -12_345 })
        assertTrue(samples(Pcm16kTo24k().convert(pcm(*IntArray(100) { 32_767 }))).all { it == 32_767 })
    }

    @Test
    fun aNewStreamStartsFromItsOwnFirstSample() {
        val converter = Pcm16kTo24k()
        converter.convert(pcm(1000, 1000, 1000))
        converter.reset()
        assertEquals(0, samples(converter.convert(pcm(0, 0, 0, 0))).sum())
        assertEquals(0, Pcm16kTo24k().convert(ByteArray(0)).size)
        // A stray odd byte is not half a sample.
        assertEquals(listOf(500), samples(Pcm16kTo24k().convert(pcm(500) + 1.toByte())))
    }
}
