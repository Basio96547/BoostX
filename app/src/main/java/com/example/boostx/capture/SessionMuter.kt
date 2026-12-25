package com.example.boostx.capture

import android.media.audiofx.AudioEffect
import android.media.audiofx.DynamicsProcessing
import android.os.Build
import android.util.Log
import androidx.annotation.RequiresApi

/**
 * Silences the original playback of the apps we are capturing, so the processed copy is the
 * only thing the user hears.
 *
 * This is the half of system-wide processing that `AudioPlaybackCapture` does not provide.
 * Capture yields a duplicate; without this the untouched original keeps reaching the speaker
 * and the two comb-filter against each other. There is no API for "intercept", but an effect
 * attached to another app's session can attenuate it, and attenuating by 200 dB is silence.
 *
 * Two safety rules govern everything here, and both exist because the failure mode is *silence*
 * rather than a crash:
 *
 *  - Never mute a session whose app forbids playback capture. Nothing would come back to
 *    replace what was muted. [SessionScanner.Session.captureAllowed] carries this.
 *  - Never mute this app's own output, which would silence the processed stream itself.
 *
 * **Threads.** The scanner thread syncs, the audio thread closes, and the framework delivers
 * effect status callbacks on the main looper — so every entry point takes this object's lock.
 * Once [close] has run nothing can attach again, which is what makes it safe for shutdown to
 * stop waiting on a scanner stuck in a slow dump: whatever that scanner does next is a no-op,
 * instead of a fresh mute that nobody is left to release.
 */
@RequiresApi(Build.VERSION_CODES.P)
internal class SessionMuter(private val ownUid: Int) {

    private companion object {
        const val TAG = "BoostX/SessionMuter"

        /**
         * Well past any audible floor. `DynamicsProcessing` clamps to its own supported range,
         * so asking for far more attenuation than needed costs nothing and leaves no residue.
         */
        const val MUTE_GAIN_DB = -200f

        /**
         * Highest priority the framework accepts. Effect priority decides who wins when two
         * apps attach to one session, and losing this contest means the user suddenly hears
         * both the original and the processed copy.
         */
        const val PRIORITY = Int.MAX_VALUE

        /**
         * Attempts before a session is written off as one that takes no effects at all. Two,
         * not one: a session dying between the dump and the attach fails exactly once.
         */
        const val ATTACH_TRIES = 2

        /** Steps the originals are brought back up through on close, quietest first. */
        val UNMUTE_STEPS_DB = floatArrayOf(-48f, -30f, -18f, -9f, -3f)
    }

    private val muted = HashMap<Int, DynamicsProcessing>()
    private val packages = HashMap<Int, String>()
    private val attachFailures = HashMap<Int, Int>()
    private val scheduler = MuteScheduler()
    private var closed = false

    /**
     * Sessions that refused a muting effect on every try. Games are the usual case: they play
     * through the low-latency fast path, and the platform attaches no effects to a fast track.
     * Such a session can never be silenced, so the caller has to take its app out of the
     * capture instead — otherwise it plays twice.
     */
    val unmutableSessions: Set<Int>
        get() = synchronized(this) {
            attachFailures.filterValues { it >= ATTACH_TRIES }.keys.toSet()
        }

    /**
     * Raised when another app takes control of a session's effects and the mute is lost. Called
     * on the main thread, inside this object's lock: hand the id off, do not call back in.
     */
    var onSessionLost: ((sessionId: Int) -> Unit)? = null

    /** Sessions currently held silent. */
    val mutedSessions: Set<Int> get() = synchronized(this) { muted.keys.toSet() }

    /**
     * Brings the held mutes in line with [sessions]: attaches to anything new and eligible,
     * releases anything that has been gone long enough to mean it.
     *
     * Playback state is deliberately *not* a filter. A paused session is muted just like a
     * playing one, because the alternative is unmuting between two tracks and re-muting a scan
     * later — audible as a burst of raw audio. [MuteScheduler] handles the same problem for
     * sessions that briefly vanish from a dump.
     */
    @Synchronized
    fun sync(sessions: List<SessionScanner.Session>) {
        if (closed) return
        val eligible = sessions
            .filter { it.captureAllowed && it.uid != ownUid }
            .associateBy { it.sessionId }

        // A failure is only remembered while its session exists.
        attachFailures.keys.retainAll(sessions.map { it.sessionId }.toSet())

        val plan = scheduler.plan(eligible.keys, muted.keys.toSet())

        for (sessionId in plan.release) release(sessionId)
        for (sessionId in plan.attach) {
            val failures = attachFailures[sessionId] ?: 0
            // Written off: retrying every scan only spams the log and the audio server.
            if (failures >= ATTACH_TRIES) continue
            val packageName = eligible[sessionId]?.packageName ?: sessionId.toString()
            if (attach(sessionId, packageName)) {
                attachFailures.remove(sessionId)
            } else {
                attachFailures[sessionId] = failures + 1
                if (failures + 1 >= ATTACH_TRIES) {
                    Log.w(TAG, "session $sessionId ($packageName) takes no effects — giving up on it")
                }
            }
        }
    }

    /** Lets go of [sessionIds] at once, with no grace period. */
    @Synchronized
    fun releaseSessions(sessionIds: Collection<Int>) {
        for (sessionId in sessionIds) release(sessionId)
    }

    /**
     * Drops and re-creates the mute on [sessionId]. A newer effect at equal priority takes
     * control from the one that grabbed it, so this wins the session back.
     */
    @Synchronized
    fun reattach(sessionId: Int) {
        if (closed) return
        val packageName = packages[sessionId] ?: return
        release(sessionId)
        attach(sessionId, packageName)
    }

    /**
     * Restores every muted session and refuses all further work. Idempotent.
     *
     * With [fadeMs], the originals come back up through [UNMUTE_STEPS_DB] over that long
     * instead of jumping from silence to full level mid-waveform, which is a click.
     */
    @Synchronized
    fun close(fadeMs: Long = 0) {
        closed = true
        if (fadeMs > 0 && muted.isNotEmpty()) {
            val pause = fadeMs / UNMUTE_STEPS_DB.size
            for (stepDb in UNMUTE_STEPS_DB) {
                for (effect in muted.values) runCatching { effect.setInputGainAllChannelsTo(stepDb) }
                try {
                    Thread.sleep(pause)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    break
                }
            }
        }
        for (sessionId in muted.keys.toList()) release(sessionId)
        attachFailures.clear()
        scheduler.reset()
    }

    /** True when the mute took hold. */
    private fun attach(sessionId: Int, packageName: String): Boolean {
        try {
            val effect = DynamicsProcessing(PRIORITY, sessionId, null)
            effect.setInputGainAllChannelsTo(MUTE_GAIN_DB)
            effect.enabled = true

            // The framework can switch an effect off underneath us — another app attaching, or
            // the session being rebuilt. Re-assert rather than silently letting the original
            // become audible again.
            effect.setEnableStatusListener { _, enabled ->
                if (!enabled) reassert(sessionId)
            }
            effect.setControlStatusListener { _, granted ->
                if (granted) reassert(sessionId) else lost(sessionId)
            }

            muted[sessionId] = effect
            packages[sessionId] = packageName
            Log.d(TAG, "muted session $sessionId ($packageName)")
            return true
        } catch (e: Exception) {
            // Sessions die between the dump and this call all the time; that is not an error
            // worth surfacing, it just means there is nothing left to mute. One line, no trace.
            Log.d(TAG, "could not mute session $sessionId ($packageName): ${e.message}")
            return false
        }
    }

    @Synchronized
    private fun reassert(sessionId: Int) {
        val effect = muted[sessionId] ?: return
        try {
            effect.setInputGainAllChannelsTo(MUTE_GAIN_DB)
            effect.enabled = true
        } catch (e: Exception) {
            Log.w(TAG, "could not re-assert mute on session $sessionId", e)
            lost(sessionId)
        }
    }

    @Synchronized
    private fun lost(sessionId: Int) {
        if (closed) return
        Log.w(TAG, "lost control of session $sessionId (${packages[sessionId]})")
        onSessionLost?.invoke(sessionId)
    }

    private fun release(sessionId: Int) {
        packages.remove(sessionId)
        muted.remove(sessionId)?.let { effect ->
            runCatching {
                effect.setEnableStatusListener(null)
                effect.setControlStatusListener(null as AudioEffect.OnControlStatusChangeListener?)
                effect.release()
            }
            Log.d(TAG, "released session $sessionId")
        }
    }
}
