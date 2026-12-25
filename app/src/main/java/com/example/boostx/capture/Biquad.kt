package com.example.boostx.capture

import com.example.boostx.Voicing
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * A single biquad section in transposed direct form II — the form that keeps its state in two
 * accumulators rather than a sample history, which is both cheaper and better behaved
 * numerically at 32-bit float than the textbook direct form I.
 *
 * Coefficients follow the standard RBJ audio EQ cookbook, normalised by `a0` at construction
 * so the inner loop is five multiplies and four adds per sample.
 */
internal class Biquad(
    private var b0: Float,
    private var b1: Float,
    private var b2: Float,
    private var a1: Float,
    private var a2: Float
) {
    private var z1 = 0f
    private var z2 = 0f

    fun reset() {
        z1 = 0f
        z2 = 0f
    }

    /**
     * Takes [other]'s response while keeping this section's state, so a live change of curve
     * moves the filter instead of restarting it from silence — no click at the seam.
     */
    fun copyCoefficientsFrom(other: Biquad) {
        b0 = other.b0
        b1 = other.b1
        b2 = other.b2
        a1 = other.a1
        a2 = other.a2
    }

    fun process(x: Float): Float {
        val y = b0 * x + z1
        z1 = b1 * x - a1 * y + z2
        z2 = b2 * x - a2 * y
        return y
    }

    /** Gain at [hz] in dB — what the platform chain needs to copy this filter. */
    fun magnitudeDb(hz: Float, sampleRate: Int): Float {
        val w = 2.0 * PI * hz / sampleRate
        fun power(c0: Double, c1: Double, c2: Double) =
            c0 * c0 + c1 * c1 + c2 * c2 + 2 * (c0 * c1 + c1 * c2) * cos(w) + 2 * c0 * c2 * cos(2 * w)
        val top = power(b0.toDouble(), b1.toDouble(), b2.toDouble())
        val bottom = power(1.0, a1.toDouble(), a2.toDouble())
        return (10 * log10(maxOf(top, 1e-20) / bottom)).toFloat()
    }

    companion object {
        fun of(filter: Voicing.Filter, sampleRate: Int): Biquad = when (filter.shape) {
            Voicing.Shape.LOW_SHELF -> lowShelf(filter.hz, filter.gainDb, sampleRate)
            Voicing.Shape.BELL -> peaking(filter.hz, filter.gainDb, sampleRate, filter.q)
            Voicing.Shape.HIGH_SHELF -> highShelf(filter.hz, filter.gainDb, sampleRate)
            Voicing.Shape.LOW_CUT -> highPass(filter.hz, sampleRate, filter.q)
        }

        /** Q of a Butterworth section — two in series make a Linkwitz-Riley crossover. */
        const val BUTTERWORTH_Q = 0.70710677f

        private fun normalized(
            b0: Double, b1: Double, b2: Double,
            a0: Double, a1: Double, a2: Double
        ) = Biquad(
            (b0 / a0).toFloat(), (b1 / a0).toFloat(), (b2 / a0).toFloat(),
            (a1 / a0).toFloat(), (a2 / a0).toFloat()
        )

        /** Peaking bell, used for the inner tone bands. */
        fun peaking(freqHz: Float, gainDb: Float, sampleRate: Int, q: Float = 1.0f): Biquad {
            val a = 10.0.pow(gainDb / 40.0)
            val w0 = 2.0 * PI * freqHz / sampleRate
            val cosW = cos(w0)
            val alpha = sin(w0) / (2.0 * q)
            return normalized(
                1.0 + alpha * a, -2.0 * cosW, 1.0 - alpha * a,
                1.0 + alpha / a, -2.0 * cosW, 1.0 - alpha / a
            )
        }

        /** Low shelf (slope S = 1) — the bottom band of the playback voicing curve. */
        fun lowShelf(freqHz: Float, gainDb: Float, sampleRate: Int): Biquad {
            val a = 10.0.pow(gainDb / 40.0)
            val w0 = 2.0 * PI * freqHz / sampleRate
            val cosW = cos(w0)
            val alpha = sin(w0) / 2.0 * sqrt(2.0)
            val twoSqrtAlpha = 2.0 * sqrt(a) * alpha
            return normalized(
                a * ((a + 1) - (a - 1) * cosW + twoSqrtAlpha),
                2.0 * a * ((a - 1) - (a + 1) * cosW),
                a * ((a + 1) - (a - 1) * cosW - twoSqrtAlpha),
                (a + 1) + (a - 1) * cosW + twoSqrtAlpha,
                -2.0 * ((a - 1) + (a + 1) * cosW),
                (a + 1) + (a - 1) * cosW - twoSqrtAlpha
            )
        }

        /** High shelf (slope S = 1). */
        fun highShelf(freqHz: Float, gainDb: Float, sampleRate: Int): Biquad {
            val a = 10.0.pow(gainDb / 40.0)
            val w0 = 2.0 * PI * freqHz / sampleRate
            val cosW = cos(w0)
            val alpha = sin(w0) / 2.0 * sqrt(2.0)
            val twoSqrtAlpha = 2.0 * sqrt(a) * alpha
            return normalized(
                a * ((a + 1) + (a - 1) * cosW + twoSqrtAlpha),
                -2.0 * a * ((a - 1) + (a + 1) * cosW),
                a * ((a + 1) + (a - 1) * cosW - twoSqrtAlpha),
                (a + 1) - (a - 1) * cosW + twoSqrtAlpha,
                2.0 * ((a - 1) - (a + 1) * cosW),
                (a + 1) - (a - 1) * cosW - twoSqrtAlpha
            )
        }

        /** Second-order low-pass. */
        fun lowPass(freqHz: Float, sampleRate: Int, q: Float = BUTTERWORTH_Q): Biquad {
            val w0 = 2.0 * PI * freqHz / sampleRate
            val cosW = cos(w0)
            val alpha = sin(w0) / (2.0 * q)
            return normalized(
                (1.0 - cosW) / 2.0, 1.0 - cosW, (1.0 - cosW) / 2.0,
                1.0 + alpha, -2.0 * cosW, 1.0 - alpha
            )
        }

        /** Second-order high-pass. */
        fun highPass(freqHz: Float, sampleRate: Int, q: Float = BUTTERWORTH_Q): Biquad {
            val w0 = 2.0 * PI * freqHz / sampleRate
            val cosW = cos(w0)
            val alpha = sin(w0) / (2.0 * q)
            return normalized(
                (1.0 + cosW) / 2.0, -(1.0 + cosW), (1.0 + cosW) / 2.0,
                1.0 + alpha, -2.0 * cosW, 1.0 - alpha
            )
        }

        /**
         * Second-order all-pass. At Butterworth Q it has exactly the phase of a Linkwitz-Riley
         * low-pass plus high-pass pair at the same frequency, which is what lets a band that
         * skipped a crossover be phase-matched to the bands that went through it.
         */
        fun allPass(freqHz: Float, sampleRate: Int, q: Float = BUTTERWORTH_Q): Biquad {
            val w0 = 2.0 * PI * freqHz / sampleRate
            val cosW = cos(w0)
            val alpha = sin(w0) / (2.0 * q)
            return normalized(
                1.0 - alpha, -2.0 * cosW, 1.0 + alpha,
                1.0 + alpha, -2.0 * cosW, 1.0 - alpha
            )
        }
    }
}
