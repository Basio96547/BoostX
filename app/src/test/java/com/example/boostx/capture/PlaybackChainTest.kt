package com.example.boostx.capture

import com.example.boostx.Voicing
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * The software voicing that replaces the platform effect chain in capture mode.
 *
 * Everything here runs on music and film, in stereo, at full bandwidth — so the properties
 * worth pinning are the ones a listener would notice immediately and a developer would not:
 * transparency when asked for nothing, a ceiling that actually holds, and a stereo image that
 * does not wander when the limiter engages.
 */
class PlaybackChainTest {

    private companion object {
        const val RATE = 48000
        const val CHANNELS = 2
    }

    private fun stereo(frames: Int, left: (Int) -> Float, right: (Int) -> Float): FloatArray {
        val buffer = FloatArray(frames * CHANNELS)
        for (frame in 0 until frames) {
            buffer[frame * CHANNELS] = left(frame)
            buffer[frame * CHANNELS + 1] = right(frame)
        }
        return buffer
    }

    private fun tone(hz: Double, amplitude: Double = 0.3): (Int) -> Float =
        { n -> (amplitude * sin(2.0 * PI * hz * n / RATE)).toFloat() }

    private fun channel(buffer: FloatArray, index: Int): FloatArray =
        FloatArray(buffer.size / CHANNELS) { buffer[it * CHANNELS + index] }

    private fun rms(values: FloatArray, from: Int = 0): Float {
        var sum = 0.0
        for (i in from until values.size) sum += values[i].toDouble() * values[i]
        return sqrt(sum / (values.size - from)).toFloat()
    }

    /**
     * A flat curve at unity gain has to be *bit* transparent, not merely close — allowing for
     * the limiter's lookahead delay, which is the chain's only latency.
     *
     * Every shelf and bell collapses to a coefficient-for-coefficient identity at 0 dB, so any
     * drift here means a filter is built wrong — and a chain that colours the sound while
     * claiming to be off is the kind of bug people describe as "it just sounds worse".
     */
    @Test
    fun `flat curve at unity gain is transparent`() {
        val chain = PlaybackChain(RATE, CHANNELS)
        val input = stereo(4800, tone(440.0), tone(660.0))
        val output = input.copyOf()

        chain.process(output, 4800)

        val delay = chain.latencyFrames
        assertTrue("lookahead should be a couple of milliseconds", delay in 1..(RATE / 100))

        for (frame in 0 until delay) {
            for (channel in 0 until CHANNELS) {
                assertEquals("priming frame $frame", 0f, output[frame * CHANNELS + channel], 0f)
            }
        }
        for (frame in 0 until 4800 - delay) {
            for (channel in 0 until CHANNELS) {
                assertEquals(
                    "frame $frame ch$channel",
                    input[frame * CHANNELS + channel],
                    output[(frame + delay) * CHANNELS + channel],
                    1e-5f
                )
            }
        }
    }

    @Test
    fun `make-up gain is applied in decibels`() {
        val chain = PlaybackChain(RATE, CHANNELS).apply { gainDb = 6f }
        val input = stereo(4800, tone(440.0, 0.1), tone(440.0, 0.1))
        val output = input.copyOf()

        chain.process(output, 4800)

        // +6 dB is a factor of two, and 0.2 peak stays well under the limiter's ceiling.
        // Measured past the lookahead priming frames, which are silent.
        assertEquals(
            rms(channel(input, 0), from = 480) * 2f,
            rms(channel(output, 0), from = 480),
            0.005f
        )
    }

    @Test
    fun `limiter holds the ceiling`() {
        val chain = PlaybackChain(RATE, CHANNELS).apply { gainDb = 12f }
        val buffer = stereo(48000, tone(300.0, 0.9), tone(300.0, 0.9))

        chain.process(buffer, 48000)

        // The ceiling is a guarantee, not a target: with lookahead the gain is already down
        // before the peak it was computed for reaches the output, so nothing anywhere in the
        // buffer — priming frames included — may exceed −1 dBFS.
        val peak = buffer.maxOf { abs(it) }
        assertTrue("peak was $peak, ceiling is 0.891", peak <= 0.892f)
    }

    /**
     * The limiter is stereo-linked. Attenuating each channel by its own peak would pull the
     * image toward the quieter side every time the louder one clipped — a far more audible
     * artefact than the gain reduction it is trying to hide.
     */
    @Test
    fun `limiting preserves the stereo image`() {
        val chain = PlaybackChain(RATE, CHANNELS).apply { gainDb = 12f }
        // Right is exactly half of left; that ratio must survive.
        val buffer = stereo(24000, tone(300.0, 0.9), tone(300.0, 0.45))

        chain.process(buffer, 24000)

        val left = rms(channel(buffer, 0), from = 4800)
        val right = rms(channel(buffer, 1), from = 4800)
        assertEquals("right/left ratio", 0.5f, right / left, 0.01f)
    }

    @Test
    fun `balance attenuates the far channel only`() {
        val chain = PlaybackChain(RATE, CHANNELS).apply { balance = 100 }
        val buffer = stereo(4800, tone(440.0), tone(440.0))
        val reference = rms(channel(buffer, 0))

        chain.process(buffer, 4800)

        val left = rms(channel(buffer, 0), from = 480)
        val right = rms(channel(buffer, 1), from = 480)
        // Hard right: the right channel is untouched, the left is down by the full 30 dB.
        assertEquals(reference, right, 0.005f)
        val cutDb = 20f * log10(left / reference)
        assertEquals(-30f, cutDb, 1.5f)
    }

    /**
     * A lifted curve buys its headroom first, exactly as the platform chain does: the input is
     * cut by 70 % of the largest lift and half of that comes back with the make-up gain. So the
     * *tilt* is the preset's, and the untouched top sits at the net headroom, slightly below unity.
     */
    @Test
    fun `bass lift tilts the response with the platform's headroom staging`() {
        val curve = floatArrayOf(6f, 0f, 0f, 0f, 0f, 0f)

        val lowIn = stereo(24000, tone(60.0), tone(60.0))
        val low = lowIn.copyOf()
        PlaybackChain(RATE, CHANNELS).apply { this.curve = curve }.process(low, 24000)

        val highIn = stereo(24000, tone(4000.0), tone(4000.0))
        val high = highIn.copyOf()
        PlaybackChain(RATE, CHANNELS).apply { this.curve = curve }.process(high, 24000)

        val lowGainDb = 20f * log10(rms(channel(low, 0), 4800) / rms(channel(lowIn, 0), 4800))
        val highGainDb = 20f * log10(rms(channel(high, 0), 4800) / rms(channel(highIn, 0), 4800))

        assertEquals("60 Hz over 4 kHz should be the shelf", 6f, lowGainDb - highGainDb, 1f)
        val netHeadroomDb = -Voicing.eqHeadroomDb(curve) * 0.5f
        assertEquals("4 kHz carries only the net headroom", netHeadroomDb, highGainDb, 0.5f)
    }

    /**
     * Settings change while audio plays — every slider move in capture mode lands here. A gain
     * that stepped on one sample would be a click; it has to glide across the block instead.
     */
    @Test
    fun `a gain change mid-stream ramps over one block instead of stepping`() {
        val frames = 512
        val chain = PlaybackChain(RATE, CHANNELS)
        // DC is the cleanest probe: any step in the gain is a step in the output.
        val first = FloatArray(frames * CHANNELS) { 0.1f }
        chain.process(first, frames)
        chain.gainDb = 6f
        val second = FloatArray(frames * CHANNELS) { 0.1f }
        chain.process(second, frames)

        val out = channel(first + second, 0)
        val delay = chain.latencyFrames
        // From 0.1 to 0.2 across one block of input.
        val allowedStep = 0.1f / frames * 1.01f
        var largestStep = 0f
        for (i in delay + 1 until out.size) largestStep = maxOf(largestStep, abs(out[i] - out[i - 1]))
        assertTrue("largest step was $largestStep, allowed $allowedStep", largestStep <= allowedStep)
        // The last frames out are still inside the ramp (the lookahead holds the newest back).
        assertTrue("the gain should be rising toward 0.2, ended at ${out.last()}", out.last() > 0.15f)
    }

    @Test
    fun `update applies a whole settings snapshot`() {
        val chain = PlaybackChain(RATE, CHANNELS)
        chain.update(
            PlaybackChain.Settings(
                curve = FloatArray(Voicing.EQ_CUTOFFS.size),
                density = 0f,
                gainDb = 6f,
                balance = 100
            )
        )
        val buffer = stereo(4800, tone(440.0, 0.1), tone(440.0, 0.1))
        val reference = rms(channel(buffer, 0))

        chain.process(buffer, 4800)

        val left = rms(channel(buffer, 0), from = 480)
        val right = rms(channel(buffer, 1), from = 480)
        assertEquals("right gets the +6 dB", reference * 2f, right, 0.005f)
        assertEquals("left gets +6 dB and the full balance cut", -24f, 20f * log10(left / reference), 1.5f)
    }

    @Test
    fun `reset clears filter and limiter state`() {
        val chain = PlaybackChain(RATE, CHANNELS).apply { gainDb = 12f }
        val loud = stereo(24000, tone(300.0, 0.9), tone(300.0, 0.9))
        chain.process(loud, 24000)
        chain.reset()

        val first = stereo(4800, tone(440.0, 0.1), tone(440.0, 0.1))
        val second = first.copyOf()
        chain.process(second, 4800)

        val fresh = PlaybackChain(RATE, CHANNELS).apply { gainDb = 12f }
        val expected = first.copyOf()
        fresh.process(expected, 4800)

        for (i in expected.indices) {
            assertEquals("sample $i", expected[i], second[i], 1e-5f)
        }
    }
}
