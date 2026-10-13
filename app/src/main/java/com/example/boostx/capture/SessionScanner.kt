package com.example.boostx.capture

import android.content.Context
import android.os.SystemClock
import android.util.Log
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.Locale

/**
 * Discovers which apps are currently playing audio, on which audio session id, and whether each
 * one permits its playback to be captured.
 *
 * The session id is the whole point. Capturing another app's playback gives a *copy* while the
 * original keeps going to the speaker, so system-wide processing is only possible if the
 * original can be silenced — and silencing it means attaching an effect to *its* session, which
 * means knowing the number. Android exposes no API for that, so this reads it out of the audio
 * services' own dumps.
 *
 * That requires `android.permission.DUMP`, whose protection level carries the `development`
 * flag — the specific reason `pm grant` can hand it to a normal app over ADB. See [ShellSetup].
 *
 * The dumps are read by running `dumpsys` rather than by reaching for `ServiceManager.getService`
 * through reflection. Both work; the binder route needs a hidden API and the unsealing library
 * that goes with it, and this needs neither.
 */
internal object SessionScanner {

    private const val TAG = "BoostX/SessionScanner"

    private const val SERVICE_AUDIO = "audio"
    private const val SERVICE_AUDIO_POLICY = "media.audio_policy"

    /**
     * A playing app.
     *
     * @param usage the `AudioAttributes` usage, as named in the dump. Load-bearing: only media
     *   is ever touched, because a muting effect on a call session would silence a phone call.
     * @param captureAllowed false when the player's own attributes forbid capture, or the app's
     *   policy entry does. Muting one of those would produce silence rather than processed
     *   audio, since there is nothing coming back to replace what was muted.
     */
    data class Session(
        val sessionId: Int,
        val uid: Int,
        val packageName: String,
        val usage: String,
        val contentType: String,
        val captureAllowed: Boolean,
        /** `idle`, `paused`, `started` or `stopped`, as the dump spells it. */
        val state: String,
        /**
         * Why the platform has this player muted, as the dump spells it (`clientVolume`,
         * `streamVolume`, `volumeShaper` …), or empty when it is not muted. Android 14+.
         */
        val mutedBy: String = ""
    ) {
        /** True only while the session is running, whether or not anything can be heard. */
        val isPlaying: Boolean get() = state == STATE_STARTED

        /**
         * Running *and* expected to be heard. A player muted by its own app — the silent
         * autoplay previews in a YouTube or Instagram feed — or by a media volume of zero is
         * running, but its silence says nothing about whether capture is allowed. The silence
         * watchdog only ever judges sessions this is true for.
         */
        val isAudible: Boolean get() = isPlaying && mutedBy.isEmpty()
    }

    const val STATE_STARTED = "started"

    /** Everything after `mutedState:` up to the format block or the end of the line. */
    private val MUTED_STATE = Regex("""mutedState:\s*(.*?)\s*(?:FormatInfo|$)""")

    /** How often the capture-policy log is re-read even when no new app has appeared. */
    private const val POLICY_REFRESH_MS = 30_000L

    /**
     * What the scanner remembers between scans, owned by the one thread that scans.
     *
     * The policy dump costs twice what the session dump does — 52 ms against 23 on the S25 Ultra
     * — and on Android 16 and later its capture section is empty anyway. Re-reading it every
     * second made every scan, and so every new session's time to mute, three times slower than
     * it needs to be. It is now read when an app shows up that it has not been checked against,
     * and otherwise every [POLICY_REFRESH_MS].
     */
    class Cache {
        internal var policy: Map<String, Boolean> = emptyMap()
        internal val checkedPackages = HashSet<String>()
        // Zero, not Long.MIN_VALUE: `now - MIN_VALUE` overflows to a negative interval.
        internal var policyReadAt = 0L
        internal val packagesByUid = HashMap<Int, String>()
    }

    /**
     * Usages `AudioPlaybackCapture` is allowed to capture, and therefore the only ones that may
     * be muted. Muting anything else would silence audio we cannot reproduce — an alarm, a
     * navigation prompt, a phone call.
     */
    private val CAPTURABLE_USAGES = setOf("USAGE_MEDIA", "USAGE_GAME", "USAGE_UNKNOWN")

    /**
     * API 31 and up carry the session id inline in the audio service dump. Both target devices
     * are well past that, so the older two-step form — match a playback configuration, then
     * correlate its pid against an AudioFlinger dump to recover the session — is deliberately
     * not implemented. It is a large amount of fragile parsing for devices this build does not
     * run on.
     */
    private val PLAYBACK_CONFIG = Regex(
        """AudioPlaybackConfiguration.*?u/pid:(\d+)/(\d+).*?state:(\w+).*?usage=(\w+).*?content=(\w+)(?:.*?flags=0x([0-9A-Fa-f]+))?.*?sessionId:(\d+)"""
    )

    /**
     * `AudioAttributes.FLAG_NO_MEDIA_PROJECTION` and `FLAG_NO_SYSTEM_CAPTURE` — hidden constants,
     * values read from the platform source (`1 << 10` and `1 << 12`). A player whose capture
     * policy forbids capture carries them in its attributes, and the dump prints those as
     * `flags=0x…`.
     *
     * This is the per-player signal, and it does not depend on the policy log below, which
     * Android 16 stopped filling in. Either flag is enough to leave the session alone:
     * `ALLOW_CAPTURE_BY_SYSTEM` sets the first, `ALLOW_CAPTURE_BY_NONE` sets both.
     */
    private const val FLAG_NO_MEDIA_PROJECTION = 0x400
    private const val FLAG_NO_SYSTEM_CAPTURE = 0x1000
    private const val CAPTURE_FORBIDDEN_FLAGS = FLAG_NO_MEDIA_PROJECTION or FLAG_NO_SYSTEM_CAPTURE

    /**
     * The audio policy service logs an entry whenever a package sets a capture policy. Absence
     * from this log means the package never restricted anything, which is the platform default
     * of *allowed* — so this map records exceptions, not the full picture.
     *
     * **This cannot be relied on.** It parses 91 entries out of Android 15 on a Galaxy S21 and
     * exactly zero out of Android 16 on an S25 Ultra, where the section is present but empty
     * and the `allowPlaybackCapture=` lines are gone entirely. The format is undocumented and
     * it changed between two devices this app is developed against, so treating a miss here as
     * "capture is allowed" would silently mute apps whose audio can never come back.
     *
     * It is therefore one signal among three, not the safety net: the player flags above are
     * read per session on every version, and the last guard is measured — the silence watchdog
     * in [SystemAudioService], which lets go of a muted session that plays into a silent
     * capture.
     */
    private val CAPTURE_POLICY = Regex("""allowPlaybackCapture=(\S+)(?:\s*,).+packageName=(\S+)""")

    data class Scan(
        val sessions: List<Session>,
        /** True when the session dump could be read at all. */
        val readable: Boolean
    )

    fun scan(context: Context, cache: Cache): Scan {
        val audioDump = readDump(SERVICE_AUDIO) ?: return Scan(emptyList(), readable = false)
        val lookup: (Int) -> String = { uid ->
            cache.packagesByUid.getOrPut(uid) { packageNameFor(context, uid) }
        }

        var sessions = parseSessions(audioDump, cache.policy, lookup)
        val now = SystemClock.elapsedRealtime()
        val unchecked = sessions.any { it.packageName !in cache.checkedPackages }
        if (unchecked || now - cache.policyReadAt >= POLICY_REFRESH_MS) {
            readDump(SERVICE_AUDIO_POLICY)?.let { cache.policy = parseCapturePolicy(it) }
            cache.policyReadAt = now
            sessions.forEach { cache.checkedPackages += it.packageName }
            // Parsing is cheap next to reading; redo it against the fresh policy.
            sessions = parseSessions(audioDump, cache.policy, lookup)
        }
        return Scan(sessions, readable = true)
    }

    /**
     * Pure parser, separated from the I/O so it can be tested against captured dumps.
     *
     * Later entries win on a duplicate session id: a dump lists configurations oldest-first and
     * the newest state for a session is the accurate one.
     */
    fun parseSessions(
        dump: String,
        capturePolicy: Map<String, Boolean>,
        packageLookup: (Int) -> String
    ): List<Session> {
        val bySession = LinkedHashMap<Int, Session>()

        for (match in PLAYBACK_CONFIG.findAll(dump)) {
            val uid = match.groupValues[1].toIntOrNull() ?: continue
            val state = match.groupValues[3]
            val usage = match.groupValues[4]
            val contentType = match.groupValues[5]
            // Optional group: an empty string when the line carries no flags.
            val flags = match.groupValues[6].toIntOrNull(16) ?: 0
            val sessionId = match.groupValues[7].toIntOrNull() ?: continue

            if (usage !in CAPTURABLE_USAGES) continue
            // Session 0 is the global mix, not an app. A mute there would silence everything,
            // including this app's own processed output.
            if (sessionId == 0) continue

            // mutedState sits after the session id; read the rest of this line only.
            val lineEnd = dump.indexOf('\n', match.range.last + 1).let { if (it < 0) dump.length else it }
            val mutedBy = MUTED_STATE.find(dump.substring(match.range.last + 1, lineEnd))
                ?.groupValues?.get(1)?.trim()
                ?.takeUnless { it.isEmpty() || it == "none" }
                ?: ""

            val packageName = packageLookup(uid)
            val playerForbids = (flags and CAPTURE_FORBIDDEN_FLAGS) != 0
            bySession[sessionId] = Session(
                sessionId = sessionId,
                uid = uid,
                packageName = packageName,
                usage = usage,
                contentType = contentType,
                captureAllowed = !playerForbids && (capturePolicy[packageName] ?: true),
                state = state,
                mutedBy = mutedBy
            )
        }

        return bySession.values.toList()
    }

    /** Parses the audio policy dump into package → may-be-captured. Pure; see [parseSessions]. */
    fun parseCapturePolicy(dump: String): Map<String, Boolean> {
        val policy = HashMap<String, Boolean>()
        for (match in CAPTURE_POLICY.findAll(dump)) {
            // Shared-uid packages are logged as "shared:com.example"; the effect list and the
            // package manager both know them by the bare name.
            val packageName = match.groupValues[2].removePrefix("shared:")
            policy[packageName] = match.groupValues[1].trim().lowercase(Locale.ROOT) == "true"
        }
        return policy
    }

    private fun readDump(service: String): String? = try {
        val process = ProcessBuilder("dumpsys", service)
            .redirectErrorStream(true)
            .start()
        val text = BufferedReader(InputStreamReader(process.inputStream)).use { it.readText() }
        process.waitFor()
        text.takeIf { it.isNotBlank() && !isPermissionDenial(it) }
    } catch (e: Exception) {
        Log.w(TAG, "could not read the '$service' dump", e)
        null
    }

    /**
     * Without DUMP, dumpsys prints a one-line refusal *instead of* the dump. Only the opening
     * line is checked: a real dump carries event logs from every app on the device, and the
     * phrase turning up anywhere in one of those must not read as our own refusal — that would
     * end a perfectly healthy session.
     */
    internal fun isPermissionDenial(output: String): Boolean =
        output.trimStart().lineSequence().firstOrNull()
            ?.contains("Permission Denial", ignoreCase = true) == true

    private fun packageNameFor(context: Context, uid: Int): String = try {
        context.packageManager.getPackagesForUid(uid)?.firstOrNull() ?: uid.toString()
    } catch (e: Exception) {
        Log.d(TAG, "no package for uid $uid", e)
        uid.toString()
    }
}
