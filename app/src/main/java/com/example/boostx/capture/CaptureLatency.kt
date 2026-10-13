package com.example.boostx.capture

/**
 * Sizes the playback buffer from what actually happens, not from a guess.
 *
 * A fixed buffer has to be sized for the worst moment the device will ever have, and then pays
 * that latency all the time. This one starts small and grows a step each time the track runs
 * dry, which settles on the smallest size this device, this route and this load can sustain.
 * It never shrinks on its own: probing downward would buy the latency back one audible dropout
 * at a time.
 *
 * Two kinds of underrun say nothing about the size the buffer needs, and are not counted:
 *
 *  - those right after a capture stream starts, while the system's capture pipeline fills —
 *    its first audio arrives tens of milliseconds after the track is already playing;
 *  - the rest of a burst. Underruns arrive in clusters when one capture period is late, and
 *    on the S25 Ultra they came in pairs twenty milliseconds apart; counted one by one, each
 *    late period cost two steps instead of one.
 *
 * Both are handled the same way: after a start, and after each step, the tuner stays quiet for
 * [settleMs] and then takes a fresh baseline.
 *
 * Pure, so the policy can be tested without audio hardware; time is passed in.
 */
internal class LatencyTuner(
    floorFrames: Int,
    private val stepFrames: Int,
    private val capacityFrames: Int,
    private val settleMs: Long = DEFAULT_SETTLE_MS
) {
    companion object {
        const val DEFAULT_SETTLE_MS = 1000L
    }

    /** The buffer size the track should run at, in frames. */
    var targetFrames: Int = floorFrames.coerceIn(1, capacityFrames)
        private set

    private var lastUnderruns = -1
    private var quietUntilMs = Long.MIN_VALUE

    /** A capture stream (re)started at [nowMs]: let it settle before judging the buffer. */
    fun restart(nowMs: Long) {
        lastUnderruns = -1
        quietUntilMs = nowMs + settleMs
    }

    /**
     * Feeds the track's cumulative underrun count. Returns true when the target moved and the
     * caller should apply it.
     */
    fun onUnderrunCount(count: Int, nowMs: Long): Boolean {
        if (nowMs < quietUntilMs || lastUnderruns < 0 || count < lastUnderruns) {
            // Settling, first reading, or a new track whose counter started again from zero:
            // whatever happened so far is the baseline.
            lastUnderruns = count
            return false
        }
        if (count == lastUnderruns) return false
        lastUnderruns = count
        // The rest of this burst belongs to the step just taken.
        quietUntilMs = nowMs + settleMs
        val next = (targetFrames + stepFrames).coerceAtMost(capacityFrames)
        if (next == targetFrames) return false
        targetFrames = next
        return true
    }
}

internal object CaptureLatency {

    /**
     * How late the processed copy reaches the output, in milliseconds, from one capture
     * timestamp and one playback timestamp taken together.
     *
     * Capture frame `i` was captured at `recordNanos + (i − recordFrame) / rate`. It is written
     * to the track at index `writtenAtRecordStart + i`, comes out of the chain `chainDelayFrames`
     * later, and is presented at `trackNanos + (that index − trackFrame) / rate`. The difference
     * no longer depends on `i`, which is what lets a single pair of timestamps measure the whole
     * path: both buffers, whatever is queued in them, and the limiter's lookahead.
     *
     * What it cannot see is the system's own capture pipeline ahead of the record timestamp —
     * the mixing of other apps into the capture — so this is a floor on the delay a listener
     * hears, not the whole of it.
     *
     * @param writtenAtRecordStart frames already written to the track when the current capture
     *   stream started, so record and track positions can be compared.
     */
    fun estimateMs(
        recordFrame: Long,
        recordNanos: Long,
        trackFrame: Long,
        trackNanos: Long,
        writtenAtRecordStart: Long,
        chainDelayFrames: Int,
        sampleRate: Int
    ): Double {
        val frames = writtenAtRecordStart + chainDelayFrames + recordFrame - trackFrame
        return (trackNanos - recordNanos) / 1_000_000.0 + frames * 1000.0 / sampleRate
    }
}
