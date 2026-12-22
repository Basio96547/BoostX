package com.example.boostx.capture

import com.example.boostx.Voicing
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.log10
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * The software multiband density stage that stands in for the platform MBC in capture mode.
 *
 * Two properties matter. Below its threshold it must be transparent apart from the platform's
 * own post-gain — including right at the crossover frequencies, where a badly built split
 * leaves a notch or a bump. And above it, it has to actually compress, linked across channels.
 */
class MultibandCompressorTest {

    private companion object {
        const val RATE = 48000
        const val CHANNELS = 2
        const val FRAMES = 24000
        const val SETTLED = 12000
    }

    private fun stereoTone(hz: Double, left: Double, right: Double = left): FloatArray {
        val buffer = FloatArray(FRAMES * CHANNELS)
        for (frame in 0 until FRAMES) {
            val s = sin(2.0 * PI * hz * frame / RATE)
            buffer[frame * CHANNELS] = (left * s).toFloat()
            buffer[frame * CHANNELS + 1] = (right * s).toFloat()
        }
        return buffer
    }

    private fun rms(buffer: FloatArray, channel: Int): Float {
        var sum = 0.0
        for (frame in SETTLED until FRAMES) {
            val v = buffer[frame * CHANNELS + channel].toDouble()
            sum += v * v
        }
        return sqrt(sum / (FRAMES - SETTLED)).toFloat()
    }

    private fun gainDb(input: FloatArray, output: FloatArray, channel: Int = 0): Float =
        20f * log10(rms(output, channel) / rms(input, channel))

    @Test
    fun `below threshold the split is flat and carries only the post-gain`() {
        val density = 0.3f
        val postGainDb = Voicing.mbcBand(0, density).postGainDb

        // Band centres and both crossover frequencies.
        for (hz in listOf(60.0, 200.0, 700.0, 2000.0, 6000.0, 12000.0)) {
            val compressor = MultibandCompressor(RATE, CHANNELS).apply { configure(density) }
            val input = stereoTone(hz, 0.003)
            val output = input.copyOf()

            compressor.process(output, FRAMES)

            assertEquals("$hz Hz", postGainDb, gainDb(input, output), 0.1f)
        }
    }

    @Test
    fun `loud material is compressed`() {
        val compressor = MultibandCompressor(RATE, CHANNELS).apply { configure(0.9f) }
        val input = stereoTone(1000.0, 0.5)
        val output = input.copyOf()

        compressor.process(output, FRAMES)

        val change = gainDb(input, output)
        assertTrue("a −6 dBFS tone at density 0.9 should lose well over 6 dB, lost ${-change}", change < -6f)
    }

    /** One gain per band for both channels — compression must not pull the image sideways. */
    @Test
    fun `compression is stereo-linked`() {
        val compressor = MultibandCompressor(RATE, CHANNELS).apply { configure(0.9f) }
        val output = stereoTone(1000.0, left = 0.5, right = 0.25)

        compressor.process(output, FRAMES)

        assertEquals("right/left ratio", 0.5f, rms(output, 1) / rms(output, 0), 0.01f)
    }

    @Test
    fun `zero density switches the stage off`() {
        val compressor = MultibandCompressor(RATE, CHANNELS)
        assertFalse(compressor.active)
        compressor.configure(0.3f)
        assertTrue(compressor.active)
        compressor.configure(0f)
        assertFalse(compressor.active)
    }
}
