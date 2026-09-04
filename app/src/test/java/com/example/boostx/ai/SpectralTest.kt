package com.example.boostx.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.random.Random

/**
 * The spectral chain is the part of the neural path that has no safety net.
 *
 * A wrong window, a mis-signed twiddle or an off-by-one in the Hermitian mirror does not
 * crash and does not throw — it produces audio that is merely *worse*, and on a phone,
 * through a denoiser, "worse" is indistinguishable from "the model is not very good". These
 * tests exist so that a regression there is a red bar rather than a vague complaint about
 * quality.
 */
class SpectralTest {

    private companion object {
        /** Float FFT round-trip error lands around 1e-6; this leaves two orders of margin. */
        const val TOLERANCE = 1e-4f
    }

    @Test
    fun `fft inverse undoes forward`() {
        val fft = Fft(512)
        val random = Random(7)
        val original = FloatArray(1024) { random.nextFloat() * 2f - 1f }
        val data = original.copyOf()

        fft.forward(data)
        fft.inverse(data)

        for (i in original.indices) {
            assertEquals("sample $i", original[i], data[i], TOLERANCE)
        }
    }

    @Test
    fun `fft puts a pure cosine in exactly one bin`() {
        val size = 512
        val bin = 20
        val fft = Fft(size)
        val data = FloatArray(2 * size)
        for (n in 0 until size) {
            data[2 * n] = cos(2.0 * PI * bin * n / size).toFloat()
            data[2 * n + 1] = 0f
        }

        fft.forward(data)

        // A real cosine at bin k has half its energy at k and half at its mirror, N-k.
        val magnitudeAt = { k: Int ->
            val re = data[2 * k]
            val im = data[2 * k + 1]
            kotlin.math.sqrt(re * re + im * im)
        }
        assertEquals("target bin", size / 2f, magnitudeAt(bin), 0.1f)
        assertEquals("mirror bin", size / 2f, magnitudeAt(size - bin), 0.1f)

        for (k in 0 until size) {
            if (k == bin || k == size - bin) continue
            assertTrue("bin $k should be empty, was ${magnitudeAt(k)}", magnitudeAt(k) < 0.1f)
        }
    }

    /**
     * The reconstruction guarantee the whole overlap-add scheme rests on: √Hann applied twice
     * is Hann, and periodic Hann at 50 % overlap sums to unity. If this fails, every frame
     * boundary becomes an amplitude ripple at 62.5 Hz.
     */
    @Test
    fun `analysis and synthesis windows sum to unity at fifty percent overlap`() {
        val stft = Stft()
        for (n in 0 until stft.hop) {
            val here = stft.window[n] * stft.window[n]
            val overlapping = stft.window[n + stft.hop] * stft.window[n + stft.hop]
            assertEquals("offset $n", 1f, here + overlapping, 1e-5f)
        }
    }

    @Test
    fun `stft synthesize inverts analyze`() {
        val stft = Stft()
        val random = Random(11)
        val frame = FloatArray(stft.nFft) { random.nextFloat() - 0.5f }
        val spectrum = FloatArray(stft.specSize)
        val rebuilt = FloatArray(stft.nFft)

        stft.analyze(frame, 0, spectrum)
        stft.synthesize(spectrum, rebuilt)

        // Round-tripping applies the window twice, so the result is the input times hann.
        for (n in 0 until stft.nFft) {
            val expected = frame[n] * stft.window[n] * stft.window[n]
            assertEquals("sample $n", expected, rebuilt[n], TOLERANCE)
        }
    }

    @Test
    fun `spectrum of a sine peaks at the right bin`() {
        val stft = Stft()
        val hz = 1000f
        val frame = FloatArray(stft.nFft) { n ->
            sin(2.0 * PI * hz * n / Stft.SAMPLE_RATE).toFloat()
        }
        val spectrum = FloatArray(stft.specSize)
        stft.analyze(frame, 0, spectrum)

        var loudestBin = 0
        var loudest = 0f
        for (k in 0 until stft.bins) {
            val re = spectrum[2 * k]
            val im = spectrum[2 * k + 1]
            val magnitude = re * re + im * im
            if (magnitude > loudest) {
                loudest = magnitude
                loudestBin = k
            }
        }

        // 1000 Hz at 16 kHz over 512 points: bin = 1000 / (16000/512) = 32.
        assertEquals(32, loudestBin)
    }
}
