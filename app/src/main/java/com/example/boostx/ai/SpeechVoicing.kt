package com.example.boostx.ai

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.log10
import kotlin.math.pow

/**
 * The enhancement half of the chain. GTCRN removes noise; it does not make the survivor
 * *sound better*, and material that has just had a noise floor stripped out of it usually
 * sounds thin and a little dull because the masking that was flattering it is gone.
 *
 * This stage puts that back, in the order that matters:
 *
 *  1. **High-pass at 80 Hz** — handling thumps and desk rumble sit below speech and only eat
 *     headroom. The model has no reason to remove them; they are not noise, they are signal.
 *  2. **Presence bell at 2.6 kHz** — the consonant band. This is what makes speech
 *     *intelligible* rather than merely loud.
 *  3. **Air shelf at 5.5 kHz** — kept well under the 8 kHz Nyquist of a 16 kHz stream so the
 *     shelf is a shelf and not a resonance climbing the band edge.
 *  4. **Auto gain** toward −20 dBFS, the same target [com.example.boostx.AudioController] uses
 *     for playback, so a cleaned recording lands where the rest of the app expects it.
 *  5. **Peak limiter** at −1 dBFS, last, so nothing above can undo it.
 *
 * All of it is per-sample and branch-light: about a dozen multiplies per sample against the
 * model's ~2 000, so it costs nothing next to the inference it follows.
 */
internal class SpeechVoicing(
    private val sampleRate: Int = Stft.SAMPLE_RATE
) {
    companion object {
        private const val HIGH_PASS_HZ = 80f
        private const val PRESENCE_HZ = 2600f
        private const val PRESENCE_MAX_DB = 4f
        private const val AIR_HZ = 5500f
        private const val AIR_MAX_DB = 3f

        /** Mirrors `AudioController.TARGET_LOUDNESS_DBFS` — one loudness target for the app. */
        private const val TARGET_DBFS = -20f

        private const val AGC_MAX_BOOST_DB = 18f
        private const val AGC_MAX_CUT_DB = 12f

        /** Below this the frame is silence or room tone; hold gain instead of chasing it up. */
        private const val AGC_SILENCE_DBFS = -55f

        private const val LIMITER_CEILING_DBFS = -1f
        private const val LIMITER_ATTACK_MS = 1.5f
        private const val LIMITER_RELEASE_MS = 80f
        private const val ENVELOPE_ATTACK_MS = 10f
        private const val ENVELOPE_RELEASE_MS = 300f

        private fun timeConstant(ms: Float, sampleRate: Int): Float =
            exp(-1.0 / (ms / 1000.0 * sampleRate)).toFloat()

        private fun dbToLinear(db: Float): Float = 10f.pow(db / 20f)
    }

    /** 0 = bypass the voicing entirely, 1 = full. Rebuilds the filters when it changes. */
    var strength: Float = 1f
        set(value) {
            val clamped = value.coerceIn(0f, 1f)
            if (clamped != field) {
                field = clamped
                rebuild()
            }
        }

    /** When false the auto-gain stage is skipped and only tone plus limiting apply. */
    var autoGainEnabled: Boolean = true

    private var highPass = Biquad.highPass(HIGH_PASS_HZ, sampleRate)
    private var presence = Biquad.peaking(PRESENCE_HZ, PRESENCE_MAX_DB, sampleRate, q = 1.1f)
    private var air = Biquad.highShelf(AIR_HZ, AIR_MAX_DB, sampleRate)

    private val envelopeAttack = timeConstant(ENVELOPE_ATTACK_MS, sampleRate)
    private val envelopeRelease = timeConstant(ENVELOPE_RELEASE_MS, sampleRate)
    private val limiterAttack = timeConstant(LIMITER_ATTACK_MS, sampleRate)
    private val limiterRelease = timeConstant(LIMITER_RELEASE_MS, sampleRate)
    private val ceilingLinear = dbToLinear(LIMITER_CEILING_DBFS)

    private var envelope = 0f
    private var agcGain = 1f
    private var limiterGain = 1f

    private fun rebuild() {
        highPass = Biquad.highPass(HIGH_PASS_HZ, sampleRate)
        presence = Biquad.peaking(PRESENCE_HZ, PRESENCE_MAX_DB * strength, sampleRate, q = 1.1f)
        air = Biquad.highShelf(AIR_HZ, AIR_MAX_DB * strength, sampleRate)
    }

    fun reset() {
        highPass.reset()
        presence.reset()
        air.reset()
        envelope = 0f
        agcGain = 1f
        limiterGain = 1f
    }

    /** Processes [count] samples of [buffer] starting at [offset], in place. */
    fun process(buffer: FloatArray, offset: Int = 0, count: Int = buffer.size - offset) {
        if (strength <= 0f && !autoGainEnabled) {
            limitOnly(buffer, offset, count)
            return
        }

        for (i in offset until offset + count) {
            var x = highPass.process(buffer[i])
            x = presence.process(x)
            x = air.process(x)

            if (autoGainEnabled) {
                // Envelope follows peaks quickly and decays slowly, so the gain reacts to a
                // phrase rather than to individual syllables.
                val magnitude = abs(x)
                val coeff = if (magnitude > envelope) envelopeAttack else envelopeRelease
                envelope = magnitude + coeff * (envelope - magnitude)

                if (envelope > 1e-6f) {
                    val envelopeDb = 20f * log10(envelope)
                    if (envelopeDb > AGC_SILENCE_DBFS) {
                        val wantedDb = (TARGET_DBFS - envelopeDb)
                            .coerceIn(-AGC_MAX_CUT_DB, AGC_MAX_BOOST_DB) * strength
                        val wanted = dbToLinear(wantedDb)
                        // Same slow coefficient in both directions: an audible gain ramp is
                        // worse than being a decibel off for another hundred milliseconds.
                        agcGain += (wanted - agcGain) * (1f - envelopeRelease)
                    }
                }
                x *= agcGain
            }

            buffer[i] = limit(x)
        }
    }

    private fun limitOnly(buffer: FloatArray, offset: Int, count: Int) {
        for (i in offset until offset + count) buffer[i] = limit(buffer[i])
    }

    private fun limit(x: Float): Float {
        val magnitude = abs(x)
        val target = if (magnitude > ceilingLinear) ceilingLinear / magnitude else 1f
        // Clamp down immediately, recover slowly — a limiter that releases fast pumps.
        val coeff = if (target < limiterGain) limiterAttack else limiterRelease
        limiterGain = target + coeff * (limiterGain - target)
        return (x * limiterGain).coerceIn(-1f, 1f)
    }
}
