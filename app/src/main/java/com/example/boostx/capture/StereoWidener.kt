package com.example.boostx.capture

/**
 * The software chain's stereo depth — the counterpart of the platform Virtualizer, so a preset
 * keeps its stage in capture mode.
 *
 * Mid/side widening: the side signal (what differs between the channels) is lifted while the
 * mid (what they share) is left alone, so the centre stays where it was and only the stage
 * grows. The lift is high-passed first. Wide bass costs headroom, sounds diffuse and collapses
 * badly on a mono speaker; below [SIDE_CUTOFF_HZ] the image is left exactly as recorded.
 *
 * Not the platform's binaural model — that is NXP's and not reproducible — but the same amount,
 * driven by the same [com.example.boostx.Voicing.stereoDepth].
 *
 * Stereo only: on any other layout it passes audio through untouched.
 */
internal class StereoWidener(sampleRate: Int, private val channels: Int) {

    private companion object {
        /** Side lift at full depth: +4.6 dB on the content that actually differs. */
        const val MAX_SIDE_LIFT = 0.7f

        const val SIDE_CUTOFF_HZ = 150f
    }

    private val sideHighPass = Biquad.highPass(SIDE_CUTOFF_HZ, sampleRate)

    /** 0 (off) to 1. */
    var depth: Float = 0f

    /** Lift as last applied; a change ramps across one block. */
    private var appliedLift = 0f

    fun reset() {
        sideHighPass.reset()
        appliedLift = 0f
    }

    /** Processes [frames] interleaved frames in place. */
    fun process(buffer: FloatArray, frames: Int) {
        if (channels != 2 || frames <= 0) return
        val target = depth.coerceIn(0f, 1f) * MAX_SIDE_LIFT
        // Fully off and settled: leave every sample bit-exact rather than round-trip it
        // through mid/side.
        if (target == 0f && appliedLift == 0f) return

        val step = (target - appliedLift) / frames
        var lift = appliedLift
        for (frame in 0 until frames) {
            lift += step
            val i = frame * 2
            val left = buffer[i]
            val right = buffer[i + 1]
            val side = (left - right) * 0.5f
            val extra = lift * sideHighPass.process(side)
            buffer[i] = left + extra
            buffer[i + 1] = right - extra
        }
        appliedLift = target
    }
}
