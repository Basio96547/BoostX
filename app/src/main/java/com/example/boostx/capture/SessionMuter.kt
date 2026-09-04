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
 * The effect is held for as long as the mute should last: releasing it restores the session to
 * full volume, which is exactly what [releaseAll] is for.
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
    }

    private val muted = HashMap<Int, DynamicsProcessing>()
    private val scheduler = MuteScheduler()

    /** Raised when another app takes control of a session's effects and the mute is lost. */
    var onSessionLost: ((sessionId: Int) -> Unit)? = null

    /** Sessions currently held silent. */
    val mutedSessions: Set<Int> get() = muted.keys.toSet()

    /**
     * Brings the held mutes in line with [sessions]: attaches to anything new and eligible,
     * releases anything that has been gone long enough to mean it.
     *
     * Playback state is deliberately *not* a filter. A paused session is muted just like a
     * playing one, because the alternative is unmuting between two tracks and re-muting a scan
     * later — audible as a burst of raw audio. [MuteScheduler] handles the same problem for
     * sessions that briefly vanish from a dump.
     */
    fun sync(sessions: List<SessionScanner.Session>) {
        val eligible = sessions
            .filter { it.captureAllowed && it.uid != ownUid }
            .associateBy { it.sessionId }

        val plan = scheduler.plan(eligible.keys, muted.keys.toSet())

        for (sessionId in plan.release) release(sessionId)
        for (sessionId in plan.attach) {
            attach(sessionId, eligible[sessionId]?.packageName ?: sessionId.toString())
        }
    }

    private fun attach(sessionId: Int, packageName: String) {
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
                if (granted) reassert(sessionId) else {
                    Log.w(TAG, "lost control of session $sessionId ($packageName)")
                    onSessionLost?.invoke(sessionId)
                }
            }

            muted[sessionId] = effect
            Log.d(TAG, "muted session $sessionId ($packageName)")
        } catch (e: Exception) {
            // Sessions die between the dump and this call all the time; that is not an error
            // worth surfacing, it just means there is nothing left to mute.
            Log.d(TAG, "could not mute session $sessionId ($packageName)", e)
        }
    }

    private fun reassert(sessionId: Int) {
        val effect = muted[sessionId] ?: return
        try {
            effect.setInputGainAllChannelsTo(MUTE_GAIN_DB)
            effect.enabled = true
        } catch (e: Exception) {
            Log.w(TAG, "could not re-assert mute on session $sessionId", e)
            onSessionLost?.invoke(sessionId)
        }
    }

    private fun release(sessionId: Int) {
        muted.remove(sessionId)?.let { effect ->
            runCatching {
                effect.setEnableStatusListener(null)
                effect.setControlStatusListener(null as AudioEffect.OnControlStatusChangeListener?)
                effect.release()
            }
            Log.d(TAG, "released session $sessionId")
        }
    }

    /** Restores every muted session. Must run before the service goes away. */
    fun releaseAll() {
        for (sessionId in muted.keys.toList()) release(sessionId)
        scheduler.reset()
    }
}
