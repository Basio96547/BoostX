package com.example.boostx

import com.example.boostx.AudioController.Preset
import com.example.boostx.HardwareProfile.CodecTier
import com.example.boostx.HardwareProfile.Route
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The voicing maths both engines share. A mode only sounds the same in capture mode as on the
 * platform chain if these numbers are right in one place, so they are pinned here.
 */
class VoicingTest {

    private val hz = floatArrayOf(31f, 63f, 100f, 160f, 250f, 500f, 1000f, 2000f, 4000f, 10000f)

    private fun response(
        preset: Preset = Preset.BALANCED,
        features: Set<Feature> = Feature.ALL,
        route: Route = Route.WIRED,
        codec: CodecTier = CodecTier.UNKNOWN,
        attenuationDb: Float = 0f,
        enhance: Boolean = true,
        at: FloatArray = hz
    ) = Voicing.responseDb(Voicing.tone(enhance, preset, features, route, codec, attenuationDb), at)

    @Test
    fun `enhancement off leaves every frequency alone at any volume`() {
        for (preset in Preset.entries) {
            for (route in Route.entries) {
                val flat = response(preset, route = route, attenuationDb = 30f, enhance = false)
                assertArrayEquals("$preset on $route", FloatArray(hz.size), flat, 0f)
            }
        }
    }

    @Test
    fun `every voicing has the same number of filters`() {
        for (preset in Preset.entries) for (route in Route.entries) for (on in listOf(true, false)) {
            val tone = Voicing.tone(on, preset, Feature.ALL, route, CodecTier.UNKNOWN, 10f)
            assertEquals(Voicing.TONE_FILTERS, tone.size)
        }
    }

    @Test
    fun `the reference mode follows the preferred bass and stays gentle above it`() {
        val curve = response(Preset.BALANCED)
        assertTrue("31 Hz: ${curve[0]}", curve[0] in 2.5f..4.6f)
        for (i in 3 until hz.size) assertTrue("${hz[i]} Hz: ${curve[i]}", curve[i] in -1f..1f)
    }

    @Test
    fun `each mode does what its name says`() {
        val bass = Preset.entries.associateWith { response(it, at = floatArrayOf(50f))[0] }
        val voice = Preset.entries.associateWith { response(it, at = floatArrayOf(1800f))[0] }
        assertEquals(Preset.BASS, bass.maxByOrNull { it.value }?.key)
        assertEquals(Preset.VOCAL, voice.maxByOrNull { it.value }?.key)
        assertEquals(Preset.MOVIE, Preset.entries.maxByOrNull { it.space })
        assertEquals(Preset.NIGHT, Preset.entries.maxByOrNull { it.density })
    }

    @Test
    fun `cancelling a feature removes that part and nothing else`() {
        val full = response(Preset.ULTRA, attenuationDb = 25f)
        val noBass = response(Preset.ULTRA, Feature.ALL - Feature.BASS, attenuationDb = 25f)
        val noClarity = response(Preset.ULTRA, Feature.ALL - Feature.CLARITY, attenuationDb = 25f)
        val noFullness = response(Preset.ULTRA, Feature.ALL - Feature.FULLNESS, attenuationDb = 25f)

        assertTrue(full[1] - noBass[1] > 3f)
        assertEquals(full[8], noBass[8], 0.05f)
        assertTrue(full[8] - noClarity[8] > 1f)
        assertEquals(full[1], noClarity[1], 0.1f)
        assertArrayEquals(response(Preset.ULTRA), noFullness, 1e-3f)

        // The extras gone too, what is left of the reference mode is silence about the sound.
        assertArrayEquals(FloatArray(hz.size), response(Preset.BALANCED, emptySet(), attenuationDb = 25f), 0f)
    }

    /** ISO 226:2003, 80 against 60 phon, relative to 1 kHz. */
    @Test
    fun `low volume adds what the ear loses`() {
        val at = floatArrayOf(63f, 100f, 160f, 250f, 500f, 1000f, 4000f, 10000f)
        val loss = floatArrayOf(7.6f, 6.2f, 4.7f, 3.2f, 1.2f, 0f, 0f, 1.4f)
        // The speaker needs no reference offset, so 20 dB of volume is 20 dB of loudness.
        val loud = response(route = Route.SPEAKER, at = at)
        val quiet = response(route = Route.SPEAKER, attenuationDb = 20f, at = at)
        for (i in at.indices) assertEquals("${at[i]} Hz", loss[i], quiet[i] - loud[i], 0.8f)
    }

    @Test
    fun `fullness stops growing and headphones start later`() {
        assertArrayEquals(response(attenuationDb = 0f), response(attenuationDb = 15f), 1e-3f)
        assertTrue(response(attenuationDb = 25f)[1] > response(attenuationDb = 15f)[1] + 2f)
        assertArrayEquals(response(attenuationDb = 40f), response(attenuationDb = 60f), 1e-3f)
    }

    @Test
    fun `the built-in speaker is spared the bass it cannot play`() {
        val onWired = response(Preset.BASS)
        val onSpeaker = response(Preset.BASS, route = Route.SPEAKER)
        assertTrue("31 Hz: ${onSpeaker[0]}", onSpeaker[0] < -15f)
        assertTrue("160 Hz should carry the bass instead", onSpeaker[3] > onWired[3] + 1f)
        for (i in 6 until hz.size) assertEquals("${hz[i]} Hz", onWired[i], onSpeaker[i], 0.1f)
    }

    @Test
    fun `a lossy link pulls back only the air`() {
        val clean = response(Preset.ULTRA)
        val lossy = response(Preset.ULTRA, codec = CodecTier.A2DP_STANDARD)
        for (i in 0..7) assertEquals("${hz[i]} Hz", clean[i], lossy[i], 0.1f)
        assertTrue(lossy[9] < clean[9] - 0.2f)
    }

    @Test
    fun `headroom covers the extra energy and is never negative`() {
        assertEquals(0f, Voicing.headroomDb(emptyList()), 1e-3f)
        val cut = listOf(Voicing.Filter(Voicing.Shape.LOW_SHELF, 200f, -6f))
        assertEquals(0f, Voicing.headroomDb(cut), 0f)
        val lift = listOf(Voicing.Filter(Voicing.Shape.LOW_SHELF, 105f, 6f))
        assertTrue(Voicing.headroomDb(lift) in 1f..6f)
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
    fun `compression follows the volume down`() {
        for (band in Voicing.MBC_CUTOFFS.indices) {
            val loud = Voicing.mbcBand(band, 0.9f)
            val quiet = Voicing.mbcBand(band, 0.9f, quieterInputDb = 30f)
            assertEquals(loud.copy(thresholdDb = loud.thresholdDb - 30f), quiet)
        }
    }

    @Test
    fun `gaming mode and enhancement off both switch density off`() {
        val preset = Preset.ULTRA
        assertEquals(preset.density, Voicing.density(true, false, preset), 0f)
        assertEquals(0f, Voicing.density(true, true, preset), 0f)
        assertEquals(0f, Voicing.density(false, false, preset), 0f)
    }

    private fun depth(
        enhance: Boolean = true,
        gaming: Boolean = false,
        features: Set<Feature> = Feature.ALL,
        route: Route = Route.WIRED,
        spatializer: Boolean = false
    ) = Voicing.stereoDepth(enhance, gaming, Preset.MOVIE, features, route, spatializer)

    @Test
    fun `stereo depth is the mode's own and every off switch works`() {
        assertEquals(Preset.MOVIE.space, depth(), 0f)
        assertEquals(0f, depth(enhance = false), 0f)
        assertEquals(0f, depth(gaming = true), 0f)
        assertEquals(0f, depth(features = Feature.ALL - Feature.SPACE), 0f)
    }

    @Test
    fun `stereo depth is gentler on the speaker and under the system spatializer`() {
        assertEquals(depth() * 0.4f, depth(route = Route.SPEAKER), 1e-5f)
        assertEquals(depth() * 0.3f, depth(spatializer = true), 1e-5f)
    }

    @Test
    fun `whatever boost an older build saved now means on`() {
        assertEquals(0f, AudioController.migrateBoost(0f), 0f)
        for (saved in listOf(0.5f, 5f, 10f, 50f, 100f)) {
            assertEquals(AudioController.BOOST_ON, AudioController.migrateBoost(saved), 0f)
        }
    }
}
