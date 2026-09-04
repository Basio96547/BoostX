package com.example.boostx.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Rate conversion, tested where it actually goes wrong.
 *
 * The interesting failure is not "the audio sounds off" — it is *drift*. A cubic interpolator
 * needs samples ahead of its read position, so a block-based implementation is constantly
 * tempted to drop the ones it cannot yet resolve. Each dropped pair is inaudible on its own;
 * a few hundred of them across a file is a pitch shift and a length mismatch. Hence the
 * ragged-block tests below, which count samples rather than listen to them.
 */
class ResamplerTest {

    private fun sine(count: Int, hz: Double, rate: Int, amplitude: Double = 0.5) =
        FloatArray(count) { n -> (amplitude * sin(2.0 * PI * hz * n / rate)).toFloat() }

    private fun rms(values: FloatArray, from: Int = 0): Float {
        var sum = 0.0
        for (i in from until values.size) sum += values[i].toDouble() * values[i]
        return sqrt(sum / (values.size - from)).toFloat()
    }

    @Test
    fun `identity conversion is a pass-through`() {
        val resampler = Resampler(16000, 16000)
        assertTrue(resampler.isIdentity)
        val input = sine(1000, 440.0, 16000)
        val output = resampler.process(input)
        assertEquals(input.size, output.size)
        for (i in input.indices) assertEquals(input[i], output[i], 0f)
    }

    @Test
    fun `48k to 16k produces one third of the samples`() {
        val resampler = Resampler(48000, 16000)
        val input = sine(48000, 440.0, 48000)
        val output = resampler.process(input)
        // Allow a couple of samples for the tail the interpolator cannot resolve yet.
        assertEquals(16000f, output.size.toFloat(), 4f)
    }

    @Test
    fun `passband content survives downsampling`() {
        val resampler = Resampler(48000, 16000)
        // 440 Hz is far below the 7.2 kHz anti-alias cutoff, so amplitude must be preserved.
        val input = sine(48000, 440.0, 48000)
        val output = resampler.process(input)

        val expected = 0.5f / sqrt(2f)
        // Skip the filter's start-up transient before measuring.
        assertEquals(expected, rms(output, from = 500), 0.02f)
    }

    /**
     * The anti-alias filter earning its place. 9 kHz is above the 8 kHz Nyquist of the target
     * rate, so without filtering it would fold to 16 − 9 = 7 kHz: in band, on top of speech,
     * and impossible to remove afterwards.
     *
     * This is the test that condemned the original biquad cascade. Six poles at a cutoff this
     * close to Nyquist reached only ~11 dB here — the aliased tone came through at a tenth of
     * full scale. The windowed-sinc kernel puts 9 kHz well inside its stopband instead.
     */
    @Test
    fun `content above the target nyquist is suppressed rather than folded`() {
        val resampler = Resampler(48000, 16000)
        val input = sine(48000, 9000.0, 48000)
        val output = resampler.process(input)

        // Input RMS is 0.354; 0.004 is roughly −39 dB relative to it.
        val level = rms(output, from = 1000)
        assertTrue("aliased energy was $level, expected near silence", level < 0.004f)
    }

    @Test
    fun `ragged blocks yield the same total as one call`() {
        val input = sine(48000, 440.0, 48000)

        val oneShot = Resampler(48000, 16000).process(input)

        val streamed = ArrayList<Float>(oneShot.size)
        val resampler = Resampler(48000, 16000)
        val blockSizes = intArrayOf(1, 512, 33, 4096, 7, 1000)
        var offset = 0
        var index = 0
        while (offset < input.size) {
            val size = minOf(blockSizes[index++ % blockSizes.size], input.size - offset)
            streamed.addAll(resampler.process(input.copyOfRange(offset, offset + size)).toList())
            offset += size
        }

        assertEquals(oneShot.size, streamed.size)
        for (i in oneShot.indices) {
            assertEquals("sample $i", oneShot[i], streamed[i], 1e-5f)
        }
    }

    /**
     * The cubic cannot resolve its last two source samples and starts one in, so a stream
     * comes up three source samples short — nine output samples at 3×. That is a fixed edge
     * cost, not drift: it does not grow with length, which is what the ragged-block test above
     * actually guards.
     */
    @Test
    fun `upsampling produces proportionally more samples`() {
        val resampler = Resampler(16000, 48000)
        val output = resampler.process(sine(16000, 440.0, 16000))
        assertEquals(48000f, output.size.toFloat(), 12f)
    }

    @Test
    fun `reset clears filter state`() {
        val resampler = Resampler(48000, 16000)
        val input = sine(4800, 440.0, 48000)
        val first = resampler.process(input)
        resampler.reset()
        val second = resampler.process(input)

        assertEquals(first.size, second.size)
        for (i in first.indices) assertEquals("sample $i", first[i], second[i], 0f)
    }
}
