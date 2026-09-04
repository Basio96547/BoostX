package com.example.boostx.capture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * When a mute is attached and, more importantly, when it is let go.
 *
 * These cases come from a measurement rather than an intuition: a minute of `dumpsys audio` on
 * a Galaxy S21 that was barely being used turned over six distinct session ids. Sessions
 * appear, disappear and come back constantly, so "release as soon as it is missing" unmutes
 * apps that are still playing.
 */
class MuteSchedulerTest {

    private fun scheduler(grace: Int = 3) = MuteScheduler(grace)

    @Test
    fun `attaches to newly seen sessions`() {
        val plan = scheduler().plan(present = setOf(1, 2), muted = emptySet())

        assertEquals(listOf(1, 2), plan.attach.sorted())
        assertTrue(plan.release.isEmpty())
    }

    @Test
    fun `does not re-attach to something already held`() {
        val plan = scheduler().plan(present = setOf(1, 2), muted = setOf(1))

        assertEquals(listOf(2), plan.attach)
        assertTrue(plan.release.isEmpty())
    }

    /** The whole reason this class exists. */
    @Test
    fun `a session that blinks out for one scan is not released`() {
        val scheduler = scheduler(grace = 3)

        assertTrue(scheduler.plan(present = setOf(1), muted = setOf(1)).release.isEmpty())
        // Gone for a single scan — a dump caught mid-transition, not a session that ended.
        assertTrue(scheduler.plan(present = emptySet(), muted = setOf(1)).release.isEmpty())
        // Back again, and still muted throughout, so the user heard nothing.
        val returned = scheduler.plan(present = setOf(1), muted = setOf(1))
        assertTrue(returned.release.isEmpty())
        assertTrue(returned.attach.isEmpty())
    }

    @Test
    fun `releases only after the grace period elapses`() {
        val scheduler = scheduler(grace = 3)
        scheduler.plan(present = setOf(1), muted = setOf(1))

        assertTrue(scheduler.plan(emptySet(), setOf(1)).release.isEmpty())
        assertTrue(scheduler.plan(emptySet(), setOf(1)).release.isEmpty())
        assertEquals(listOf(1), scheduler.plan(emptySet(), setOf(1)).release)
    }

    /** A reappearance must clear the count, not merely pause it. */
    @Test
    fun `the absence count resets when a session comes back`() {
        val scheduler = scheduler(grace = 3)

        scheduler.plan(emptySet(), setOf(1))
        scheduler.plan(emptySet(), setOf(1))
        scheduler.plan(setOf(1), setOf(1))

        // Two more absences must not be enough — the counter restarted.
        assertTrue(scheduler.plan(emptySet(), setOf(1)).release.isEmpty())
        assertTrue(scheduler.plan(emptySet(), setOf(1)).release.isEmpty())
        assertEquals(listOf(1), scheduler.plan(emptySet(), setOf(1)).release)
    }

    @Test
    fun `tracks several sessions independently`() {
        val scheduler = scheduler(grace = 2)
        scheduler.plan(setOf(1, 2), emptySet())

        // 1 goes away and stays away; 2 keeps playing.
        assertTrue(scheduler.plan(setOf(2), setOf(1, 2)).release.isEmpty())
        val plan = scheduler.plan(setOf(2), setOf(1, 2))
        assertEquals(listOf(1), plan.release)
    }

    @Test
    fun `reset forgets pending absences`() {
        val scheduler = scheduler(grace = 2)
        scheduler.plan(emptySet(), setOf(1))
        scheduler.reset()

        assertTrue(scheduler.plan(emptySet(), setOf(1)).release.isEmpty())
        assertEquals(listOf(1), scheduler.plan(emptySet(), setOf(1)).release)
    }

    /**
     * A grace of one means "release as soon as it is missing" — the behaviour this class
     * replaced. Pinned so the constant cannot quietly regress to it.
     */
    @Test
    fun `a grace of one releases immediately`() {
        val scheduler = scheduler(grace = 1)
        scheduler.plan(setOf(1), setOf(1))

        assertEquals(listOf(1), scheduler.plan(emptySet(), setOf(1)).release)
    }
}
