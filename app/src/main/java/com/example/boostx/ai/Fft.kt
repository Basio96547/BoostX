package com.example.boostx.ai

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * In-place iterative radix-2 Cooley–Tukey FFT over interleaved `[re, im, re, im, ...]` data.
 *
 * The enhancement chain runs one forward and one inverse transform of 512 points per hop,
 * and a hop is 16 ms of audio — roughly 9 thousand butterflies per transform, 62.5 times a
 * second. That is small enough that a plain complex FFT costs nothing measurable, so this
 * deliberately skips the real-input optimisation: half the arithmetic is not worth the
 * packing/unpacking bugs it invites.
 *
 * Twiddles and the bit-reversal permutation are precomputed once per instance, so a running
 * stream allocates nothing.
 */
internal class Fft(val size: Int) {

    init {
        require(size > 1 && size and (size - 1) == 0) { "FFT size must be a power of two, got $size" }
    }

    private val cosTable = FloatArray(size / 2)
    private val sinTable = FloatArray(size / 2)
    private val reversed = IntArray(size)

    init {
        for (k in 0 until size / 2) {
            val angle = 2.0 * PI * k / size
            cosTable[k] = cos(angle).toFloat()
            sinTable[k] = sin(angle).toFloat()
        }
        val bits = Integer.numberOfTrailingZeros(size)
        for (i in 0 until size) {
            reversed[i] = Integer.reverse(i) ushr (32 - bits)
        }
    }

    /** Forward transform, twiddle `e^(-2πik/N)`. */
    fun forward(data: FloatArray) = transform(data, inverse = false)

    /**
     * Inverse transform, twiddle `e^(+2πik/N)`, scaled by `1/N` so that
     * `inverse(forward(x)) == x`.
     */
    fun inverse(data: FloatArray) {
        transform(data, inverse = true)
        val scale = 1f / size
        for (i in data.indices) data[i] *= scale
    }

    private fun transform(a: FloatArray, inverse: Boolean) {
        require(a.size >= 2 * size) { "buffer holds ${a.size / 2} points, need $size" }

        // Decimation in time: permute into bit-reversed order first.
        for (i in 0 until size) {
            val j = reversed[i]
            if (j > i) {
                val ir = 2 * i
                val jr = 2 * j
                var t = a[ir]; a[ir] = a[jr]; a[jr] = t
                t = a[ir + 1]; a[ir + 1] = a[jr + 1]; a[jr + 1] = t
            }
        }

        // W = cos + i·sign·sin — the only difference between the two directions.
        val sign = if (inverse) 1f else -1f

        var len = 2
        while (len <= size) {
            val half = len shr 1
            val tableStep = size / len
            var base = 0
            while (base < size) {
                var k = 0
                for (j in base until base + half) {
                    val c = cosTable[k]
                    val s = sign * sinTable[k]

                    val lo = 2 * j
                    val hi = 2 * (j + half)
                    val hr = a[hi]
                    val hi2 = a[hi + 1]

                    val tr = hr * c - hi2 * s
                    val ti = hr * s + hi2 * c

                    a[hi] = a[lo] - tr
                    a[hi + 1] = a[lo + 1] - ti
                    a[lo] += tr
                    a[lo + 1] += ti

                    k += tableStep
                }
                base += len
            }
            len = len shl 1
        }
    }
}
