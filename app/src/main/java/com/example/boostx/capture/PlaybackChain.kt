package com.example.boostx.capture

import com.example.boostx.HardwareProfile
import com.example.boostx.Voicing
import kotlin.math.pow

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
 * gain → the limiter last, so nothing above it can undo the ceiling.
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
        val tone: List<Voicing.Filter>,
        val density: Float,
        val gainDb: Float,
        val stereoDepth: Float = 0f
    )

    private companion object {
        fun dbToLinear(db: Float): Float = 10f.pow(db / 20f)
    }

    /** The mode's tone, always [Voicing.TONE_FILTERS] filters — see [Voicing.tone]. */
    var tone: List<Voicing.Filter> = emptyList()
        set(value) {
            if (value == field) return
            field = value
            headroomDb = Voicing.headroomDb(value)
            value.forEachIndexed { i, filter ->
                val target = Biquad.of(filter, sampleRate)
                for (channel in 0 until channels) filters[channel][i].copyCoefficientsFrom(target)
            }
        }

    private var headroomDb = 0f

    /** Multiband density, 0 (off) to 1 — see [Voicing.density]. */
    var density: Float = 0f
        set(value) {
            field = value
            compressor.configure(value)
        }

    /** Make-up gain in dB, already clamped to the route's budget by the caller. */
    var gainDb: Float = 0f

    /** Stereo depth, 0 (off) to 1 — see [Voicing.stereoDepth]. */
    var stereoDepth: Float
        get() = widener.depth
        set(value) {
            widener.depth = value
        }

    /** One filter bank per channel; every filter starts as an identity. */
    private val filters = Array(channels) {
        Array(Voicing.TONE_FILTERS) { Biquad.peaking(1000f, 0f, sampleRate) }
    }

    private val compressor = MultibandCompressor(sampleRate, channels)
    private val widener = StereoWidener(sampleRate, channels)
    private val limiter = LookaheadLimiter(sampleRate, channels, HardwareProfile.LIMITER_CEILING_DB)

    /**
     * True while the compare button is held: the original comes out instead, sample for sample.
     * The chain keeps running underneath, so letting go returns to it mid-song.
     */
    var bypassed: Boolean = false

    /** The input, held back exactly as long as the limiter holds back the processed sound. */
    private val originalDelay = FloatArray(limiter.lookaheadFrames * channels)
    private var originalDelayIndex = 0

    /** One block of the original, lined up with the processed one. */
    private var original = FloatArray(0)

    /** Share of the processed sound in the output as last applied; ramps like the gains. */
    private var appliedWet = 1f

    /** The gains as last applied; each block ramps from these to the current targets. */
    private var appliedPreGain = 1f
    private var appliedOutGain = 1f

    /** False until the first block, which starts at its targets instead of ramping into them. */
    private var primed = false

    /** Frames of delay the chain adds, all of it the limiter's lookahead. */
    val latencyFrames: Int get() = limiter.lookaheadFrames

    fun update(settings: Settings) {
        tone = settings.tone
        density = settings.density
        gainDb = settings.gainDb
        stereoDepth = settings.stereoDepth
    }

    fun reset() {
        filters.forEach { bank -> bank.forEach { it.reset() } }
        compressor.reset()
        widener.reset()
        limiter.reset()
        originalDelay.fill(0f)
        originalDelayIndex = 0
        primed = false
    }

    /**
     * Processes [frames] interleaved frames in place.
     *
     * The limiter runs as its own pass over the result, because it needs to see ahead of the
     * sample it is currently emitting. That costs [latencyFrames] of delay and is what makes the
     * ceiling a guarantee rather than an aspiration — see [LookaheadLimiter].
     */
    fun process(buffer: FloatArray, frames: Int) {
        if (frames <= 0) return

        val preGain = dbToLinear(-headroomDb)
        val outGain = dbToLinear(gainDb)
        val wet = if (bypassed) 0f else 1f
        if (!primed) {
            appliedWet = wet
            appliedPreGain = preGain
            appliedOutGain = outGain
            primed = true
        }

        keepOriginal(buffer, frames * channels)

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

        val outStep = (outGain - appliedOutGain) / frames
        var out = appliedOutGain
        for (frame in 0 until frames) {
            out += outStep
            for (channel in 0 until channels) buffer[frame * channels + channel] *= out
        }
        appliedOutGain = outGain

        limiter.process(buffer, frames)

        if (wet == 1f && appliedWet == 1f) return
        val wetStep = (wet - appliedWet) / frames
        var share = appliedWet
        for (frame in 0 until frames) {
            share += wetStep
            for (i in frame * channels until (frame + 1) * channels) {
                buffer[i] = original[i] + (buffer[i] - original[i]) * share
            }
        }
        appliedWet = wet
    }

    /** Runs whether or not it is needed, so the original is there the moment compare is pressed. */
    private fun keepOriginal(buffer: FloatArray, samples: Int) {
        if (original.size < samples) original = FloatArray(samples)
        for (i in 0 until samples) {
            original[i] = originalDelay[originalDelayIndex]
            originalDelay[originalDelayIndex] = buffer[i]
            originalDelayIndex = (originalDelayIndex + 1) % originalDelay.size
        }
    }
}
