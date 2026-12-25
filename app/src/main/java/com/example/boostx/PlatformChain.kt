package com.example.boostx

import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * Every number the platform `DynamicsProcessing` effect is given, worked out without touching
 * Android so the unit tests can run them through a model of the effect. [AudioController] only
 * writes them.
 */
data class PlatformChain(
    /** Preferred length of the effect's processing block. Fixed once the effect is open. */
    val frameMs: Float,
    val inputGainDb: Float,
    /** One gain per [BAND_EDGES] band. */
    val eqGainsDb: List<Float>,
    /** One entry per [Voicing.MBC_CUTOFFS] band; the make-up gain is included. */
    val mbc: List<Voicing.MbcBand>,
    val limiterThresholdDb: Float
) {
    companion object {
        /**
         * The effect applies one flat gain per band and rounds the edges to its FFT bins. The
         * default 10 ms block has 94 Hz bins, too wide to shape the bass with. 20 ms halves
         * them, and what it adds in delay — about 10 ms — is too little to see against a video.
         * Gaming mode keeps the short block because it is the faster one.
         */
        private const val FINE_FRAME_MS = 20f
        private const val FAST_FRAME_MS = 10f

        const val LIMITER_RATIO = 20f
        const val LIMITER_ATTACK_MS = 2f
        const val LIMITER_RELEASE_MS = 120f

        /**
         * The AOSP limiter — the one behind the effect on both target devices — measures the RMS
         * of each block rather than its peaks, so peaks ride above the threshold by their crest
         * factor. The unit tests put these values to songs from flattened to dynamic. A small
         * speaker needs more room: without its deep bass, the peaks that remain stand out further.
         */
        private const val LIMITER_THRESHOLD_DB = -4f
        private const val SPEAKER_LIMITER_THRESHOLD_DB = -6f

        /** Boost drives more of the song into the limiter, so it gets this much more room for peaks. */
        private const val BOOST_LIMITER_MARGIN_DB = 2f

        /** Width of an FFT bin at [FINE_FRAME_MS], which the effect rounds up to 1024 samples. */
        private const val BIN_HZ = 48000f / 1024f

        /** The last FFT bin of each EQ band: one bin wide in the bass, a third of an octave above. */
        private val LAST_BINS: List<Int> = buildList {
            var bin = 1
            while (bin * BIN_HZ < 20000f) {
                add(bin)
                bin = max(bin + 1, (bin * 2f.pow(1f / 3f)).roundToInt())
            }
        }

        /**
         * Upper edges of the EQ bands. Each sits a quarter bin below its last bin, where the
         * effect's rounding finds that bin in the short block as well as in the long one. The
         * edge past every audible frequency is there because bins above it miss the input gain.
         */
        val BAND_EDGES: List<Float> = LAST_BINS.map { (it - 0.25f) * BIN_HZ } + 24000f

        private val BAND_CENTERS = FloatArray(BAND_EDGES.size) {
            val first = if (it == 0) 1 else LAST_BINS[it - 1] + 1
            (first + (LAST_BINS.getOrNull(it) ?: 512)) / 2f * BIN_HZ
        }

        fun of(
            tone: List<Voicing.Filter>,
            density: Float,
            boostGainDb: Float,
            route: HardwareProfile.Route,
            attenuationDb: Float,
            gamingMode: Boolean
        ): PlatformChain {
            // Android applies the media volume before this effect sees the signal. Bluetooth is
            // the exception: the headset turns itself down and the signal stays at full scale.
            val quieterInputDb = if (Voicing.isBluetoothRoute(route)) 0f else attenuationDb.coerceIn(0f, 40f)
            return PlatformChain(
                frameMs = if (gamingMode) FAST_FRAME_MS else FINE_FRAME_MS,
                // A signal that has been turned down already has its headroom.
                inputGainDb = -max(0f, Voicing.headroomDb(tone) - quieterInputDb),
                // Tenths of a dB: inaudible, and it spares a call to the audio server per band
                // when a change is smaller than that.
                eqGainsDb = Voicing.responseDb(tone, BAND_CENTERS).map { (it * 10).roundToInt() / 10f },
                mbc = Voicing.MBC_CUTOFFS.indices.map { i ->
                    val band = Voicing.mbcBand(i, density, quieterInputDb)
                    band.copy(postGainDb = band.postGainDb + boostGainDb)
                },
                limiterThresholdDb = min(boostGainDb / 2, BOOST_LIMITER_MARGIN_DB).let { margin ->
                    (if (Voicing.isSpeakerRoute(route)) SPEAKER_LIMITER_THRESHOLD_DB else LIMITER_THRESHOLD_DB) - margin
                }
            )
        }
    }
}
