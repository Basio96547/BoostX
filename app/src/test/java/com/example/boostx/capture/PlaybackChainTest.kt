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
     * No tone at unity gain has to be *bit* transparent, not merely close — allowing for
     * the limiter's lookahead delay, which is the chain's only latency.
     *
     * Every shelf and bell collapses to a coefficient-for-coefficient identity at 0 dB, so any
     * drift here means a filter is built wrong — and a chain that colours the sound while
     * claiming to be off is the kind of bug people describe as "it just sounds worse".
     */
    @Test
    fun `no tone at unity gain is transparent`() {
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

    /**
     * The headroom comes out ahead of the tone stage and stays out, exactly as on the platform
     * chain. So the *tilt* is the mode's, and the untouched top sits below unity by that much.
     */
    @Test
    fun `bass lift tilts the response and pays for its headroom`() {
        val shelf = listOf(Voicing.Filter(Voicing.Shape.LOW_SHELF, 200f, 6f))
        fun gainDb(hz: Double): Float {
            val input = stereo(24000, tone(hz), tone(hz))
            val output = input.copyOf()
            PlaybackChain(RATE, CHANNELS).apply { tone = shelf }.process(output, 24000)
            return 20f * log10(rms(channel(output, 0), 4800) / rms(channel(input, 0), 4800))
        }

        assertEquals("40 Hz over 4 kHz should be the shelf", 6f, gainDb(40.0) - gainDb(4000.0), 0.5f)
        assertEquals("4 kHz carries only the headroom", -Voicing.headroomDb(shelf), gainDb(4000.0), 0.2f)
    }

    /** The platform chain is given [Biquad.magnitudeDb], so it has to be what the filter does. */
    @Test
    fun `a filter's stated response is what it plays`() {
        val filters = listOf(
            Voicing.Filter(Voicing.Shape.LOW_SHELF, 105f, 7f),
            Voicing.Filter(Voicing.Shape.BELL, 3200f, -4f, q = 0.8f),
            Voicing.Filter(Voicing.Shape.HIGH_SHELF, 9000f, 3f),
            Voicing.Filter(Voicing.Shape.LOW_CUT, 75f, q = Biquad.BUTTERWORTH_Q)
        )
        for (filter in filters) for (hz in listOf(50.0, 105.0, 1000.0, 3200.0, 12000.0)) {
            val biquad = Biquad.of(filter, RATE)
            val input = FloatArray(48000) { tone(hz)(it) }
            val output = FloatArray(input.size) { biquad.process(input[it]) }
            val played = 20f * log10(rms(output, 24000) / rms(input, 24000))
            assertEquals("$filter at $hz Hz", played, biquad.magnitudeDb(hz.toFloat(), RATE), 0.05f)
        }
    }

    /**
     * Settings change while audio plays — every button in capture mode lands here. A gain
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
                tone = listOf(Voicing.Filter(Voicing.Shape.LOW_CUT, 2000f, q = Biquad.BUTTERWORTH_Q)),
                density = 0f,
                gainDb = 6f
            )
        )
        fun gain(hz: Double): Float {
            val buffer = stereo(4800, tone(hz, 0.1), tone(hz, 0.1))
            val reference = rms(channel(buffer, 0))
            chain.reset()
            chain.process(buffer, 4800)
            return 20f * log10(rms(channel(buffer, 0), from = 960) / reference)
        }

        assertEquals("above the filter only the gain is left", 6f, gain(12000.0), 0.3f)
        assertTrue("the filter should take 440 Hz out", gain(440.0) < -15f)
    }

    /** Every stage at work, as in a boosted mode. */
    private fun everythingOn() = PlaybackChain.Settings(
        tone = listOf(Voicing.Filter(Voicing.Shape.LOW_SHELF, 105f, 7.5f)),
        density = 0.9f,
        gainDb = 8f,
        stereoDepth = 0.6f
    )

    /** Plays [input] block by block, with the compare button held during [held]. */
    private fun play(input: FloatArray, block: Int, held: IntRange = IntRange.EMPTY): FloatArray {
        val chain = PlaybackChain(RATE, CHANNELS).apply { update(everythingOn()) }
        val output = FloatArray(input.size)
        for (n in 0 until input.size / (block * CHANNELS)) {
            val from = n * block * CHANNELS
            val buffer = input.copyOfRange(from, from + block * CHANNELS)
            chain.bypassed = n in held
            chain.process(buffer, block)
            buffer.copyInto(output, from)
        }
        return output
    }

    /**
     * Holding compare has to give the original itself — full-scale peaks included, which the
     * limiter would otherwise shave — and letting go has to land where the sound would have been.
     */
    @Test
    fun `compare plays the original and then the same processed sound`() {
        val block = 256
        val input = stereo(block * 60, tone(80.0, 1.0), tone(1200.0, 0.7))
        val delay = PlaybackChain(RATE, CHANNELS).latencyFrames * CHANNELS

        val compared = play(input, block, held = 20 until 40)
        val processed = play(input, block)

        // One block each way belongs to the crossfade.
        for (i in 21 * block * CHANNELS until 40 * block * CHANNELS) {
            assertEquals("held, sample $i", input[i - delay], compared[i], 0f)
        }
        for (i in processed.indices) {
            if (i in 20 * block * CHANNELS until 41 * block * CHANNELS) continue
            assertEquals("not held, sample $i", processed[i], compared[i], 0f)
        }
        val difference = rms(FloatArray(processed.size - delay) { processed[it + delay] - input[it] })
        assertTrue("the two should not sound alike, or this proves nothing", difference > 0.1f)
    }

    @Test
    fun `pressing and releasing compare does not click`() {
        val block = 96
        val input = stereo(block * 120, tone(80.0, 0.3), tone(80.0, 0.3))
        fun largestStep(output: FloatArray): Float {
            val left = channel(output, 0)
            return (block * 40 until left.size).maxOf { abs(left[it] - left[it - 1]) }
        }

        val steady = maxOf(largestStep(play(input, block)), largestStep(input))
        val compared = largestStep(play(input, block, held = 60 until 90))
        // The most a crossfade over one block may add on top of the waveform's own slope.
        val fade = 2f / block
        assertTrue("step $compared, steady $steady", compared <= steady + fade)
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
