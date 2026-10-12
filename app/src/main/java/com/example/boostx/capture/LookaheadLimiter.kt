package com.example.boostx.capture

import com.example.boostx.HardwareProfile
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
 * on a full-scale tone at +12 dB of make-up gain, the naive version overshot by 0.46 dB.
 *
 * The fix is to delay the audio and decide the gain from what is *about to* come out — and to
 * spend that lookahead on a smooth attack rather than a jump:
 *
 *  1. every incoming frame gets the gain it would need on its own (`ceiling / peak`, or 1);
 *  2. a sliding minimum holds the smallest such gain across the last `lookahead + 1` frames;
 *  3. a moving average of that minimum, over the same window, is the gain actually applied to
 *     the frame leaving the delay line.
 *
 * Every minimum inside the average covers the frame being emitted, so the average can never
 * exceed the gain that frame needs: the ceiling holds exactly. Because it is an average, the
 * gain glides down across the whole lookahead instead of stepping on one sample — a gain step is
 * a discontinuity in the waveform, heard as a click on every transient the limiter catches.
 * Recovery is slower still, because a limiter that releases quickly pumps.
 *
 * The sliding minimum is a monotonic deque and the average a running sum, so the whole thing is
 * O(1) per frame rather than a rescan of the window.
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
        const val DEFAULT_CEILING_DB = HardwareProfile.LIMITER_CEILING_DB

        /**
         * Long enough to glide the gain down before a transient arrives, short enough to
         * disappear next to the capture path's own buffering. Two milliseconds against the
         * tens the round trip already costs.
         */
        const val DEFAULT_LOOKAHEAD_MS = 2f

        const val DEFAULT_RELEASE_MS = 120f
    }

    /** Frames of delay this stage adds. Small, but real — the caller should know. */
    val lookaheadFrames: Int = max(1, (lookaheadMs / 1000f * sampleRate).toInt())

    /** Frames the minimum and the average both span: the emitted frame plus the lookahead. */
    private val window = lookaheadFrames + 1

    private val ceiling: Float = 10f.pow(ceilingDb / 20f)
    private val release: Float = exp(-1.0 / (releaseMs / 1000.0 * sampleRate)).toFloat()

    private val delay = FloatArray(lookaheadFrames * channels)
    private var delayIndex = 0

    /** Required gains in ascending order from [dequeHead]; the head is the window's minimum. */
    private val dequeValues = FloatArray(window + 1)
    private val dequePositions = LongArray(window + 1)
    private var dequeHead = 0
    private var dequeSize = 0

    /** The last [window] sliding minima and their sum, for the moving average. */
    private val minima = FloatArray(window)
    private var minimaIndex = 0
    private var minimaSum = 0.0

    private var position = 0L
    private var gain = 1f

    init {
        reset()
    }

    fun reset() {
        delay.fill(0f)
        delayIndex = 0
        dequeHead = 0
        dequeSize = 0
        // Before the first frame there was silence, and silence needs no reduction.
        minima.fill(1f)
        minimaIndex = 0
        minimaSum = window.toDouble()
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
            val required = if (peak > ceiling) ceiling / peak else 1f

            // Drop gains that can no longer be the minimum, then append this one.
            while (dequeSize > 0) {
                val backIndex = (dequeHead + dequeSize - 1) % capacity
                if (dequeValues[backIndex] < required) break
                dequeSize--
            }
            val insertIndex = (dequeHead + dequeSize) % capacity
            dequeValues[insertIndex] = required
            dequePositions[insertIndex] = position
            dequeSize++

            // Retire anything older than the frame now leaving the delay line.
            while (dequePositions[dequeHead] < position - lookaheadFrames) {
                dequeHead = (dequeHead + 1) % capacity
                dequeSize--
            }
            val windowMin = dequeValues[dequeHead]

            minimaSum += windowMin - minima[minimaIndex]
            minima[minimaIndex] = windowMin
            minimaIndex = (minimaIndex + 1) % window
            val smoothed = (minimaSum / window).toFloat()

            // Down as fast as the average allows; up slowly, so a single transient does not
            // duck the following phrase. Either way the gain never rises above `smoothed`.
            gain = if (smoothed < gain) smoothed else smoothed + release * (gain - smoothed)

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
