package com.example.boostx.capture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CaptureLatencyTest {

    // ── LatencyTuner ──────────────────────────────────────────────────────────

    private fun tuner(capacity: Int = 9600, floor: Int = 1536) =
        LatencyTuner(floorFrames = floor, stepFrames = 384, capacityFrames = capacity, settleMs = 1000)

    @Test
    fun `the buffer starts at the floor and grows a step per underrun`() {
        val tuner = tuner()
        assertEquals(1536, tuner.targetFrames)

        assertFalse("first reading only sets the baseline", tuner.onUnderrunCount(0, 0))
        assertFalse("no new underrun, no change", tuner.onUnderrunCount(0, 100))
        assertTrue(tuner.onUnderrunCount(1, 200))
        assertEquals(1920, tuner.targetFrames)
        assertTrue(tuner.onUnderrunCount(2, 5000))
        assertEquals(2304, tuner.targetFrames)
    }

    /**
     * Measured on the S25 Ultra: underruns in pairs twenty milliseconds apart, one pair per late
     * capture period. Counted one by one, every late period cost two steps.
     */
    @Test
    fun `a burst of underruns is one step`() {
        val tuner = tuner()
        tuner.onUnderrunCount(0, 0)
        assertTrue(tuner.onUnderrunCount(1, 10_000))
        assertFalse(tuner.onUnderrunCount(2, 10_020))
        assertFalse(tuner.onUnderrunCount(3, 10_500))
        assertEquals(1920, tuner.targetFrames)
        // Once settled, a new underrun is a new event again.
        assertFalse("the first reading after settling is the new baseline", tuner.onUnderrunCount(3, 11_100))
        assertTrue(tuner.onUnderrunCount(4, 12_000))
        assertEquals(2304, tuner.targetFrames)
    }

    /** The capture pipeline delivers its first audio after the track is already playing. */
    @Test
    fun `underruns while a stream starts are not counted`() {
        val tuner = tuner()
        tuner.restart(nowMs = 0)
        assertFalse(tuner.onUnderrunCount(0, 0))
        assertFalse(tuner.onUnderrunCount(3, 20))
        assertFalse(tuner.onUnderrunCount(5, 900))
        assertEquals(1536, tuner.targetFrames)
        assertFalse("baseline taken once settled", tuner.onUnderrunCount(5, 1100))
        assertTrue(tuner.onUnderrunCount(6, 2000))
        assertEquals(1920, tuner.targetFrames)
    }

    @Test
    fun `the buffer never outgrows the track's capacity`() {
        val tuner = tuner(capacity = 1800)
        tuner.onUnderrunCount(0, 0)
        assertTrue(tuner.onUnderrunCount(1, 100))
        assertEquals(1800, tuner.targetFrames)
        assertFalse("at capacity there is nowhere left to go", tuner.onUnderrunCount(2, 5000))
        assertEquals(1800, tuner.targetFrames)
    }

    @Test
    fun `a floor above the capacity is clamped to it`() {
        assertEquals(2000, tuner(capacity = 2000, floor = 5000).targetFrames)
    }

    @Test
    fun `a counter that starts over is a new baseline, not a burst of underruns`() {
        val tuner = tuner()
        tuner.onUnderrunCount(7, 0)
        assertFalse(tuner.onUnderrunCount(0, 5000))
        assertEquals(1536, tuner.targetFrames)
    }

    // ── Latency estimate ──────────────────────────────────────────────────────

    @Test
    fun `timestamps taken at the same instant give the buffered frames as delay`() {
        // Captured frame 1000 and presented frame 1000 at the same moment, with 4800 frames of
        // prefill ahead of the capture and no chain delay: the copy runs 4800 frames behind.
        val ms = CaptureLatency.estimateMs(
            recordFrame = 1000, recordNanos = 5_000_000_000,
            trackFrame = 1000, trackNanos = 5_000_000_000,
            writtenAtRecordStart = 4800, chainDelayFrames = 0, sampleRate = 48000
        )
        assertEquals(100.0, ms, 1e-9)
    }

    @Test
    fun `the chain's lookahead and the clock offset both add up`() {
        val ms = CaptureLatency.estimateMs(
            recordFrame = 0, recordNanos = 1_000_000_000,
            trackFrame = 0, trackNanos = 1_010_000_000,   // 10 ms later
            writtenAtRecordStart = 0, chainDelayFrames = 96, sampleRate = 48000  // 2 ms
        )
        assertEquals(12.0, ms, 1e-9)
    }

    @Test
    fun `the estimate does not depend on which pair of timestamps is taken`() {
        // The same steady stream observed one second apart must give the same answer.
        val early = CaptureLatency.estimateMs(48000, 2_000_000_000, 46000, 2_000_000_000, 2400, 96, 48000)
        val late = CaptureLatency.estimateMs(96000, 3_000_000_000, 94000, 3_000_000_000, 2400, 96, 48000)
        assertEquals(early, late, 1e-9)
    }
}
