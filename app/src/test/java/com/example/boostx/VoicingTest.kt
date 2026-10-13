package com.example.boostx

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The voicing maths both engines share. A preset only sounds the same in capture mode as on
 * the platform chain if these numbers are right in one place, so they are pinned here.
 */
class VoicingTest {

    private val wired = HardwareProfile.Route.WIRED
    private val speaker = HardwareProfile.Route.SPEAKER
    private val unknownCodec = HardwareProfile.CodecTier.UNKNOWN

    @Test
    fun `enhancement off means a flat curve whatever the preset and boost`() {
        for (preset in AudioController.Preset.entries) {
            val curve = Voicing.eqCurve(false, preset, 100, wired, unknownCodec)
            assertArrayEquals(FloatArray(Voicing.EQ_CUTOFFS.size), curve, 0f)
        }
    }

    @Test
    fun `tone lift follows the boost across the full scale`() {
        assertEquals(0, Voicing.toneLiftFor(0f))
        assertEquals(50, Voicing.toneLiftFor(5f))
        assertEquals(100, Voicing.toneLiftFor(AudioController.MAX_BOOST_PERCENT))
        assertEquals(100, Voicing.toneLiftFor(40f))
        assertEquals(0, Voicing.toneLiftFor(-3f))
    }

    @Test
    fun `the built-in speaker gets a fraction of the sub and nothing else changes`() {
        val preset = AudioController.Preset.BASS
        val onWired = Voicing.eqCurve(true, preset, 80, wired, unknownCodec)
        val onSpeaker = Voicing.eqCurve(true, preset, 80, speaker, unknownCodec)

        assertTrue(onSpeaker[0] < onWired[0])
        assertEquals(onWired[0] * 0.35f, onSpeaker[0], 1e-4f)
        for (band in 1 until Voicing.EQ_CUTOFFS.size) {
            assertEquals("band $band", onWired[band], onSpeaker[band], 0f)
        }
    }

    @Test
    fun `a lossy link pulls back only the air lifts`() {
        val preset = AudioController.Preset.ULTRA
        val clean = Voicing.eqCurve(true, preset, 100, wired, unknownCodec)
        val lossy = Voicing.eqCurve(true, preset, 100, wired, HardwareProfile.CodecTier.A2DP_STANDARD)
        val scale = HardwareProfile.airScaleFor(HardwareProfile.CodecTier.A2DP_STANDARD)

        for (band in 0..3) assertEquals("band $band", clean[band], lossy[band], 0f)
        for (band in 4..5) {
            val expected = if (clean[band] > 0f) clean[band] * scale else clean[band]
            assertEquals("band $band", expected, lossy[band], 1e-4f)
        }
    }

    @Test
    fun `zero density is a unity compressor`() {
        for (band in Voicing.MBC_CUTOFFS.indices) {
            val params = Voicing.mbcBand(band, 0f)
            assertEquals(1f, params.ratio, 0f)
            assertEquals(0f, params.postGainDb, 0f)
        }
    }

    @Test
    fun `gaming mode and enhancement off both switch density off`() {
        val preset = AudioController.Preset.ULTRA
        assertEquals(preset.density, Voicing.density(true, false, preset), 0f)
        assertEquals(0f, Voicing.density(true, true, preset), 0f)
        assertEquals(0f, Voicing.density(false, false, preset), 0f)
    }

    @Test
    fun `balance trims only the far channel and never boosts`() {
        assertEquals(0f, Voicing.balanceTrimDb(0, 0), 0f)
        assertEquals(0f, Voicing.balanceTrimDb(0, 1), 0f)
        assertEquals(-Voicing.BALANCE_MAX_CUT_DB, Voicing.balanceTrimDb(100, 0), 1e-4f)
        assertEquals(0f, Voicing.balanceTrimDb(100, 1), 0f)
        assertEquals(-Voicing.BALANCE_MAX_CUT_DB / 2f, Voicing.balanceTrimDb(-50, 1), 1e-4f)
        assertEquals(0f, Voicing.balanceTrimDb(-50, 0), 0f)
        for (balance in -100..100 step 25) {
            for (channel in 0..1) assertTrue(Voicing.balanceTrimDb(balance, channel) <= 0f)
        }
    }

    @Test
    fun `headroom is seventy percent of the largest lift and never negative`() {
        assertEquals(0f, Voicing.eqHeadroomDb(floatArrayOf(-3f, -1f, 0f, -2f, -1f, -4f)), 0f)
        assertEquals(4.2f, Voicing.eqHeadroomDb(floatArrayOf(6f, 0f, 2f, 0f, 0f, 0f)), 1e-4f)
    }

    @Test
    fun `stereo depth is off without enhancement and in gaming mode`() {
        val preset = AudioController.Preset.MOVIE
        assertEquals(0f, Voicing.stereoDepth(false, false, preset, 100, wired, false), 0f)
        assertEquals(0f, Voicing.stereoDepth(true, true, preset, 100, wired, false), 0f)
        assertTrue(Voicing.stereoDepth(true, false, preset, 100, wired, false) > 0f)
    }

    @Test
    fun `stereo depth mixes the boost lift with the preset stage`() {
        val preset = AudioController.Preset.MOVIE
        val expected = (0.5f * 0.6f + preset.space * 0.4f)
        assertEquals(expected, Voicing.stereoDepth(true, false, preset, 50, wired, false), 1e-5f)
    }

    @Test
    fun `stereo depth is gentler on the speaker and under the system spatializer`() {
        val preset = AudioController.Preset.MOVIE
        val headphones = Voicing.stereoDepth(true, false, preset, 100, wired, false)
        assertEquals(headphones * 0.4f, Voicing.stereoDepth(true, false, preset, 100, speaker, false), 1e-5f)
        assertEquals(headphones * 0.3f, Voicing.stereoDepth(true, false, preset, 100, wired, true), 1e-5f)
        assertTrue(Voicing.stereoDepth(true, false, preset, 100, wired, false) <= 1f)
    }

    @Test
    fun `legacy boost values are rescaled once`() {
        assertEquals(5f, AudioController.migrateBoost(50f), 0f)
        assertEquals(7.5f, AudioController.migrateBoost(7.5f), 0f)
        assertEquals(AudioController.MAX_BOOST_PERCENT, AudioController.migrateBoost(100f), 0f)
    }
}
