package com.example.boostx.capture

import com.example.boostx.HardwareProfile
import com.example.boostx.Voicing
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
 * Everything that shapes the sound comes from [Voicing], the code the platform chain uses too,
 * and the staging matches it: headroom cut → tone → multiband density → stereo depth → make-up
 * gain and balance → the limiter last, so nothing above it can undo the ceiling.
 *
 * Interleaved stereo float throughout, at whatever rate the capture is running — 48 kHz on both
 * target devices. Never resampled: playback is full-band music and video.
 *
 * Settings change while audio plays, so no change is allowed to click: filters keep their state
 * when their curve moves, and every gain ramps across one block to its new value.
 */
internal class PlaybackChain(
    private val sampleRate: Int,
    private val channels: Int = 2
) {
    /** One complete set of voicing parameters, built off the audio thread and handed over whole. */
    class Settings(
        val curve: FloatArray,
        val density: Float,
        val gainDb: Float,
        val balance: Int,
        val stereoDepth: Float = 0f
    )

    private companion object {
        val EDGES = Voicing.EQ_CUTOFFS

        fun dbToLinear(db: Float): Float = 10f.pow(db / 20f)
    }

    /** Per-band tone in dB, one entry per [Voicing.EQ_CUTOFFS] band. */
    var curve: FloatArray = FloatArray(EDGES.size)
        set(value) {
            field = value.copyOf(EDGES.size)
            updateFilters()
        }

    /** Multiband density, 0 (off) to 1 — see [Voicing.density]. */
    var density: Float = 0f
        set(value) {
            field = value
            compressor.configure(value)
        }

    /** Make-up gain in dB, already clamped to the route's budget by the caller. */
    var gainDb: Float = 0f

    /** −100 (hard left) … 0 … 100 (hard right). */
    var balance: Int = 0

    /** Stereo depth, 0 (off) to 1 — see [Voicing.stereoDepth]. */
    var stereoDepth: Float
        get() = widener.depth
        set(value) {
            widener.depth = value
        }

    /**
     * One filter bank per channel. The outer bands are shelves and the inner four are bells
     * centred on the geometric mean of their edges — geometric because hearing is logarithmic in
     * frequency, so the arithmetic midpoint of 3200 and 8000 would sit noticeably high in the
     * band it is meant to cover.
     */
    private val filters = Array(channels) { Array(EDGES.size) { band -> filterFor(band, 0f) } }

    private val compressor = MultibandCompressor(sampleRate, channels)
    private val widener = StereoWidener(sampleRate, channels)
    private val limiter = LookaheadLimiter(sampleRate, channels, HardwareProfile.LIMITER_CEILING_DB)

    /** The gains as last applied; each block ramps from these to the current targets. */
    private var appliedPreGain = 1f
    private val appliedOutGain = FloatArray(channels) { 1f }

    /** False until the first block, which starts at its targets instead of ramping into them. */
    private var primed = false

    /** Frames of delay the chain adds, all of it the limiter's lookahead. */
    val latencyFrames: Int get() = limiter.lookaheadFrames

    fun update(settings: Settings) {
        curve = settings.curve
        density = settings.density
        gainDb = settings.gainDb
        balance = settings.balance
        stereoDepth = settings.stereoDepth
    }

    private fun filterFor(band: Int, gain: Float): Biquad = when (band) {
        0 -> Biquad.lowShelf(EDGES[0], gain, sampleRate)
        EDGES.lastIndex -> Biquad.highShelf(EDGES[band - 1], gain, sampleRate)
        else -> Biquad.peaking(sqrt(EDGES[band - 1] * EDGES[band]), gain, sampleRate, q = 1.1f)
    }

    private fun updateFilters() {
        for (band in EDGES.indices) {
            val target = filterFor(band, curve[band])
            for (channel in 0 until channels) filters[channel][band].copyCoefficientsFrom(target)
        }
    }

    fun reset() {
        filters.forEach { bank -> bank.forEach { it.reset() } }
        compressor.reset()
        widener.reset()
        limiter.reset()
        primed = false
    }

    /** Make-up gain, half the headroom back, and the balance trim, for one channel. */
    private fun outGainFor(channel: Int, headroomDb: Float): Float =
        dbToLinear(gainDb + headroomDb * 0.5f + Voicing.balanceTrimDb(balance, channel))

    /**
     * Processes [frames] interleaved frames in place.
     *
     * The limiter runs as its own pass over the result, because it needs to see ahead of the
     * sample it is currently emitting. That costs [latencyFrames] of delay and is what makes the
     * ceiling a guarantee rather than an aspiration — see [LookaheadLimiter].
     */
    fun process(buffer: FloatArray, frames: Int) {
        if (frames <= 0) return

        val headroomDb = Voicing.eqHeadroomDb(curve)
        val preGain = dbToLinear(-headroomDb)
        if (!primed) {
            appliedPreGain = preGain
            for (channel in 0 until channels) appliedOutGain[channel] = outGainFor(channel, headroomDb)
            primed = true
        }

        // Tone, with the headroom cut ramped in.
        val preStep = (preGain - appliedPreGain) / frames
        var pre = appliedPreGain
        for (frame in 0 until frames) {
            pre += preStep
            val base = frame * channels
            for (channel in 0 until channels) {
                var x = buffer[base + channel]
                for (filter in filters[channel]) x = filter.process(x)
                buffer[base + channel] = x * pre
            }
        }
        appliedPreGain = preGain

        if (compressor.active) compressor.process(buffer, frames)
        widener.process(buffer, frames)

        // Make-up gain and balance, ramped per channel.
        for (channel in 0 until channels) {
            val target = outGainFor(channel, headroomDb)
            val step = (target - appliedOutGain[channel]) / frames
            var gain = appliedOutGain[channel]
            for (frame in 0 until frames) {
                gain += step
                buffer[frame * channels + channel] *= gain
            }
            appliedOutGain[channel] = target
        }

        limiter.process(buffer, frames)
    }
}
