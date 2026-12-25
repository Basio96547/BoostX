package com.example.boostx

import com.example.boostx.AudioController.Preset
import com.example.boostx.HardwareProfile.CodecTier
import com.example.boostx.HardwareProfile.Route
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.sin

/**
 * The numbers the platform effect is given, played through a model of that effect. A phone adds
 * its own speaker and amplifier on top, so this proves the arithmetic and not the listening.
 */
class PlatformChainTest {

    /** Flattened, ordinary and dynamic masters: each one stresses the limiter differently. */
    private val songs = listOf(2.2, 1.0, 0.4).map { song(it) }

    /** What [AudioController.BOOST_ON] comes to on the most capable phone the app knows. */
    private val fullestBoostDb = mapOf(Route.WIRED to 8.4f, Route.BLUETOOTH to 7.2f, Route.SPEAKER to 4.2f)

    private fun chain(
        preset: Preset,
        route: Route,
        boostDb: Float = 0f,
        attenuationDb: Float = 0f,
        gaming: Boolean = false
    ) = PlatformChain.of(
        Voicing.tone(true, preset, Feature.ALL, route, CodecTier.UNKNOWN, attenuationDb),
        Voicing.density(true, gaming, preset), boostDb, route, attenuationDb, gaming
    )

    private fun play(input: DoubleArray, chain: PlatformChain) = process(
        input,
        ModelChain(
            // The effect rounds the block up to a power of two samples.
            blockSize = (chain.frameMs * SAMPLE_RATE / 1000).toInt().let { Integer.highestOneBit(it - 1) * 2 },
            inputGainDb = chain.inputGainDb,
            eqCutoffs = PlatformChain.BAND_EDGES,
            eqGainsDb = chain.eqGainsDb,
            bands = chain.mbc.mapIndexed { i, b ->
                ModelBand(
                    Voicing.MBC_CUTOFFS[i], b.thresholdDb, b.ratio, b.kneeDb, b.attackMs, b.releaseMs, b.postGainDb
                )
            },
            limiter = ModelBand(
                0f, chain.limiterThresholdDb, PlatformChain.LIMITER_RATIO, 0f,
                PlatformChain.LIMITER_ATTACK_MS, PlatformChain.LIMITER_RELEASE_MS, 0f
            )
        )
    )

    private fun tone(hz: Double, levelDb: Double) =
        DoubleArray(SAMPLE_RATE) { linear(levelDb) * sin(2 * PI * hz * it / SAMPLE_RATE) }

    /** Level once the compressors have settled. */
    private fun settledDb(x: DoubleArray) = db(rms(x.copyOfRange(x.size / 2, x.size)))

    private fun DoubleArray.turnedDown(byDb: Float) = DoubleArray(size) { this[it] * linear(-byDb.toDouble()) }

    @Test
    fun `the bands rise, reach past hearing and fit the effect`() {
        val edges = PlatformChain.BAND_EDGES
        assertEquals(edges.sorted().distinct(), edges)
        assertTrue(edges.last() >= SAMPLE_RATE / 2)
        assertTrue("${edges.size} bands", edges.size <= 128)
    }

    @Test
    fun `the platform effect sounds like the software filters`() {
        for (preset in listOf(Preset.BASS, Preset.VOCAL)) for (gaming in listOf(false, true)) {
            val filters = Voicing.tone(true, preset, Feature.ALL, Route.WIRED, CodecTier.UNKNOWN, 0f)
            // Density off, to hear the tone stage alone.
            val chain = PlatformChain.of(filters, 0f, 0f, Route.WIRED, 0f, gaming)
            for (hz in listOf(40.0, 60.0, 90.0, 150.0, 300.0, 1000.0, 3200.0, 8000.0, 14000.0)) {
                val input = tone(hz, -30.0)
                val expected = Voicing.responseDb(filters, floatArrayOf(hz.toFloat()))[0] + chain.inputGainDb
                assertEquals(
                    "$preset at $hz Hz, gaming $gaming", expected.toDouble(),
                    settledDb(play(input, chain)) - settledDb(input), if (gaming) 1.5 else 0.6
                )
            }
        }
    }

    @Test
    fun `no mode distorts a song by itself`() {
        for (preset in Preset.entries) for (route in fullestBoostDb.keys) for (song in songs) {
            val distance = distanceToClippingNoise(play(song, chain(preset, route)))
            assertTrue("$preset on $route: $distance dB", distance > 50)
        }
    }

    @Test
    fun `boost makes a song louder and keeps its distortion down`() {
        for (preset in Preset.entries) for ((route, boost) in fullestBoostDb) {
            for (song in songs) {
                val distance = distanceToClippingNoise(play(song, chain(preset, route, boost)))
                assertTrue("$preset on $route at full volume: $distance dB", distance > 25)
            }
            val ordinary = songs[1]
            val gain = db(rms(play(ordinary, chain(preset, route, boost)))) - db(rms(play(ordinary, chain(preset, route))))
            assertTrue("$preset on $route: only $gain dB louder", gain > 1.5)
        }
    }

    @Test
    fun `boost is clean and complete below full volume`() {
        for (preset in Preset.entries) for (song in songs) {
            val input = song.turnedDown(15f)
            val plain = play(input, chain(preset, Route.WIRED, 0f, 15f))
            val boosted = play(input, chain(preset, Route.WIRED, 8.4f, 15f))
            assertEquals("$preset", Double.POSITIVE_INFINITY, distanceToClippingNoise(boosted), 0.0)
            assertEquals("$preset", 8.4, db(rms(boosted)) - db(rms(plain)), 0.5)
        }
    }

    @Test
    fun `the night mode brings quiet and loud together at any volume`() {
        for (attenuation in listOf(0f, 30f)) {
            val chain = chain(Preset.NIGHT, Route.WIRED, attenuationDb = attenuation)
            fun level(db: Double) = settledDb(play(tone(440.0, db).turnedDown(attenuation), chain))
            val gap = level(-6.0) - level(-34.0)
            assertTrue("28 dB apart became $gap dB at -$attenuation dB", gap < 15)
        }
    }

    @Test
    fun `a headset that sets its own volume gets the full-scale settings`() {
        val quiet = chain(Preset.NIGHT, Route.BLUETOOTH, attenuationDb = 30f)
        val loud = chain(Preset.NIGHT, Route.BLUETOOTH)
        assertEquals(loud.mbc, quiet.mbc)
        assertEquals(loud.limiterThresholdDb, quiet.limiterThresholdDb, 0f)
    }

    @Test
    fun `gaming mode is the faster chain and does not compress`() {
        val music = chain(Preset.ULTRA, Route.WIRED)
        val gaming = chain(Preset.ULTRA, Route.WIRED, gaming = true)
        assertTrue(gaming.frameMs < music.frameMs)
        assertTrue(gaming.mbc.all { it.ratio == 1f && it.postGainDb == 0f })
    }
}
