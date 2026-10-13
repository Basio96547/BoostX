package com.example.boostx.capture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Parsing the audio service dumps.
 *
 * This is regex over a text format Android never promised to keep stable, which makes it the
 * most fragile part of system-wide capture and the part most worth pinning. Two of the rules
 * below are safety properties rather than parsing details, and both fail *silently* into a
 * phone that has gone quiet:
 *
 *  - a session that is not media must never be returned, because muting one would kill a call
 *    or an alarm;
 *  - an app that forbids playback capture must be marked, because muting it removes audio that
 *    nothing is coming back to replace.
 */
class SessionScannerTest {

    private val packageLookup: (Int) -> String = { uid ->
        when (uid) {
            10123 -> "com.google.android.youtube"
            10456 -> "com.spotify.music"
            10789 -> "com.example.player"
            else -> uid.toString()
        }
    }

    private val audioDump = """
        AudioPlaybackConfiguration piid:12 deviceId:3 u/pid:10123/4567 state:started attr:AudioAttributes: usage=USAGE_MEDIA content=CONTENT_TYPE_MOVIE flags=0x0 sessionId:1234
        AudioPlaybackConfiguration piid:13 deviceId:3 u/pid:10789/4570 state:started attr:AudioAttributes: usage=USAGE_GAME content=CONTENT_TYPE_SONIFICATION flags=0x0 sessionId:1240
        AudioPlaybackConfiguration piid:14 deviceId:3 u/pid:10456/4580 state:started attr:AudioAttributes: usage=USAGE_MEDIA content=CONTENT_TYPE_MUSIC flags=0x0 sessionId:1250
    """.trimIndent()

    @Test
    fun `extracts session id, uid and usage`() {
        val sessions = SessionScanner.parseSessions(audioDump, emptyMap(), packageLookup)

        assertEquals(3, sessions.size)
        val youtube = sessions.first { it.packageName == "com.google.android.youtube" }
        assertEquals(1234, youtube.sessionId)
        assertEquals(10123, youtube.uid)
        assertEquals("USAGE_MEDIA", youtube.usage)
        assertEquals("CONTENT_TYPE_MOVIE", youtube.contentType)
        assertEquals("started", youtube.state)
        assertTrue(youtube.isPlaying)
    }

    /**
     * The safety property that matters most. A muting effect on a call session silences the
     * call, and nothing captures it back — `AudioPlaybackCapture` refuses those usages.
     */
    @Test
    fun `never returns sessions that must not be muted`() {
        val dump = """
            AudioPlaybackConfiguration piid:20 u/pid:1000/900 state:started attr:AudioAttributes: usage=USAGE_VOICE_COMMUNICATION content=CONTENT_TYPE_SPEECH sessionId:77
            AudioPlaybackConfiguration piid:21 u/pid:1000/901 state:started attr:AudioAttributes: usage=USAGE_ALARM content=CONTENT_TYPE_SONIFICATION sessionId:78
            AudioPlaybackConfiguration piid:22 u/pid:1000/902 state:started attr:AudioAttributes: usage=USAGE_ASSISTANCE_NAVIGATION_GUIDANCE content=CONTENT_TYPE_SPEECH sessionId:79
            AudioPlaybackConfiguration piid:23 u/pid:1000/903 state:started attr:AudioAttributes: usage=USAGE_NOTIFICATION content=CONTENT_TYPE_SONIFICATION sessionId:80
        """.trimIndent()

        assertTrue(SessionScanner.parseSessions(dump, emptyMap(), packageLookup).isEmpty())
    }

    /** Session 0 is the global mix. A mute there takes this app's own output with it. */
    @Test
    fun `skips the global session`() {
        val dump = """
            AudioPlaybackConfiguration piid:30 u/pid:10123/1 state:started attr:AudioAttributes: usage=USAGE_MEDIA content=CONTENT_TYPE_MUSIC sessionId:0
        """.trimIndent()

        assertTrue(SessionScanner.parseSessions(dump, emptyMap(), packageLookup).isEmpty())
    }

    @Test
    fun `parses the capture policy log`() {
        val policyDump = """
            Audio playback capture policy:
              allowPlaybackCapture=false , uid=10456 packageName=com.spotify.music
              allowPlaybackCapture=true , uid=10123 packageName=com.google.android.youtube
              allowPlaybackCapture=false , uid=10999 packageName=shared:com.android.chrome
        """.trimIndent()

        val policy = SessionScanner.parseCapturePolicy(policyDump)

        assertEquals(false, policy["com.spotify.music"])
        assertEquals(true, policy["com.google.android.youtube"])
        // The "shared:" prefix is a uid-sharing artefact; the package manager and the effect
        // list both know it by the bare name.
        assertEquals(false, policy["com.android.chrome"])
    }

    /**
     * The other safety property: an app that blocks capture must be flagged so the muter skips
     * it. Muting it would be worse than doing nothing — the user would simply lose the audio.
     */
    @Test
    fun `marks apps that forbid capture`() {
        val policy = mapOf("com.spotify.music" to false)
        val sessions = SessionScanner.parseSessions(audioDump, policy, packageLookup)

        assertFalse(sessions.first { it.packageName == "com.spotify.music" }.captureAllowed)
        assertTrue(sessions.first { it.packageName == "com.google.android.youtube" }.captureAllowed)
    }

    /**
     * Playback state, which the silence watchdog depends on. It does not gate muting — a
     * paused session stays muted so the gap between two tracks does not open a hole — but the
     * watchdog must only fire on a session that is genuinely producing audio.
     *
     * The vocabulary was read off two devices: idle, paused, started, stopped.
     */
    @Test
    fun `parses playback state and only started counts as playing`() {
        val dump = """
            AudioPlaybackConfiguration piid:40 u/pid:10123/1 state:started attr:AudioAttributes: usage=USAGE_MEDIA content=CONTENT_TYPE_MUSIC sessionId:501
            AudioPlaybackConfiguration piid:41 u/pid:10456/2 state:paused attr:AudioAttributes: usage=USAGE_MEDIA content=CONTENT_TYPE_MUSIC sessionId:502
            AudioPlaybackConfiguration piid:42 u/pid:10789/3 state:idle attr:AudioAttributes: usage=USAGE_MEDIA content=CONTENT_TYPE_MUSIC sessionId:503
        """.trimIndent()

        val sessions = SessionScanner.parseSessions(dump, emptyMap(), packageLookup)
            .associateBy { it.sessionId }

        assertEquals("started", sessions.getValue(501).state)
        assertTrue(sessions.getValue(501).isPlaying)
        assertEquals("paused", sessions.getValue(502).state)
        assertFalse(sessions.getValue(502).isPlaying)
        assertFalse(sessions.getValue(503).isPlaying)

        // All three are still returned: muting is deliberately state-independent.
        assertEquals(3, sessions.size)
    }

    /**
     * The per-player signal. A capture policy set on the player shows up in its attribute flags
     * on every Android version — including 16, where the policy log above is empty — so it is
     * read for every session, independently of the log.
     */
    @Test
    fun `players whose attributes forbid capture are marked`() {
        val dump = """
            AudioPlaybackConfiguration piid:50 u/pid:10123/1 state:started attr:AudioAttributes: usage=USAGE_MEDIA content=CONTENT_TYPE_MUSIC flags=0x400 tags= bundle=null sessionId:601
            AudioPlaybackConfiguration piid:51 u/pid:10456/2 state:started attr:AudioAttributes: usage=USAGE_MEDIA content=CONTENT_TYPE_MUSIC flags=0x1C00 tags= bundle=null sessionId:602
            AudioPlaybackConfiguration piid:52 u/pid:10789/3 state:started attr:AudioAttributes: usage=USAGE_MEDIA content=CONTENT_TYPE_MUSIC flags=0x800 tags= bundle=null sessionId:603
        """.trimIndent()

        val sessions = SessionScanner.parseSessions(dump, emptyMap(), packageLookup)
            .associateBy { it.sessionId }

        assertFalse("ALLOW_CAPTURE_BY_SYSTEM", sessions.getValue(601).captureAllowed)
        assertFalse("ALLOW_CAPTURE_BY_NONE", sessions.getValue(602).captureAllowed)
        assertTrue("an unrelated flag", sessions.getValue(603).captureAllowed)
    }

    /** Either signal is enough: the player can allow capture while its app's policy forbids it. */
    @Test
    fun `the policy log still applies when the player flags are clear`() {
        val sessions = SessionScanner.parseSessions(
            audioDump, mapOf("com.spotify.music" to false), packageLookup
        )
        assertFalse(sessions.first { it.packageName == "com.spotify.music" }.captureAllowed)
    }

    @Test
    fun `a flags field after the session id is not read as the player's`() {
        val dump = """
            AudioPlaybackConfiguration piid:60 u/pid:10123/1 state:started attr:AudioAttributes: usage=USAGE_MEDIA content=CONTENT_TYPE_MUSIC sessionId:701 other flags=0x400
        """.trimIndent()

        val session = SessionScanner.parseSessions(dump, emptyMap(), packageLookup).single()
        assertEquals(701, session.sessionId)
        assertTrue(session.captureAllowed)
    }

    /**
     * Android 14+ prints why the platform has a player muted. A feed's silent autoplay is muted
     * by its own app (`clientVolume`); a zeroed media volume mutes everything (`streamVolume`).
     * Those players run in silence for reasons that say nothing about capture, so the watchdog
     * must not judge them — that was a session-ending false alarm. Lines copied from the S25
     * Ultra on Android 17.
     */
    @Test
    fun `players the platform has muted are running but not audible`() {
        val dump = """
            AudioPlaybackConfiguration piid:24191 deviceIds:[3] type:OpenSL ES AudioPlayer (Buffer Queue) u/pid:10123/10181 state:started attr:AudioAttributes: usage=USAGE_MEDIA content=CONTENT_TYPE_UNKNOWN source=DEFAULT flags=0x0 tags= bundle=null sessionId:801 mutedState:none  FormatInfo{isSpatialized=false, channelMask=0x3, sampleRate=48000}
            AudioPlaybackConfiguration piid:24192 deviceIds:[3] type:android.media.AudioTrack u/pid:10456/10182 state:started attr:AudioAttributes: usage=USAGE_MEDIA content=CONTENT_TYPE_MOVIE flags=0x0 tags= bundle=null sessionId:802 mutedState:clientVolume  FormatInfo{isSpatialized=false, channelMask=0x3, sampleRate=48000}
            AudioPlaybackConfiguration piid:24193 deviceIds:[3] type:android.media.AudioTrack u/pid:10789/10183 state:started attr:AudioAttributes: usage=USAGE_MEDIA content=CONTENT_TYPE_MUSIC flags=0x0 tags= bundle=null sessionId:803 mutedState:streamVolume clientVolume  FormatInfo{isSpatialized=false, channelMask=0x3, sampleRate=48000}
        """.trimIndent()

        val sessions = SessionScanner.parseSessions(dump, emptyMap(), packageLookup)
            .associateBy { it.sessionId }

        assertTrue(sessions.getValue(801).isAudible)
        assertEquals("", sessions.getValue(801).mutedBy)

        assertTrue(sessions.getValue(802).isPlaying)
        assertFalse(sessions.getValue(802).isAudible)
        assertEquals("clientVolume", sessions.getValue(802).mutedBy)

        assertFalse(sessions.getValue(803).isAudible)
        assertEquals("streamVolume clientVolume", sessions.getValue(803).mutedBy)
    }

    /** Older dumps have no mutedState at all; nothing is assumed muted then. */
    @Test
    fun `a dump without mutedState counts a started player as audible`() {
        val sessions = SessionScanner.parseSessions(audioDump, emptyMap(), packageLookup)
        assertTrue(sessions.all { it.isAudible })
    }

    /**
     * Without DUMP, dumpsys prints its refusal in place of the dump. The phrase can also turn up
     * inside a healthy dump — logged against some other app — and that must not read as ours.
     */
    @Test
    fun `only a refusal on the first line is a permission denial`() {
        assertTrue(
            SessionScanner.isPermissionDenial(
                "Permission Denial: can't dump audio from from pid=123, uid=10367 due to missing android.permission.DUMP permission"
            )
        )
        assertFalse(
            SessionScanner.isPermissionDenial(
                "AudioService:\n  ...\n  10-13 02:00:01 Permission Denial: some other app\n"
            )
        )
        assertFalse(SessionScanner.isPermissionDenial(audioDump))
    }

    /** Absence from the policy log means the app never restricted anything — the default. */
    @Test
    fun `unlisted apps default to capturable`() {
        val sessions = SessionScanner.parseSessions(audioDump, emptyMap(), packageLookup)
        assertTrue(sessions.all { it.captureAllowed })
    }

    @Test
    fun `later entries win for a repeated session`() {
        val dump = audioDump + "\n" + """
            AudioPlaybackConfiguration piid:99 deviceId:3 u/pid:10789/4599 state:started attr:AudioAttributes: usage=USAGE_MEDIA content=CONTENT_TYPE_MUSIC flags=0x0 sessionId:1234
        """.trimIndent()

        val sessions = SessionScanner.parseSessions(dump, emptyMap(), packageLookup)
        val session = sessions.first { it.sessionId == 1234 }
        assertEquals("com.example.player", session.packageName)
        assertEquals(1, sessions.count { it.sessionId == 1234 })
    }

    @Test
    fun `garbage input yields no sessions rather than throwing`() {
        assertTrue(SessionScanner.parseSessions("", emptyMap(), packageLookup).isEmpty())
        assertTrue(SessionScanner.parseSessions("not a dump at all", emptyMap(), packageLookup).isEmpty())
        assertTrue(SessionScanner.parseCapturePolicy("").isEmpty())
    }
}
