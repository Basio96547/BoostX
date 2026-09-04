package com.example.boostx.capture

import com.example.boostx.ai.Biquad
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * BoostX's voicing, reimplemented in software so it can run *inside* the captured stream.
 *
 * The app's normal engine attaches `DynamicsProcessing` to the global session and lets the
 * platform do the arithmetic. That is not available here, and not because of an oversight:
 * system-wide capture works by attaching a muting `DynamicsProcessing` to every playing app's
 * session, and an app cannot both weaponise that API against other sessions and rely on it for
 * its own tone without the two fighting. So in capture mode the platform effects stand down
 * entirely and this takes over.
 *
 * Signal order matches the platform chain it replaces: tone, then balance, then make-up gain,
 * then loudness, then the limiter last so nothing above it can undo the ceiling.
 *
 * Interleaved stereo float throughout, at whatever rate the capture is running — 48 kHz on both
 * target devices. Unlike the neural path this never resamples: playback is full-band music and
 * video, and dropping it to 16 kHz to match a speech model would be vandalism.
 */
internal class PlaybackChain(
    private val sampleRate: Int,
    private val channels: Int = 2
) {
    companion object {
        /**
         * Band edges, identical to `AudioController.EQ_CUTOFFS`, so a preset sounds the same
         * whichever engine is running it.
         */
        val BAND_EDGES = floatArrayOf(120f, 320f, 1000f, 3200f, 8000f, 20000f)

        /** True-peak ceiling, matching `HardwareProfile.LIMITER_CEILING_DB`. */
        private const val LIMITER_CEILING_DB = -1f

        /** Balance at ±100 attenuates the far channel by this much, as the platform chain does. */
        private const val BALANCE_MAX_CUT_DB = 30f

        private const val TARGET_LOUDNESS_DBFS = -20f
        private const val LOUDNESS_MAX_BOOST_DB = 6f
        private const val LOUDNESS_MAX_CUT_DB = 12f
        private const val LOUDNESS_SILENCE_DBFS = -60f

        /** Loudness is measured over this window, not per sample. ~50 ms at 48 kHz. */
        private const val LOUDNESS_WINDOW_MS = 50f

        private fun timeConstant(ms: Float, sampleRate: Int): Float =
            exp(-1.0 / (ms / 1000.0 * sampleRate)).toFloat()

        private fun dbToLinear(db: Float): Float = 10f.pow(db / 20f)
    }

    /** Per-band tone in dB, one entry per [BAND_EDGES]. Take it straight from a preset curve. */
    var curve: FloatArray = FloatArray(BAND_EDGES.size)
        set(value) {
            field = value.copyOf(BAND_EDGES.size)
            rebuild()
        }

    /** Make-up gain in dB, already clamped to the route's budget by the caller. */
    var gainDb: Float = 0f

    /** −100 (hard left) … 0 … 100 (hard right). */
    var balance: Int = 0

    var autoLoudness: Boolean = false

    private var filters: Array<Array<Biquad>> = emptyArray()

    private val limiter = LookaheadLimiter(sampleRate, channels, LIMITER_CEILING_DB)
    private val loudnessCoeff = timeConstant(LOUDNESS_WINDOW_MS, sampleRate)

    private var loudnessMeanSquare = 0f
    private var loudnessGain = 1f

    /** Frames of delay the chain adds, all of it the limiter's lookahead. */
    val latencyFrames: Int get() = limiter.lookaheadFrames

    init {
        rebuild()
    }

    /**
     * Builds one filter bank per channel.
     *
     * The outer bands are shelves and the inner four are bells centred on the geometric mean of
     * their edges — geometric because hearing is logarithmic in frequency, so the arithmetic
     * midpoint of 3200 and 8000 would sit noticeably high in the band it is meant to cover.
     */
    private fun rebuild() {
        filters = Array(channels) {
            Array(BAND_EDGES.size) { band ->
                val gain = curve.getOrElse(band) { 0f }
                when (band) {
                    0 -> Biquad.lowShelf(BAND_EDGES[0], gain, sampleRate)
                    BAND_EDGES.lastIndex -> Biquad.highShelf(BAND_EDGES[band - 1], gain, sampleRate)
                    else -> {
                        val centre = sqrt(BAND_EDGES[band - 1] * BAND_EDGES[band])
                        Biquad.peaking(centre, gain, sampleRate, q = 1.1f)
                    }
                }
            }
        }
    }

    fun reset() {
        filters.forEach { bank -> bank.forEach { it.reset() } }
        limiter.reset()
        loudnessMeanSquare = 0f
        loudnessGain = 1f
    }

    /** Attenuation for [channel] from the balance control, in linear gain. */
    private fun balanceGain(channel: Int): Float {
        if (balance == 0 || channels < 2) return 1f
        val cutDb = abs(balance) / 100f * BALANCE_MAX_CUT_DB
        val isLeft = channel == 0
        val cutThisChannel = if (balance < 0) !isLeft else isLeft
        return if (cutThisChannel) dbToLinear(-cutDb) else 1f
    }

    /**
     * Processes [frames] interleaved frames in place.
     *
     * Tone, balance and make-up gain run per sample; the limiter then runs as its own pass over
     * the result, because it needs to see ahead of the sample it is currently emitting. That
     * costs [latencyFrames] of delay and is what makes the ceiling a guarantee rather than an
     * aspiration — see [LookaheadLimiter].
     */
    fun process(buffer: FloatArray, frames: Int) {
        val makeUp = dbToLinear(gainDb)
        val balanceGains = FloatArray(channels) { balanceGain(it) }

        for (frame in 0 until frames) {
            val base = frame * channels

            for (channel in 0 until channels) {
                var x = buffer[base + channel]
                for (filter in filters[channel]) x = filter.process(x)
                buffer[base + channel] = x * balanceGains[channel] * makeUp
            }

            if (autoLoudness) {
                val gain = updateLoudness(buffer, base)
                for (channel in 0 until channels) buffer[base + channel] *= gain
            }
        }

        limiter.process(buffer, frames)
    }

    /**
     * Slow RMS-driven trim toward [TARGET_LOUDNESS_DBFS].
     *
     * Bounded much tighter upward than downward on purpose: pulling a loud track down is
     * transparent, while pushing a quiet one up also pushes its noise floor up, and on film
     * material a quiet passage is usually quiet because it was meant to be.
     */
    private fun updateLoudness(buffer: FloatArray, base: Int): Float {
        var sum = 0f
        for (channel in 0 until channels) {
            val sample = buffer[base + channel]
            sum += sample * sample
        }
        val instant = sum / channels
        loudnessMeanSquare = instant + loudnessCoeff * (loudnessMeanSquare - instant)

        val rms = sqrt(max(loudnessMeanSquare, 1e-12f))
        val levelDb = 20f * log10(rms)
        if (levelDb > LOUDNESS_SILENCE_DBFS) {
            val wantedDb = (TARGET_LOUDNESS_DBFS - levelDb)
                .coerceIn(-LOUDNESS_MAX_CUT_DB, LOUDNESS_MAX_BOOST_DB)
            val wanted = dbToLinear(wantedDb)
            loudnessGain += (wanted - loudnessGain) * (1f - loudnessCoeff)
        }
        return loudnessGain
    }
}
