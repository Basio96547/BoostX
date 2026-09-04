package com.example.boostx.ai

import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * WAV header arithmetic. Getting a size field wrong yields a file that some players open and
 * others reject, which is a miserable bug to chase from a user report — so the header is read
 * back field by field here rather than trusted.
 */
class WavWriterTest {

    @get:Rule
    val folder = TemporaryFolder()

    private fun header(file: File): ByteBuffer =
        ByteBuffer.wrap(file.readBytes(), 0, 44).order(ByteOrder.LITTLE_ENDIAN)

    @Test
    fun `header describes 16 kHz mono 16-bit pcm`() {
        val file = folder.newFile("out.wav")
        WavWriter(file).use { it.write(FloatArray(1000)) }

        val head = header(file)
        assertEquals("RIFF", String(file.readBytes(), 0, 4, Charsets.US_ASCII))
        assertEquals("WAVE", String(file.readBytes(), 8, 4, Charsets.US_ASCII))

        head.position(16)
        assertEquals("fmt chunk size", 16, head.int)
        assertEquals("format tag (1 = PCM)", 1, head.short.toInt())
        assertEquals("channels", 1, head.short.toInt())
        assertEquals("sample rate", 16000, head.int)
        assertEquals("byte rate", 32000, head.int)
        assertEquals("block align", 2, head.short.toInt())
        assertEquals("bits per sample", 16, head.short.toInt())
    }

    @Test
    fun `sizes match the audio written`() {
        val samples = 12_345
        val file = folder.newFile("sizes.wav")
        WavWriter(file).use { it.write(FloatArray(samples)) }

        assertEquals(44L + samples * 2, file.length())

        val head = header(file)
        head.position(4)
        assertEquals("RIFF size", 36 + samples * 2, head.int)
        head.position(40)
        assertEquals("data size", samples * 2, head.int)
    }

    @Test
    fun `samples round-trip through 16-bit quantisation`() {
        val file = folder.newFile("values.wav")
        val input = floatArrayOf(0f, 0.5f, -0.5f, 1f, -1f)
        WavWriter(file).use { it.write(input) }

        val body = ByteBuffer.wrap(file.readBytes(), 44, input.size * 2)
            .order(ByteOrder.LITTLE_ENDIAN)
            .asShortBuffer()

        assertEquals(0, body.get(0).toInt())
        assertEquals(16384, body.get(1).toInt())
        assertEquals(-16384, body.get(2).toInt())
        assertEquals(32767, body.get(3).toInt())
        assertEquals(-32767, body.get(4).toInt())
    }

    /**
     * Out-of-range input must clamp. Letting it wrap would turn a peak into full-scale noise
     * of the opposite sign — a click, not a compression artefact.
     */
    @Test
    fun `out of range input clamps instead of wrapping`() {
        val file = folder.newFile("clamp.wav")
        WavWriter(file).use { it.write(floatArrayOf(4f, -4f)) }

        val body = ByteBuffer.wrap(file.readBytes(), 44, 4)
            .order(ByteOrder.LITTLE_ENDIAN)
            .asShortBuffer()

        assertEquals(32767, body.get(0).toInt())
        assertEquals(-32767, body.get(1).toInt())
    }
}
