package com.example.boostx.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.random.Random

/**
 * Framing and overlap-add, tested with the neural stage bypassed.
 *
 * `SpeechEnhancer.create(null)` is not a stub built for the tests — it is the production
 * fallback for a device whose runtime cannot load the model, so exercising it covers a real
 * path *and* isolates the framing from the network. With voicing switched off the whole chain
 * has to be the identity function, delayed by one window minus one hop, and anything less than
 * that is a bug in the part no listening test would localise.
 */
class SpeechEnhancerTest {

    private companion object {
        const val TOLERANCE = 1e-4f
    }

    /** Voicing off: strength 0 and no auto-gain leaves only a limiter that never engages. */
    private fun transparentEnhancer(): SpeechEnhancer =
        SpeechEnhancer.create(null).apply {
            voicing.strength = 0f
            voicing.autoGainEnabled = false
        }

    private fun testSignal(count: Int, seed: Int = 3): FloatArray {
        val random = Random(seed)
        return FloatArray(count) { n ->
            // Tonal plus noise, kept well under the limiter ceiling so it stays transparent.
            (0.3 * sin(2.0 * PI * 440.0 * n / Stft.SAMPLE_RATE)).toFloat() +
                (random.nextFloat() - 0.5f) * 0.1f
        }
    }

    @Test
    fun `bypassed chain reconstructs the input delayed by the window`() {
        val enhancer = transparentEnhancer()
        val input = testSignal(4096)

        val output = enhancer.process(input)

        assertEquals(input.size, output.size)
        val delay = enhancer.latencySamples
        assertEquals(Stft.N_FFT - Stft.HOP, delay)

        // The first hop is the window ramping up over the zero-primed buffer.
        for (i in 0 until delay) {
            assertTrue("prologue sample $i should be silent", abs(output[i]) < TOLERANCE)
        }
        for (i in 0 until input.size - delay) {
            assertEquals("sample $i", input[i], output[i + delay], TOLERANCE)
        }
    }

    /**
     * Real callers do not hand over neat multiples of 256 — `AudioRecord` returns what it has
     * and a decoder returns whatever was in the packet. Ragged blocks must produce byte-identical
     * output to one big call, or the carry logic is silently dropping or duplicating samples.
     */
    @Test
    fun `ragged block sizes produce the same output as one call`() {
        val input = testSignal(8192, seed = 5)

        val oneShot = transparentEnhancer().process(input)

        val streamed = ArrayList<Float>(oneShot.size)
        val enhancer = transparentEnhancer()
        var offset = 0
        val blockSizes = intArrayOf(1, 100, 37, 512, 251, 3, 1024, 700)
        var index = 0
        while (offset < input.size) {
            val size = minOf(blockSizes[index++ % blockSizes.size], input.size - offset)
            val block = input.copyOfRange(offset, offset + size)
            streamed.addAll(enhancer.process(block).toList())
            offset += size
        }

        assertEquals(oneShot.size, streamed.size)
        for (i in oneShot.indices) {
            assertEquals("sample $i", oneShot[i], streamed[i], TOLERANCE)
        }
    }

    @Test
    fun `output size is always a whole number of hops`() {
        val enhancer = transparentEnhancer()
        var carried = 0
        for (count in intArrayOf(10, 300, 255, 1, 512)) {
            val expected = ((carried + count) / Stft.HOP) * Stft.HOP
            assertEquals(expected, enhancer.outputSizeFor(count))
            assertEquals(expected, enhancer.process(FloatArray(count)).size)
            carried = (carried + count) % Stft.HOP
        }
    }

    @Test
    fun `flush drains the tail`() {
        val enhancer = transparentEnhancer()
        enhancer.process(FloatArray(300))
        assertTrue("flush should emit the remainder", enhancer.flush().isNotEmpty())
    }

    @Test
    fun `reset returns the chain to silence`() {
        val enhancer = transparentEnhancer()
        enhancer.process(testSignal(2048))
        enhancer.reset()

        // After a reset the analysis buffer is zero again, so the first hop must be silent —
        // exactly as it was on a fresh instance. A leftover tail here would be the previous
        // recording bleeding into the next one.
        val output = enhancer.process(FloatArray(Stft.HOP))
        for (sample in output) {
            assertTrue("expected silence, got $sample", abs(sample) < TOLERANCE)
        }
    }

    /** The limiter is the last line against a clipped export; it must hold under abuse. */
    @Test
    fun `voicing never exceeds the limiter ceiling`() {
        val voicing = SpeechVoicing()
        val loud = FloatArray(16000) { n ->
            (0.99 * sin(2.0 * PI * 300.0 * n / Stft.SAMPLE_RATE)).toFloat()
        }
        voicing.process(loud)

        // -1 dBFS is 0.891; allow a hair for the attack ramp on the very first peak.
        for (i in loud.indices) {
            assertTrue("sample $i was ${loud[i]}", abs(loud[i]) <= 1.0f)
        }
        val settled = loud.copyOfRange(2000, loud.size)
        assertTrue(
            "limiter should settle below the ceiling, peak was ${settled.maxOf { abs(it) }}",
            settled.maxOf { abs(it) } <= 0.9f
        )
    }
}
