package com.example.boostx.capture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The watchdog's memory. What it must never do again is what it used to do: end processing for
 * every app because one of them played into a silent capture.
 */
class CaptureRefusalsTest {

    private fun session(id: Int, pkg: String) = SessionScanner.Session(
        sessionId = id, uid = 10000 + id, packageName = pkg, usage = "USAGE_MEDIA",
        contentType = "CONTENT_TYPE_MUSIC", captureAllowed = true, state = "started"
    )

    @Test
    fun `a first offence refuses only that session`() {
        val refusals = CaptureRefusals()
        val refused = refusals.record(listOf(session(1, "app.a")))

        assertTrue(refused.isEmpty())
        assertTrue(refusals.isRefused(session(1, "app.a")))
        // The same app on a fresh session — the next track — is processed again.
        assertFalse(refusals.isRefused(session(2, "app.a")))
    }

    @Test
    fun `a second offence refuses the whole app`() {
        val refusals = CaptureRefusals()
        refusals.record(listOf(session(1, "app.a")))
        val refused = refusals.record(listOf(session(2, "app.a")))

        assertEquals(setOf("app.a"), refused)
        assertTrue(refusals.isRefused(session(99, "app.a")))
        assertEquals(setOf("app.a"), refusals.refusedPackages)
    }

    @Test
    fun `other apps are never caught up in it`() {
        val refusals = CaptureRefusals()
        refusals.record(listOf(session(1, "app.a")))
        refusals.record(listOf(session(2, "app.a")))

        assertFalse(refusals.isRefused(session(3, "app.b")))
    }

    @Test
    fun `an app is reported refused once`() {
        val refusals = CaptureRefusals()
        refusals.record(listOf(session(1, "app.a"), session(2, "app.a")))
        val again = refusals.record(listOf(session(3, "app.a")))

        assertTrue(again.isEmpty())
        assertEquals(setOf("app.a"), refusals.refusedPackages)
    }

    @Test
    fun `reset forgets everything for the next capture session`() {
        val refusals = CaptureRefusals()
        refusals.record(listOf(session(1, "app.a"), session(2, "app.a")))
        refusals.reset()

        assertFalse(refusals.isRefused(session(1, "app.a")))
        assertTrue(refusals.refusedPackages.isEmpty())
    }
}
