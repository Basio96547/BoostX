package com.example.boostx.capture

import com.example.boostx.Voicing
import kotlin.math.exp
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.pow

/**
 * The multiband density stage, in software — the counterpart of the platform chain's MBC, so a
 * preset keeps its density when system-wide capture takes over.
 *
 * Three bands split at [Voicing.MBC_CUTOFFS] with fourth-order Linkwitz-Riley crossovers. Each
 * crossover's low and high outputs sum to an all-pass, and the low band — which never meets the
 * upper crossover — is run through that crossover's all-pass instead. So with every band at
 * unity the three sum back to a pure all-pass: flat magnitude, nothing coloured by the split.
 *
 * Every band's settings come from [Voicing.mbcBand], the same numbers the platform MBC is given,
 * and the gain computer is the platform's own: hard compression above the knee, the quadratic
 * knee segment inside it, untouched below. Detection is stereo-linked per band, so a band
 * compressing never pulls the image sideways.
 */
internal class MultibandCompressor(private val sampleRate: Int, private val channels: Int) {

    private companion object {
        const val BANDS = 3

        /** Detector floor, ≈ −200 dB: keeps the logarithm finite in digital silence. */
        const val MIN_POWER = 1e-20f
    }

    /** Fourth-order Linkwitz-Riley section: two identical Butterworth biquads in series. */
    private class Lr4(factory: () -> Biquad) {
        private val first = factory()
        private val second = factory()

        fun process(x: Float): Float = second.process(first.process(x))

        fun reset() {
            first.reset()
            second.reset()
        }
    }

    /** One channel's band split. */
    private class Split(sampleRate: Int, lowCut: Float, midCut: Float) {
        val low = Lr4 { Biquad.lowPass(lowCut, sampleRate) }
        val aboveLow = Lr4 { Biquad.highPass(lowCut, sampleRate) }
        val mid = Lr4 { Biquad.lowPass(midCut, sampleRate) }
        val high = Lr4 { Biquad.highPass(midCut, sampleRate) }
        val lowPhase = Biquad.allPass(midCut, sampleRate)

        fun reset() {
            low.reset()
            aboveLow.reset()
            mid.reset()
            high.reset()
            lowPhase.reset()
        }
    }

    private val splits = Array(channels) {
        Split(sampleRate, Voicing.MBC_CUTOFFS[0], Voicing.MBC_CUTOFFS[1])
    }

    private val attack = FloatArray(BANDS)
    private val release = FloatArray(BANDS)
    private val ratio = FloatArray(BANDS) { 1f }
    private val thresholdDb = FloatArray(BANDS)
    private val kneeDb = FloatArray(BANDS)
    private val postGainDb = FloatArray(BANDS)

    /** Smoothed, stereo-linked signal power per band. */
    private val envelope = FloatArray(BANDS)
    private val bandGain = FloatArray(BANDS) { 1f }
    private val bandSamples = Array(BANDS) { FloatArray(channels) }

    /** False at density 0 — the caller skips the stage entirely rather than run a unity split. */
    var active: Boolean = false
        private set

    init {
        configure(0f)
    }

    fun configure(density: Float) {
        active = density > 0f
        for (band in 0 until BANDS) {
            val params = Voicing.mbcBand(band, density)
            attack[band] = coefficient(params.attackMs)
            release[band] = coefficient(params.releaseMs)
            ratio[band] = params.ratio
            thresholdDb[band] = params.thresholdDb
            kneeDb[band] = params.kneeDb
            postGainDb[band] = params.postGainDb
        }
    }

    private fun coefficient(timeMs: Float): Float =
        exp(-1.0 / (timeMs / 1000.0 * sampleRate)).toFloat()

    fun reset() {
        splits.forEach { it.reset() }
        envelope.fill(0f)
        bandGain.fill(1f)
    }

    /** Processes [frames] interleaved frames in place. */
    fun process(buffer: FloatArray, frames: Int) {
        for (frame in 0 until frames) {
            val base = frame * channels

            for (channel in 0 until channels) {
                val x = buffer[base + channel]
                val split = splits[channel]
                val aboveLow = split.aboveLow.process(x)
                bandSamples[0][channel] = split.lowPhase.process(split.low.process(x))
                bandSamples[1][channel] = split.mid.process(aboveLow)
                bandSamples[2][channel] = split.high.process(aboveLow)
            }

            for (band in 0 until BANDS) {
                var power = 0f
                for (channel in 0 until channels) {
                    val s = bandSamples[band][channel]
                    val p = s * s
                    if (p > power) power = p
                }
                val previous = envelope[band]
                val coef = if (power > previous) attack[band] else release[band]
                val smoothed = power + coef * (previous - power)
                envelope[band] = smoothed
                bandGain[band] = gainFor(band, smoothed)
            }

            for (channel in 0 until channels) {
                buffer[base + channel] =
                    bandSamples[0][channel] * bandGain[0] +
                    bandSamples[1][channel] * bandGain[1] +
                    bandSamples[2][channel] * bandGain[2]
            }
        }
    }

    /** The platform MBC's gain computer, including its post-gain, as a linear factor. */
    private fun gainFor(band: Int, power: Float): Float {
        val levelDb = 10f * log10(max(power, MIN_POWER))
        val threshold = thresholdDb[band]
        val halfKnee = kneeDb[band] / 2f
        val slope = 1f / ratio[band] - 1f

        val changeDb = when {
            levelDb > threshold + halfKnee -> slope * (levelDb - threshold)
            halfKnee > 0f && levelDb > threshold - halfKnee -> {
                val t = levelDb - threshold + halfKnee
                slope * t * t / (halfKnee * 4f)
            }
            else -> 0f
        }
        return 10f.pow((changeDb + postGainDb[band]) / 20f)
    }
}
