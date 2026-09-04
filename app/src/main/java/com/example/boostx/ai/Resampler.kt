package com.example.boostx.ai

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/**
 * Sample-rate conversion for the file path. GTCRN only speaks 16 kHz, and essentially nothing
 * on a phone is stored at 16 kHz — recordings are 44.1 or 48 kHz — so every file has to be
 * converted before the model sees it.
 *
 * Two stages, and the order is not negotiable:
 *
 *  1. **Anti-alias filter at the lower of the two rates.** Dropping 48 kHz to 16 kHz throws
 *     away everything above 8 kHz, and without a filter first that content does not vanish —
 *     it folds back down into the speech band. Sibilance at 9 kHz lands on top of 7 kHz, right
 *     where the model is trying to decide what is speech.
 *  2. **Catmull-Rom interpolation** at the new rate. Linear interpolation is cheap but its
 *     stopband is poor enough to be audible as a dull, slightly gritty top end; a cubic is a
 *     few more multiplies and sounds clean.
 *
 * The filter is a windowed-sinc FIR rather than a biquad cascade. Biquads were the obvious
 * first choice and measurably the wrong one: the cutoff has to sit just under the target
 * Nyquist, so the stopband begins less than half an octave away, and even a 6th-order cascade
 * only reaches about 11 dB by the time content starts folding. A 161-tap Blackman-windowed
 * sinc gets ~74 dB over the same span. It costs ~8 MMAC/s at 48 kHz — a quarter of what the
 * model itself costs, and this path is offline anyway, with no 16 ms deadline to meet.
 *
 * The instance is a *stream*: it is fed one block at a time and keeps whatever it could not yet
 * resolve. Both stages need context — the FIR needs its tail, the cubic needs one sample behind
 * and two ahead of each output point — so both carry across block boundaries. Dropping that
 * context instead would swallow a few samples per block, which accumulates into audible drift.
 */
internal class Resampler(
    private val sourceRate: Int,
    private val targetRate: Int
) {
    companion object {
        /**
         * Cutoff as a fraction of the lower sample rate — i.e. 0.45 puts it at 90 % of that
         * rate's Nyquist, leaving a transition band that fits inside the remaining 10 %.
         */
        private const val CUTOFF_FRACTION = 0.45

        /**
         * Odd, so the filter is symmetric about a whole sample and the delay it adds is an
         * exact integer. Blackman's transition width is ~5.5·fs/N, which at this length keeps
         * the stopband starting below where folding begins.
         */
        private const val TAPS = 161

        /**
         * Blackman-windowed sinc low-pass, normalised to unity gain at DC so the filter
         * changes the spectrum without changing the level.
         */
        private fun buildKernel(cutoffHz: Double, sampleRate: Int): FloatArray {
            val middle = (TAPS - 1) / 2
            val normalisedCutoff = cutoffHz / sampleRate
            val raw = DoubleArray(TAPS)
            var sum = 0.0

            for (n in 0 until TAPS) {
                val offset = (n - middle).toDouble()
                val sinc = if (offset == 0.0) {
                    2.0 * normalisedCutoff
                } else {
                    sin(2.0 * PI * normalisedCutoff * offset) / (PI * offset)
                }
                val window = 0.42 -
                    0.5 * cos(2.0 * PI * n / (TAPS - 1)) +
                    0.08 * cos(4.0 * PI * n / (TAPS - 1))
                raw[n] = sinc * window
                sum += raw[n]
            }

            return FloatArray(TAPS) { (raw[it] / sum).toFloat() }
        }
    }

    val isIdentity: Boolean = sourceRate == targetRate

    /** Source samples consumed per output sample. */
    private val ratio = sourceRate.toDouble() / targetRate.toDouble()

    private val kernel: FloatArray = if (isIdentity) FloatArray(0) else buildKernel(
        cutoffHz = CUTOFF_FRACTION * min(sourceRate, targetRate),
        sampleRate = sourceRate
    )

    /** The FIR's own carried context: the last `TAPS - 1` input samples. */
    private var filterTail = FloatArray(if (isIdentity) 0 else TAPS - 1)

    /** Filtered samples not yet fully consumed by the interpolator, oldest first. */
    private var tail = FloatArray(0)

    /**
     * Fractional read position into `tail ++ incoming`. Starts at 1 because the interpolator
     * reads one sample behind the current index.
     */
    private var position = 1.0

    fun reset() {
        filterTail = FloatArray(if (isIdentity) 0 else TAPS - 1)
        tail = FloatArray(0)
        position = 1.0
    }

    /**
     * Converts [count] samples of [input]. The returned length varies by a sample or two
     * between calls as the fractional position advances, which is why this returns a
     * right-sized array rather than filling a caller-supplied buffer.
     */
    fun process(input: FloatArray, count: Int = input.size): FloatArray {
        if (count <= 0) return FloatArray(0)
        if (isIdentity) return input.copyOf(count)

        val filtered = filter(input, count)

        val buffer = FloatArray(tail.size + filtered.size)
        System.arraycopy(tail, 0, buffer, 0, tail.size)
        System.arraycopy(filtered, 0, buffer, tail.size, filtered.size)

        val estimated = ((buffer.size - position) / ratio).toInt().coerceAtLeast(0) + 1
        val output = FloatArray(estimated)
        var produced = 0

        while (true) {
            val index = position.toInt()
            // Needs index-1 .. index+2 to be inside the buffer.
            if (index + 2 > buffer.size - 1) break
            if (produced == output.size) break
            val frac = (position - index).toFloat()
            output[produced++] = catmullRom(
                buffer[index - 1], buffer[index], buffer[index + 1], buffer[index + 2], frac
            )
            position += ratio
        }

        // Keep one sample of left context for the next block's first interpolation.
        val keepFrom = (position.toInt() - 1).coerceIn(0, buffer.size)
        tail = buffer.copyOfRange(keepFrom, buffer.size)
        position -= keepFrom

        return if (produced == output.size) output else output.copyOf(produced)
    }

    /**
     * Convolves [count] samples with [kernel], stitching the previous block's tail on the
     * front so the result is identical to filtering the whole stream at once.
     */
    private fun filter(input: FloatArray, count: Int): FloatArray {
        val work = FloatArray(filterTail.size + count)
        System.arraycopy(filterTail, 0, work, 0, filterTail.size)
        System.arraycopy(input, 0, work, filterTail.size, count)

        val output = FloatArray(count)
        for (i in 0 until count) {
            var sum = 0f
            // work[i + (TAPS-1) - k] walks backwards through the delay line.
            val base = i + TAPS - 1
            for (k in 0 until TAPS) sum += kernel[k] * work[base - k]
            output[i] = sum
        }

        System.arraycopy(work, work.size - filterTail.size, filterTail, 0, filterTail.size)
        return output
    }

    private fun catmullRom(p0: Float, p1: Float, p2: Float, p3: Float, t: Float): Float {
        val t2 = t * t
        val t3 = t2 * t
        return 0.5f * (
            (2f * p1) +
                (-p0 + p2) * t +
                (2f * p0 - 5f * p1 + 4f * p2 - p3) * t2 +
                (-p0 + 3f * p1 - 3f * p2 + p3) * t3
            )
    }
}
