package com.example.boostx.capture

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.pow

/**
 * Stereo-linked peak limiter with lookahead — the last stage before the speaker, and the only
 * thing standing between a 12 dB boost and a clipped output.
 *
 * A feedback limiter (measure this sample, smooth a gain, apply it to the next) cannot actually
 * hold its ceiling: the gain is always reacting to a peak that has already gone past. Measured
 * on a full-scale tone at +12 dB of make-up gain, the naive version overshot by 0.46 dB. That
 * is not a rounding error, it is the difference between "true-peak limited" being a description
 * and being a claim.
 *
 * The fix is to delay the audio and decide the gain from what is *about to* come out:
 *
 *  - a [lookaheadFrames]-frame delay line holds the audio;
 *  - a sliding maximum tracks the loudest peak still in flight;
 *  - gain reduction applies immediately, so it is already fully down by the time the peak it
 *    was computed for reaches the output;
 *  - recovery is slow, because a limiter that releases quickly pumps.
 *
 * The sliding maximum is a monotonic deque: each frame is pushed once and popped at most once,
 * so the whole thing is O(1) per frame rather than a rescan of the window.
 *
 * Stereo-linked deliberately: one gain, derived from the loudest channel, applied to both.
 * Limiting each channel by its own peak drags the stereo image toward the quieter side every
 * time the louder one is caught, which is far more audible than the gain reduction itself.
 */
internal class LookaheadLimiter(
    sampleRate: Int,
    private val channels: Int,
    ceilingDb: Float = DEFAULT_CEILING_DB,
    lookaheadMs: Float = DEFAULT_LOOKAHEAD_MS,
    releaseMs: Float = DEFAULT_RELEASE_MS
) {
    companion object {
        /** Matches `HardwareProfile.LIMITER_CEILING_DB`. */
        const val DEFAULT_CEILING_DB = -1f

        /**
         * Long enough to bring the gain down before a transient arrives, short enough to
         * disappear next to the capture path's own buffering. Two milliseconds against the
         * tens the round trip already costs.
         */
        const val DEFAULT_LOOKAHEAD_MS = 2f

        const val DEFAULT_RELEASE_MS = 120f
    }

    /** Frames of delay this stage adds. Small, but real — the caller should know. */
    val lookaheadFrames: Int = max(1, (lookaheadMs / 1000f * sampleRate).toInt())

    private val ceiling: Float = 10f.pow(ceilingDb / 20f)
    private val release: Float = exp(-1.0 / (releaseMs / 1000.0 * sampleRate)).toFloat()

    private val delay = FloatArray(lookaheadFrames * channels)
    private var delayIndex = 0

    /** Monotonically decreasing peaks, oldest at [dequeHead]. Capacity covers the full window. */
    private val dequeValues = FloatArray(lookaheadFrames + 2)
    private val dequePositions = LongArray(lookaheadFrames + 2)
    private var dequeHead = 0
    private var dequeSize = 0

    private var position = 0L
    private var gain = 1f

    fun reset() {
        delay.fill(0f)
        delayIndex = 0
        dequeHead = 0
        dequeSize = 0
        position = 0L
        gain = 1f
    }

    /**
     * Processes [frames] interleaved frames in place.
     *
     * Output is the input delayed by [lookaheadFrames]; the first call therefore emits that
     * many frames of silence before the audio starts. At two milliseconds this is inaudible,
     * and it is the price of the ceiling actually holding.
     */
    fun process(buffer: FloatArray, frames: Int) {
        val capacity = dequeValues.size

        for (frame in 0 until frames) {
            val base = frame * channels

            var peak = 0f
            for (channel in 0 until channels) {
                val magnitude = abs(buffer[base + channel])
                if (magnitude > peak) peak = magnitude
            }

            // Drop peaks that can no longer be the maximum, then append this one.
            while (dequeSize > 0) {
                val backIndex = (dequeHead + dequeSize - 1) % capacity
                if (dequeValues[backIndex] > peak) break
                dequeSize--
            }
            val insertIndex = (dequeHead + dequeSize) % capacity
            dequeValues[insertIndex] = peak
            dequePositions[insertIndex] = position
            dequeSize++

            // Retire anything that has already left the delay line.
            while (dequeSize > 0 && dequePositions[dequeHead] < position - lookaheadFrames) {
                dequeHead = (dequeHead + 1) % capacity
                dequeSize--
            }

            val windowPeak = dequeValues[dequeHead]
            val target = if (windowPeak > ceiling) ceiling / windowPeak else 1f

            // Down immediately — the peak it protects against is still lookahead frames away.
            // Up slowly, so a single transient does not duck the following phrase.
            gain = if (target < gain) target else target + release * (gain - target)

            // Swap the oldest frame out for the newest, and emit the old one at the new gain.
            for (channel in 0 until channels) {
                val slot = delayIndex + channel
                val delayed = delay[slot]
                delay[slot] = buffer[base + channel]
                buffer[base + channel] = (delayed * gain).coerceIn(-1f, 1f)
            }

            delayIndex += channels
            if (delayIndex >= delay.size) delayIndex = 0
            position++
        }
    }
}
