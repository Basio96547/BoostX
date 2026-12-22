package com.example.boostx

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * The voicing maths both engines share.
 *
 * BoostX has two signal paths — the platform `DynamicsProcessing` chain in [AudioController] and
 * the software chain that takes over during system-wide capture — and a preset has to sound the
 * same on either. That only holds if they compute their parameters in one place, so every number
 * that shapes the sound lives here and both engines read it.
 *
 * Pure functions throughout: no [android.content.Context], so the whole thing runs on the JVM.
 */
object Voicing {

    /** Upper cutoff of each tone band, ascending (sub · low-mid · mid · presence · detail · air). */
    val EQ_CUTOFFS = floatArrayOf(120f, 320f, 1000f, 3200f, 8000f, 20000f)

    /** Upper cutoff of each multiband-compressor band (low · mid · high). */
    val MBC_CUTOFFS = floatArrayOf(200f, 2000f, 20000f)

    /** Balance at ±100 (hard left/right) attenuates the far channel by this many dB. */
    const val BALANCE_MAX_CUT_DB = 30f

    /** Low bass on a micro-speaker only buys distortion, so the sub band is scaled back this far. */
    private const val SPEAKER_SUB_SCALE = 0.35f

    /** Widening off headphones stays gentle: two speakers centimetres apart cannot image much. */
    private const val SPEAKER_DEPTH_SCALE = 0.4f

    /**
     * When the platform spatializer is already widening this output, stand down to a fraction:
     * two widening stages in series smear the centre image rather than doubling the effect.
     */
    private const val SPATIALIZER_DEPTH_SCALE = 0.3f

    /**
     * Clarity + depth lift, 0–100, derived from the boost. Not a separate control: a harder boost
     * automatically earns more presence, air, sub and stage.
     */
    fun toneLiftFor(boostLevel: Float): Int =
        (boostLevel / AudioController.MAX_BOOST_PERCENT * 100f).roundToInt().coerceIn(0, 100)

    fun isSpeakerRoute(route: HardwareProfile.Route): Boolean =
        route == HardwareProfile.Route.SPEAKER || route == HardwareProfile.Route.EARPIECE

    fun isHeadphoneRoute(route: HardwareProfile.Route): Boolean =
        route == HardwareProfile.Route.WIRED ||
            route == HardwareProfile.Route.USB ||
            route == HardwareProfile.Route.BLUETOOTH ||
            route == HardwareProfile.Route.BLUETOOTH_LE

    /**
     * Stereo depth, 0 (none) to 1 — the platform Virtualizer's strength over 1000, and the
     * software widener's amount. Mixes the boost-driven lift with the preset's own stage, then
     * scales for the output and for a platform spatializer already at work. Off in gaming mode:
     * widening is a crossfeed trick, and it smears the positional cues a game depends on.
     */
    fun stereoDepth(
        enhance: Boolean,
        gamingMode: Boolean,
        preset: AudioController.Preset,
        toneLift: Int,
        route: HardwareProfile.Route,
        spatializerActive: Boolean
    ): Float {
        if (!enhance || gamingMode) return 0f
        val mix = (toneLift / 100f * 0.6f + preset.space * 0.4f).coerceIn(0f, 1f)
        val routeScale = if (isHeadphoneRoute(route)) 1f else SPEAKER_DEPTH_SCALE
        val spatialScale = if (spatializerActive) SPATIALIZER_DEPTH_SCALE else 1f
        return mix * routeScale * spatialScale
    }

    /**
     * Final tone curve in dB, one entry per [EQ_CUTOFFS] band, built in two layers:
     *
     *  1. the preset voicing plus the clarity/depth tilt that tracks [toneLift], with the sub band
     *     scaled back on the built-in speaker;
     *  2. a codec-aware trim of the top two bands, because lifting air over a lossy link amplifies
     *     the codec's own artefacts more than it reveals detail.
     *
     * All zeros when enhancement is off — the tone stage then has nothing to do.
     */
    fun eqCurve(
        enhance: Boolean,
        preset: AudioController.Preset,
        toneLift: Int,
        route: HardwareProfile.Route,
        codecTier: HardwareProfile.CodecTier
    ): FloatArray {
        val gains = FloatArray(EQ_CUTOFFS.size)
        if (!enhance) return gains

        val lift = toneLift / 100f
        val subScale = if (isSpeakerRoute(route)) SPEAKER_SUB_SCALE else 1f
        val base = preset.curve

        gains[0] = (base[0] + 5.0f * lift) * subScale   // sub      — depth
        gains[1] = base[1] + 0.8f * lift - 2.5f * lift  // low-mid  — depth adds body, clarity de-muds
        gains[2] = base[2] - 0.5f * lift                // mid      — anchor
        gains[3] = base[3] + 2.0f * lift                // presence
        gains[4] = base[4] + 3.0f * lift                // detail
        gains[5] = base[5] + 2.0f * lift                // air

        val airScale = HardwareProfile.airScaleFor(codecTier)
        if (airScale < 1f) {
            // Only pull *lifts* back — a cut in the top octave is never the codec's problem.
            for (i in 4..5) if (gains[i] > 0f) gains[i] *= airScale
        }
        return gains
    }

    /**
     * Headroom pulled out ahead of the tone stage so its boosts cannot clip before the limiter.
     * Half of it is given back with the make-up gain, which keeps a lifted curve from also
     * reading as a louder one.
     */
    fun eqHeadroomDb(gains: FloatArray): Float = max(0f, gains.maxOrNull() ?: 0f) * 0.7f

    /**
     * Multiband density, 0 (off) to 1. Off in gaming mode: compression's attack smears exactly
     * the transients a game needs to land on time.
     */
    fun density(enhance: Boolean, gamingMode: Boolean, preset: AudioController.Preset): Float =
        if (enhance && !gamingMode) preset.density else 0f

    /** One multiband-compressor band. At `density = 0` the ratio is 1 and the band is a plain gain. */
    class MbcBand(
        val attackMs: Float,
        val releaseMs: Float,
        val ratio: Float,
        val thresholdDb: Float,
        val kneeDb: Float,
        val postGainDb: Float
    )

    fun mbcBand(index: Int, density: Float): MbcBand = MbcBand(
        attackMs = if (index == 0) 8f else 4f,
        releaseMs = if (index == 0) 120f else 80f,
        ratio = 1f + density * 3f,
        thresholdDb = -12f - density * 18f,
        kneeDb = 6f,
        postGainDb = density * 2f
    )

    /** Per-channel trim for the balance control, in dB (0 or negative). Channel 0 = left. */
    fun balanceTrimDb(balance: Int, channel: Int): Float {
        if (balance == 0) return 0f
        val cutDb = abs(balance.coerceIn(-100, 100)) / 100f * BALANCE_MAX_CUT_DB
        val isLeft = channel == 0
        val cutThisChannel = if (balance < 0) !isLeft else isLeft
        return if (cutThisChannel) -cutDb else 0f
    }
}
