package com.example.boostx.capture

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.sin
import kotlin.math.sqrt

class StereoWidenerTest {

    private companion object {
        const val RATE = 48000
        const val FRAMES = 24000
        const val SETTLED = 9600
    }

    private fun stereo(left: (Int) -> Float, right: (Int) -> Float) = FloatArray(FRAMES * 2).also {
        for (frame in 0 until FRAMES) {
            it[frame * 2] = left(frame)
            it[frame * 2 + 1] = right(frame)
        }
    }

    private fun tone(hz: Double, amplitude: Double = 0.3): (Int) -> Float =
        { n -> (amplitude * sin(2.0 * PI * hz * n / RATE)).toFloat() }

    private fun rms(buffer: FloatArray, pick: (Float, Float) -> Float): Float {
        var sum = 0.0
        for (frame in SETTLED until FRAMES) {
            val v = pick(buffer[frame * 2], buffer[frame * 2 + 1]).toDouble()
            sum += v * v
        }
        return sqrt(sum / (FRAMES - SETTLED)).toFloat()
    }

    /**
     * Processed in device-sized blocks, as the audio thread does. A depth change ramps across one
     * block; fed as a single 24 000-frame block, the ramp would span the whole measurement.
     */
    private fun StereoWidener.processInBlocks(buffer: FloatArray, block: Int = 480) {
        var offset = 0
        while (offset < FRAMES) {
            val size = minOf(block, FRAMES - offset)
            val chunk = buffer.copyOfRange(offset * 2, (offset + size) * 2)
            process(chunk, size)
            chunk.copyInto(buffer, offset * 2)
            offset += size
        }
    }

    private val side: (Float, Float) -> Float = { l, r -> (l - r) / 2f }
    private val mid: (Float, Float) -> Float = { l, r -> (l + r) / 2f }

    @Test
    fun `at zero depth every sample passes bit for bit`() {
        val input = stereo(tone(1000.0), tone(1500.0))
        val output = input.copyOf()
        StereoWidener(RATE, 2).process(output, FRAMES)
        assertArrayEquals(input, output, 0f)
    }

    @Test
    fun `depth lifts what differs between the channels and leaves the centre alone`() {
        val input = stereo(tone(1000.0), tone(1500.0))
        val output = input.copyOf()
        StereoWidener(RATE, 2).apply { depth = 1f }.processInBlocks(output)

        assertTrue("side should grow", rms(output, side) > rms(input, side) * 1.5f)
        assertEquals("mid must not move", rms(input, mid), rms(output, mid), 1e-4f)
    }

    @Test
    fun `a mono signal stays mono`() {
        val input = stereo(tone(1000.0), tone(1000.0))
        val output = input.copyOf()
        StereoWidener(RATE, 2).apply { depth = 1f }.processInBlocks(output)
        assertEquals(0f, rms(output, side), 1e-6f)
    }

    /** Wide bass costs headroom and collapses on a mono speaker; the lift starts above it. */
    @Test
    fun `low bass keeps its recorded width`() {
        val input = stereo(tone(40.0), tone(40.0, 0.1))
        val output = input.copyOf()
        StereoWidener(RATE, 2).apply { depth = 1f }.processInBlocks(output)

        val growth = rms(output, side) / rms(input, side)
        assertTrue("40 Hz side grew by $growth", growth < 1.1f)
    }

    @Test
    fun `anything but stereo passes through untouched`() {
        val input = FloatArray(4800) { (it % 7) / 7f }
        val output = input.copyOf()
        StereoWidener(RATE, 1).apply { depth = 1f }.process(output, 4800)
        assertArrayEquals(input, output, 0f)
    }
}
