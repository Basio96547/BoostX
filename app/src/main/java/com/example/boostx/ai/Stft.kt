package com.example.boostx.ai

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sqrt

/**
 * Short-time Fourier transform matched *exactly* to the transform GTCRN was trained under:
 *
 *     torch.stft(x, 512, 256, 512, torch.hann_window(512).pow(0.5))
 *
 * Every parameter here is load-bearing. The model consumes complex spectra whose magnitude
 * distribution it learned during training; feeding it a different window or hop does not
 * degrade the output gracefully, it produces musical noise and pumping.
 *
 * `torch.hann_window` is *periodic* (`0.5 - 0.5·cos(2πn/N)`, not the symmetric variant), and
 * `.pow(0.5)` makes it the square root of that. The square root matters twice over: it is the
 * analysis window, and it is also the synthesis window. Because
 *
 *     √hann[n] · √hann[n] = hann[n]
 *
 * and periodic Hann at 50 % overlap sums to exactly 1.0 (`hann[n] + hann[n + N/2] = 1` for all
 * n, since the two cosine terms cancel), weighted overlap-add reconstructs the input perfectly
 * with no normalisation pass — which [StftTest] pins down.
 */
internal class Stft(
    val nFft: Int = N_FFT,
    val hop: Int = HOP
) {
    companion object {
        const val N_FFT = 512
        const val HOP = 256

        /** GTCRN is a 16 kHz speech model. Anything else must be resampled before it. */
        const val SAMPLE_RATE = 16000
    }

    /** Number of non-redundant bins in a real spectrum: `nFft / 2 + 1`. */
    val bins = nFft / 2 + 1

    /** Interleaved `[re, im]` per bin — the layout the model's `mix` tensor expects. */
    val specSize = 2 * bins

    /** √(periodic Hann). Used for both analysis and synthesis. */
    val window = FloatArray(nFft) { n ->
        sqrt(0.5 - 0.5 * cos(2.0 * PI * n / nFft)).toFloat()
    }

    private val fft = Fft(nFft)
    private val scratch = FloatArray(2 * nFft)

    /**
     * Windows `nFft` samples starting at [offset] and writes their spectrum into [out] as
     * `bins` interleaved real/imaginary pairs.
     */
    fun analyze(frame: FloatArray, offset: Int, out: FloatArray) {
        require(offset + nFft <= frame.size) { "frame is too short for a $nFft-point window" }
        require(out.size >= specSize) { "spectrum buffer holds ${out.size / 2} bins, need $bins" }

        for (n in 0 until nFft) {
            scratch[2 * n] = frame[offset + n] * window[n]
            scratch[2 * n + 1] = 0f
        }
        fft.forward(scratch)
        System.arraycopy(scratch, 0, out, 0, specSize)
    }

    /**
     * Inverse of [analyze]: rebuilds the Hermitian half of the spectrum, transforms back, and
     * applies the synthesis window. The caller overlap-adds the result at [hop] intervals.
     */
    fun synthesize(spec: FloatArray, out: FloatArray) {
        require(spec.size >= specSize) { "spectrum buffer holds ${spec.size / 2} bins, need $bins" }
        require(out.size >= nFft) { "output buffer holds ${out.size} samples, need $nFft" }

        System.arraycopy(spec, 0, scratch, 0, specSize)

        // Bins above Nyquist are the conjugate mirror of those below it. DC (0) and Nyquist
        // (nFft/2) are their own mirrors and are left alone.
        for (k in 1 until nFft / 2) {
            val src = 2 * k
            val dst = 2 * (nFft - k)
            scratch[dst] = scratch[src]
            scratch[dst + 1] = -scratch[src + 1]
        }

        fft.inverse(scratch)

        for (n in 0 until nFft) {
            out[n] = scratch[2 * n] * window[n]
        }
    }
}
