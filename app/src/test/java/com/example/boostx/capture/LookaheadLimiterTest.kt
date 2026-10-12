package com.example.boostx.capture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.random.Random

/**
 * The limiter's ceiling, tested as a guarantee rather than a tendency.
 *
 * The case that matters is the one a feedback limiter cannot handle: silence, then a peak, with
 * no warning. Without lookahead the first sample of that transient is multiplied by a gain
 * computed for silence — unity — and goes straight out at full scale. The whole point of the
 * delay line is that this cannot happen, so these tests check the absolute maximum of the
 * output, never an average and never "after it settles".
 */
class LookaheadLimiterTest {

    private companion object {
        const val RATE = 48000
        const val CHANNELS = 2

        /** −1 dBFS. Nothing may exceed this, with a hair of float tolerance. */
        const val CEILING = 0.8913f
        const val TOLERANCE = 0.001f
    }

    private fun limiter() = LookaheadLimiter(RATE, CHANNELS)

    private fun peakOf(buffer: FloatArray) = buffer.maxOf { abs(it) }

    @Test
    fun `quiet material passes through untouched, delayed by the lookahead`() {
        val limiter = limiter()
        val frames = 4800
        val input = FloatArray(frames * CHANNELS) { i ->
            (0.2 * sin(2.0 * PI * 440.0 * (i / CHANNELS) / RATE)).toFloat()
        }
        val output = input.copyOf()

        limiter.process(output, frames)

        val delay = limiter.lookaheadFrames
        for (frame in 0 until frames - delay) {
            for (channel in 0 until CHANNELS) {
                assertEquals(
                    "frame $frame",
                    input[frame * CHANNELS + channel],
                    output[(frame + delay) * CHANNELS + channel],
                    1e-6f
                )
            }
        }
    }

    /** The case a feedback limiter gets wrong: no run-up at all. */
    @Test
    fun `holds the ceiling through a step from silence to full scale`() {
        val limiter = limiter()
        val frames = 9600
        val buffer = FloatArray(frames * CHANNELS)
        for (frame in 4800 until frames) {
            buffer[frame * CHANNELS] = 4f
            buffer[frame * CHANNELS + 1] = 4f
        }

        limiter.process(buffer, frames)

        assertTrue("peak was ${peakOf(buffer)}", peakOf(buffer) <= CEILING + TOLERANCE)
    }

    @Test
    fun `holds the ceiling on isolated single-sample spikes`() {
        val limiter = limiter()
        val frames = 9600
        val buffer = FloatArray(frames * CHANNELS)
        // One enormous sample every 1000 frames, silence in between — the pathological case
        // for anything that smooths its gain from past history.
        for (frame in 0 until frames step 1000) {
            buffer[frame * CHANNELS] = 8f
            buffer[frame * CHANNELS + 1] = -8f
        }

        limiter.process(buffer, frames)

        assertTrue("peak was ${peakOf(buffer)}", peakOf(buffer) <= CEILING + TOLERANCE)
    }

    @Test
    fun `holds the ceiling on noise well above full scale`() {
        val limiter = limiter()
        val frames = 48000
        val random = Random(4242)
        val buffer = FloatArray(frames * CHANNELS) { (random.nextFloat() * 2f - 1f) * 6f }

        limiter.process(buffer, frames)

        assertTrue("peak was ${peakOf(buffer)}", peakOf(buffer) <= CEILING + TOLERANCE)
    }

    /**
     * Block boundaries must not reset anything. Feeding the same signal in ragged chunks has to
     * give the same output as one call, or the sliding window is being rebuilt per call and the
     * guarantee only holds inside a block.
     */
    @Test
    fun `ragged block sizes give the same result as one call`() {
        val frames = 12000
        val random = Random(7)
        val source = FloatArray(frames * CHANNELS) { (random.nextFloat() * 2f - 1f) * 3f }

        val oneShot = source.copyOf()
        limiter().process(oneShot, frames)

        val streamed = source.copyOf()
        val limiter = limiter()
        val blockSizes = intArrayOf(1, 333, 64, 2048, 7, 900)
        var offset = 0
        var index = 0
        while (offset < frames) {
            val size = minOf(blockSizes[index++ % blockSizes.size], frames - offset)
            val block = streamed.copyOfRange(offset * CHANNELS, (offset + size) * CHANNELS)
            limiter.process(block, size)
            block.copyInto(streamed, offset * CHANNELS)
            offset += size
        }

        for (i in oneShot.indices) {
            assertEquals("sample $i", oneShot[i], streamed[i], 1e-6f)
        }
    }

    /**
     * The lookahead is spent on the attack: gain reduction glides across the whole window
     * instead of landing on one sample. A one-sample gain step is a discontinuity in the
     * waveform — a click on every transient the limiter catches.
     */
    @Test
    fun `gain reduction ramps across the lookahead instead of stepping`() {
        val limiter = limiter()
        val frames = 4800
        // DC, so the applied gain can be read straight off the output: out = in × gain.
        val buffer = FloatArray(frames * CHANNELS)
        for (frame in 0 until frames) {
            val level = if (frame < 2400) 0.5f else 4f
            buffer[frame * CHANNELS] = level
            buffer[frame * CHANNELS + 1] = level
        }
        val input = buffer.copyOf()

        limiter.process(buffer, frames)

        val delay = limiter.lookaheadFrames
        var largestDrop = 0f
        for (frame in delay + 1 until frames) {
            val gainNow = buffer[frame * CHANNELS] / input[(frame - delay) * CHANNELS]
            val gainBefore = buffer[(frame - 1) * CHANNELS] / input[(frame - 1 - delay) * CHANNELS]
            largestDrop = maxOf(largestDrop, gainBefore - gainNow)
        }
        // The full reduction (1 → ceiling / 4) spread over the window is the most any single
        // frame may take.
        val allowed = (1f - CEILING / 4f) / (delay + 1)
        assertTrue(
            "largest single-frame gain drop was $largestDrop, allowed $allowed",
            largestDrop <= allowed + 1e-4f
        )
        assertTrue("peak was ${peakOf(buffer)}", peakOf(buffer) <= CEILING + TOLERANCE)
    }

    /** One gain for both channels, so the image cannot move when the limiter engages. */
    @Test
    fun `gain reduction is stereo-linked`() {
        val limiter = limiter()
        val frames = 24000
        val buffer = FloatArray(frames * CHANNELS)
        for (frame in 0 until frames) {
            val sample = (sin(2.0 * PI * 300.0 * frame / RATE)).toFloat()
            buffer[frame * CHANNELS] = sample * 3f
            buffer[frame * CHANNELS + 1] = sample * 1.5f
        }

        limiter.process(buffer, frames)

        // Right was exactly half of left going in; it must still be, sample for sample.
        for (frame in 2000 until frames) {
            val left = buffer[frame * CHANNELS]
            val right = buffer[frame * CHANNELS + 1]
            assertEquals("frame $frame", left / 2f, right, 1e-5f)
        }
    }

    @Test
    fun `reset clears the delay line and the gain`() {
        val limiter = limiter()
        val frames = 2400
        val loud = FloatArray(frames * CHANNELS) { 5f }
        limiter.process(loud, frames)
        limiter.reset()

        val quiet = FloatArray(frames * CHANNELS) { 0.1f }
        val expected = quiet.copyOf()
        limiter().process(expected, frames)
        limiter.process(quiet, frames)

        for (i in expected.indices) {
            assertEquals("sample $i", expected[i], quiet[i], 1e-6f)
        }
    }
}
