package com.example.boostx

import android.content.SharedPreferences
import com.example.boostx.capture.Biquad
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * A part of the sound the listener can cancel. All of them are on in every mode; the amounts are
 * the mode's business, never a control.
 */
enum class Feature(val key: String, val labelRes: Int, val hintRes: Int) {
    BASS("feature_bass", R.string.feature_bass, R.string.feature_bass_hint),
    CLARITY("feature_clarity", R.string.feature_clarity, R.string.feature_clarity_hint),
    SPACE("feature_space", R.string.feature_space, R.string.feature_space_hint),

    /** Keeps bass and air audible when the volume is low. */
    FULLNESS("feature_fullness", R.string.feature_fullness, R.string.feature_fullness_hint);

    companion object {
        val ALL: Set<Feature> = entries.toSet()

        fun load(prefs: SharedPreferences, prefix: String = ""): Set<Feature> =
            entries.filterTo(mutableSetOf()) { prefs.getBoolean(prefix + it.key, true) }
    }
}

/**
 * The voicing maths both engines share.
 *
 * BoostX has two signal paths — the platform `DynamicsProcessing` chain in [AudioController] and
 * the software chain that takes over during system-wide capture — and a mode has to sound the
 * same on either. That only holds if they compute their parameters in one place, so every number
 * that shapes the sound lives here and both engines read it.
 *
 * What the numbers rest on:
 *  - Bass: Olive, Welti & McMullin (AES 2013) found listeners prefer about +6.6 dB below 105 Hz
 *    on loudspeakers and about 2 dB less on headphones.
 *  - Low volume: the ISO 226:2003 equal-loudness contours between 80 and 60 phon — about 0.37 dB
 *    at 63 Hz and 0.07 dB at 10 kHz for every dB the volume is turned down.
 *  - Density: Croghan, Arehart & Kates found mild compression harmless to music and heavy
 *    compression not, so only the movie and night modes compress in earnest.
 *
 * Pure functions throughout: no [android.content.Context], so the whole thing runs on the JVM.
 */
object Voicing {

    enum class Shape { LOW_SHELF, BELL, HIGH_SHELF, LOW_CUT }

    /** One tone filter. The software chain runs it; the platform chain is given its response. */
    data class Filter(val shape: Shape, val hz: Float, val gainDb: Float = 0f, val q: Float = 1f)

    /** Leaves the sound alone: a bell collapses to an exact identity at 0 dB. */
    private val NOTHING = Filter(Shape.BELL, 1000f)

    /** [tone] always returns this many filters, so a running chain can keep each one's state. */
    const val TONE_FILTERS = 10

    /** The rate responses are computed for; at 44.1 kHz they differ only above 15 kHz. */
    private const val SAMPLE_RATE = 48000

    /** Upper cutoff of each multiband-compressor band (low · mid · high). */
    val MBC_CUTOFFS = floatArrayOf(200f, 2000f, 20000f)

    /** Widening off headphones stays gentle: two speakers centimetres apart cannot image much. */
    private const val SPEAKER_DEPTH_SCALE = 0.4f

    /**
     * When the platform spatializer is already widening this output, stand down to a fraction:
     * two widening stages in series smear the centre image rather than doubling the effect.
     */
    private const val SPATIALIZER_DEPTH_SCALE = 0.3f

    /** Headphones reach a normal listening level this far below maximum; phone speakers at it. */
    private const val HEADPHONE_REFERENCE_DB = 15f

    /** Past this the contours call for more bass than an amplifier has to give. */
    private const val MAX_FULLNESS_DROP_DB = 25f

    fun isSpeakerRoute(route: HardwareProfile.Route): Boolean =
        route == HardwareProfile.Route.SPEAKER || route == HardwareProfile.Route.EARPIECE

    fun isBluetoothRoute(route: HardwareProfile.Route): Boolean =
        route == HardwareProfile.Route.BLUETOOTH || route == HardwareProfile.Route.BLUETOOTH_LE

    fun isHeadphoneRoute(route: HardwareProfile.Route): Boolean =
        route == HardwareProfile.Route.WIRED ||
            route == HardwareProfile.Route.USB ||
            isBluetoothRoute(route)

    /**
     * Stereo depth, 0 (none) to 1 — the platform Virtualizer's strength over 1000, and the
     * software widener's amount. The mode's own stage, scaled for the output and for a platform
     * spatializer already at work. Off in gaming mode: widening is a crossfeed trick, and it
     * smears the positional cues a game depends on.
     */
    fun stereoDepth(
        enhance: Boolean,
        gamingMode: Boolean,
        preset: AudioController.Preset,
        features: Set<Feature>,
        route: HardwareProfile.Route,
        spatializerActive: Boolean
    ): Float {
        if (!enhance || gamingMode || Feature.SPACE !in features) return 0f
        val routeScale = if (isHeadphoneRoute(route)) 1f else SPEAKER_DEPTH_SCALE
        val spatialScale = if (spatializerActive) SPATIALIZER_DEPTH_SCALE else 1f
        return preset.space * routeScale * spatialScale
    }

    /**
     * The tone of a mode on an output, as [TONE_FILTERS] filters.
     *
     * @param attenuationDb how far the media volume is below its maximum, in dB
     */
    fun tone(
        enhance: Boolean,
        preset: AudioController.Preset,
        features: Set<Feature>,
        route: HardwareProfile.Route,
        codecTier: HardwareProfile.CodecTier,
        attenuationDb: Float
    ): List<Filter> {
        if (!enhance) return List(TONE_FILTERS) { NOTHING }

        val speaker = isSpeakerRoute(route)
        val bass = if (Feature.BASS in features) preset.bassDb else 0f
        val clarity = if (Feature.CLARITY in features) preset.clarity else 0f
        val drop = if (Feature.FULLNESS in features) {
            (attenuationDb - if (speaker) 0f else HEADPHONE_REFERENCE_DB).coerceIn(0f, MAX_FULLNESS_DROP_DB)
        } else 0f
        // Lifting air over a lossy link amplifies the codec's artefacts more than it reveals detail.
        val air = HardwareProfile.airScaleFor(codecTier)

        // What a phone speaker cannot play it only turns into heat and rattle. Taking it out
        // leaves the amplifier free for what is audible — including the bass one octave up.
        val protection = if (speaker) Filter(Shape.LOW_CUT, 75f, q = Biquad.BUTTERWORTH_Q) else NOTHING

        return listOf(
            if (speaker) Filter(Shape.LOW_SHELF, 200f, bass * 0.75f) else Filter(Shape.LOW_SHELF, 105f, bass),
            Filter(Shape.BELL, 300f, -1.5f * clarity),
            Filter(Shape.BELL, 1800f, preset.voiceDb, q = 0.8f),
            Filter(Shape.BELL, 3200f, 4f * clarity),
            Filter(Shape.HIGH_SHELF, 9000f, 3f * clarity * air),
            // Two low shelves and a high one land within 0.6 dB of the contours at every point.
            Filter(Shape.LOW_SHELF, 116f, 0.213f * drop),
            Filter(Shape.LOW_SHELF, 406f, 0.181f * drop),
            Filter(Shape.HIGH_SHELF, 9000f, 0.11f * drop * air),
            protection,
            protection
        )
    }

    /** What [filters] do together at each of [frequencies], in dB. */
    fun responseDb(filters: List<Filter>, frequencies: FloatArray): FloatArray {
        val sections = filters.filter { it != NOTHING }.map { Biquad.of(it, SAMPLE_RATE) }
        return FloatArray(frequencies.size) { i ->
            sections.sumOf { it.magnitudeDb(frequencies[i], SAMPLE_RATE).toDouble() }.toFloat()
        }
    }

    /** Third-octave points for weighing a curve against music. */
    private val MUSIC_HZ = FloatArray(30) { 25f * 2f.pow(it / 3f) }

    /** Share of a typical song's energy around each of [MUSIC_HZ]: full below 500 Hz, then falling. */
    private val MUSIC_ENERGY = FloatArray(MUSIC_HZ.size) {
        val f = MUSIC_HZ[it]
        1f / (1 + (80f / f).pow(2)) / (1 + (f / 500f).pow(1.2f))
    }

    /**
     * Headroom to take out ahead of the tone stage: how much louder these filters make a typical
     * song. With it a mode changes the character of the sound and not its level, so comparing it
     * with the original is fair and the limiter is left with only the boost to deal with.
     */
    fun headroomDb(filters: List<Filter>): Float {
        val response = responseDb(filters, MUSIC_HZ)
        var lifted = 0f
        for (i in response.indices) lifted += MUSIC_ENERGY[i] * 10f.pow(response[i] / 10f)
        return max(0f, 10f * log10(lifted / MUSIC_ENERGY.sum()))
    }

    /**
     * Multiband density, 0 (off) to 1. Off in gaming mode: compression's attack smears exactly
     * the transients a game needs to land on time.
     */
    fun density(enhance: Boolean, gamingMode: Boolean, preset: AudioController.Preset): Float =
        if (enhance && !gamingMode) preset.density else 0f

    /** One multiband-compressor band. At `density = 0` the ratio is 1 and the band is a plain gain. */
    data class MbcBand(
        val attackMs: Float,
        val releaseMs: Float,
        val ratio: Float,
        val thresholdDb: Float,
        val kneeDb: Float,
        val postGainDb: Float
    )

    /** Music carries less level the higher the band, so the thresholds step down with it. */
    private val MBC_THRESHOLDS_DB = floatArrayOf(-12f, -14f, -20f)

    /** Slow in the bass: anything faster follows the waveform itself and distorts it. */
    private val MBC_ATTACK_MS = floatArrayOf(20f, 10f, 5f)
    private val MBC_RELEASE_MS = floatArrayOf(200f, 120f, 80f)

    /**
     * @param quieterInputDb how much Android has already turned the signal down before this stage.
     * The thresholds follow it, or the night mode would do nothing at night-time volume.
     */
    fun mbcBand(index: Int, density: Float, quieterInputDb: Float = 0f): MbcBand = MbcBand(
        attackMs = MBC_ATTACK_MS[index],
        releaseMs = MBC_RELEASE_MS[index],
        ratio = 1f + density * 3f,
        thresholdDb = MBC_THRESHOLDS_DB[index] - density * 18f - quieterInputDb,
        kneeDb = 6f,
        // Squared: next to nothing for music, a real lift for the whispers of the night mode.
        postGainDb = density * density * 10f
    )
}
