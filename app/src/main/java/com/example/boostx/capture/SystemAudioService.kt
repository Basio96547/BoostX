package com.example.boostx.capture

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.ServiceInfo
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.AudioPlaybackConfiguration
import android.media.AudioRecord
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.util.Log
import androidx.annotation.RequiresApi
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import com.example.boostx.AudioBoostService
import com.example.boostx.AudioController
import com.example.boostx.Feature
import com.example.boostx.HardwareProfile
import com.example.boostx.MainActivity
import com.example.boostx.R
import com.example.boostx.Voicing
import kotlin.math.abs
import kotlin.math.max

/**
 * System-wide playback processing: every app's audio, including YouTube, without root.
 *
 * Three things have to happen together, and none of them works alone:
 *
 *  1. **Mute the originals.** [SessionMuter] attaches a muting effect to each playing app's
 *     audio session. Capture on its own only ever yields a copy — the original keeps reaching
 *     the speaker, and the two comb-filter.
 *  2. **Capture the same audio.** `AudioPlaybackCapture` delivers it as PCM, excluding this
 *     app's own uid so the processed output cannot be fed back into its own input.
 *  3. **Process and play it back.** [PlaybackChain] does in software what the platform effect
 *     chain does normally; that chain is stood down for the duration. [CaptureIo] owns the two
 *     streams and keeps the copy as close behind the original as the device allows.
 *
 * The chain follows the app live: boost, mode, cancelled features, gaming mode, volume, the output
 * device and the thermal state all reach it at the next block.
 *
 * **Staying up.** A session used to end on any one of several ordinary events, silently: one
 * app that could not be captured, a muted autoplay preview in a feed, a media volume of zero, a
 * stream the audio server rebuilt, a single dump that failed to read. Each of those is now
 * handled where it happens — the one app is let go, the stream is reopened, the read is retried
 * — and the session ends only when it truly cannot continue, with the reason on screen and in a
 * notification.
 */
@RequiresApi(Build.VERSION_CODES.Q)
class SystemAudioService : Service() {

    enum class Status {
        IDLE,
        RUNNING,
        NEEDS_SETUP,
        NO_PROJECTION,
        FAILED,

        /**
         * Another app kept taking control of the muting effects — an equaliser or sound app on
         * the same sessions. Each loss lets the original through on top of the processed copy,
         * so after repeated losses the session ends rather than play everything twice.
         */
        CONTROL_LOST,

        /** The system ended the projection: its status-bar chip, or another app's recording. */
        PROJECTION_ENDED,

        /** The audio streams died and could not be reopened. */
        AUDIO_LOST,

        /** The session list stayed unreadable although the permission is still granted. */
        SCAN_FAILED
    }

    companion object {
        private const val TAG = "BoostX/SystemAudio"

        const val CHANNEL_ID = "boostx_capture"
        const val NOTIFICATION_ID = 3
        private const val STOPPED_NOTIFICATION_ID = 4
        const val ACTION_STOP = "com.example.boostx.CAPTURE_STOP"

        private const val EXTRA_RESULT_CODE = "result_code"
        private const val EXTRA_RESULT_DATA = "result_data"

        /** How often the session list is re-read so newly started apps get muted. */
        private const val RESCAN_INTERVAL_MS = 1000L

        /**
         * How long a muted, audible session may play while nothing at all comes through the
         * capture before that session is let go.
         *
         * The last guard against silencing an app that forbids playback capture. Two seconds is
         * well past any buffering gap and well short of the user reaching for the volume key.
         */
        private const val SILENCE_LIMIT_NANOS = 2_000_000_000L

        /** Below this a captured block is digital silence, not quiet music. */
        private const val SILENCE_FLOOR = 1e-6f

        /** More control losses than this within [CONTROL_LOSS_WINDOW_MS] ends the session. */
        private const val CONTROL_LOSS_LIMIT = 3
        private const val CONTROL_LOSS_WINDOW_MS = 10_000L

        /** Unreadable scans in a row, with the permission still granted, before giving up. */
        private const val MAX_UNREADABLE_SCANS = 5

        /** Stream reopens allowed within [RECOVERY_WINDOW_MS] before the session ends. */
        private const val MAX_RECOVERIES = 3
        private const val RECOVERY_WINDOW_MS = 30_000L
        private const val RECOVERY_DELAY_MS = 200L

        /** How long the originals take to come back up when a session ends. */
        private const val UNMUTE_FADE_MS = 40L

        private const val DEFAULT_SAMPLE_RATE = 48000
        private const val DEFAULT_FRAMES_PER_BURST = 256
        private const val CHANNELS = 2

        @Volatile
        var isRunning: Boolean = false
            private set

        @Volatile
        var status: Status = Status.IDLE
            private set

        /** Packages currently silenced and processed — surfaced in the UI. */
        @Volatile
        var activePackages: List<String> = emptyList()
            private set

        /**
         * Packages playing untouched during this session: their audio cannot be captured, or
         * their sessions take no effects. Surfaced so "why is this app not boosted" has an answer.
         */
        @Volatile
        var unprocessedPackages: List<String> = emptyList()
            private set

        /** Delay of the processed copy in milliseconds, measured once possible. */
        @Volatile
        var latencyMs: Int = 0
            private set

        /** Set while the compare button is held — see [PlaybackChain.bypassed]. */
        @Volatile
        var bypassed: Boolean = false

        /** What to tell the user about a status, or null when there is nothing to explain. */
        fun messageFor(status: Status): Int? = when (status) {
            Status.NEEDS_SETUP -> R.string.capture_needs_setup
            Status.NO_PROJECTION -> R.string.capture_no_projection
            Status.FAILED -> R.string.capture_failed
            Status.CONTROL_LOST -> R.string.capture_control_lost
            Status.PROJECTION_ENDED -> R.string.capture_projection_ended
            Status.AUDIO_LOST -> R.string.capture_audio_lost
            Status.SCAN_FAILED -> R.string.capture_scan_failed
            Status.IDLE, Status.RUNNING -> null
        }

        fun start(context: Context, resultCode: Int, resultData: Intent) {
            val intent = Intent(context, SystemAudioService::class.java)
                .putExtra(EXTRA_RESULT_CODE, resultCode)
                .putExtra(EXTRA_RESULT_DATA, resultData)
            ContextCompat.startForegroundService(context, intent)
        }

        fun stop(context: Context) {
            context.startService(
                Intent(context, SystemAudioService::class.java).setAction(ACTION_STOP)
            )
        }
    }

    @Volatile
    private var keepRunning = false

    /** Set when the user ends the session, so its end is not reported as a failure. */
    @Volatile
    private var stopRequested = false

    /**
     * `System.nanoTime()` of the last captured block that carried any signal; 0 until the first.
     * Written by the audio thread, read by the scanner thread.
     */
    @Volatile
    private var lastAudibleNanos = 0L

    /**
     * When the scanner first saw a muted, audible session playing, in `nanoTime`; 0 while none
     * is. Scanner thread only. Silence only counts from here — what came through while
     * everything was paused says nothing about the app that just started.
     */
    private var mutedPlayingSinceNanos = 0L

    /** Sessions whose mute another app took over, waiting for the scanner. */
    private val lostSessions = ConcurrentLinkedQueue<Int>()

    /** Times of recent control losses. Scanner thread only. */
    private val controlLosses = ArrayDeque<Long>()

    /** Who the watchdog has caught playing into a silent capture. Scanner thread only. */
    private val refusals = CaptureRefusals()

    /** Scanner thread only. */
    private val scanCache = SessionScanner.Cache()
    private var unreadableScans = 0

    /**
     * Apps whose sessions take no effects, taken out of the capture so they are not heard
     * twice. Written by the scanner, read by the audio thread when it rebuilds the capture.
     */
    private val uncapturableUids: MutableSet<Int> = ConcurrentHashMap.newKeySet()
    private val uncapturableNames = ConcurrentHashMap<Int, String>()
    private val recaptureRequested = AtomicBoolean(false)

    /** Newest voicing for the audio thread to pick up at its next block. */
    private val pendingSettings = AtomicReference<PlaybackChain.Settings?>(null)

    private var worker: Thread? = null
    private var projection: MediaProjection? = null
    private var hardware: HardwareProfile? = null

    private val handler = Handler(Looper.getMainLooper())

    /**
     * Wakes the scanner the instant playback changes anywhere on the device, rather than up to
     * [RESCAN_INTERVAL_MS] later — during which a new session plays unmuted alongside its copy.
     */
    private val scanSignal = Semaphore(0)

    private val playbackCallback = object : AudioManager.AudioPlaybackCallback() {
        override fun onPlaybackConfigChanged(configs: MutableList<AudioPlaybackConfiguration>) {
            // The callback cannot tell us the session id — that is not public API — but it can
            // tell us *when* to go and look.
            scanSignal.release()
        }
    }

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            Log.i(TAG, "projection ended by the system")
            if (!stopRequested) endSession(Status.PROJECTION_ENDED)
            if (worker == null) stopWithoutNotification()
        }
    }

    // Held as fields: SharedPreferences keeps its listeners weakly.
    private val prefsListener =
        SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> publishSettings() }

    private val deviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) = publishSettings()
        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) = publishSettings()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            shutdown()
            return START_NOT_STICKY
        }
        // Foreground first, unconditionally, for two independent reasons. From Android 10 a
        // MediaProjection cannot be obtained until the service is already foreground with the
        // mediaProjection type declared — and separately, a service started with
        // startForegroundService() that returns without calling startForeground() is killed
        // with ForegroundServiceDidNotStartInTimeException, stopSelf() notwithstanding. Every
        // refusal below therefore has to happen *after* this line.
        startForegroundCompat()

        if (worker != null) return START_NOT_STICKY

        if (!ShellSetup.state(this).hasDump) {
            status = Status.NEEDS_SETUP
            stopWithoutNotification()
            return START_NOT_STICKY
        }

        val resultCode = intent?.getIntExtra(EXTRA_RESULT_CODE, 0) ?: 0
        @Suppress("DEPRECATION")
        val resultData = intent?.getParcelableExtra<Intent>(EXTRA_RESULT_DATA)
        if (resultData == null) {
            status = Status.NO_PROJECTION
            stopWithoutNotification()
            return START_NOT_STICKY
        }

        val manager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        projection = try {
            manager.getMediaProjection(resultCode, resultData)
        } catch (e: Exception) {
            Log.e(TAG, "could not obtain the media projection", e)
            null
        }

        val activeProjection = projection
        if (activeProjection == null) {
            status = Status.NO_PROJECTION
            stopWithoutNotification()
            return START_NOT_STICKY
        }
        activeProjection.registerCallback(projectionCallback, handler)

        // A fresh session forgets everything the last one learned about apps.
        keepRunning = true
        stopRequested = false
        isRunning = true
        status = Status.RUNNING
        lastAudibleNanos = 0L
        mutedPlayingSinceNanos = 0L
        lostSessions.clear()
        controlLosses.clear()
        refusals.reset()
        uncapturableUids.clear()
        uncapturableNames.clear()
        recaptureRequested.set(false)
        unreadableScans = 0
        notificationManager().cancel(STOPPED_NOTIFICATION_ID)

        setPlaybackChainSuspended(true)
        startFollowingSettings()
        worker = Thread({ runLoop(activeProjection) }, "BoostX-SystemAudio").apply { start() }

        // Never sticky: silently reopening a capture of everything the user plays is not a
        // decision the system gets to make on their behalf.
        return START_NOT_STICKY
    }

    /** Ends the session for [reason], unless it is already ending for another one. */
    private fun endSession(reason: Status) {
        if (status == Status.RUNNING) status = reason
        keepRunning = false
        scanSignal.release()
    }

    private fun hasRecordPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, android.Manifest.permission.RECORD_AUDIO) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED

    private fun runLoop(projection: MediaProjection) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)

        var io: CaptureIo? = null
        var scanner: Thread? = null
        val muter = SessionMuter(Process.myUid()).apply {
            // Arrives on the main thread; the scanner thread does the work.
            onSessionLost = { sessionId ->
                lostSessions.add(sessionId)
                scanSignal.release()
            }
        }
        val sampleRate = nativeSampleRate()
        val framesPerBurst = nativeFramesPerBurst()
        val recoveries = ArrayDeque<Long>()

        try {
            // Playback capture is still a recording as far as the platform is concerned. Checked
            // at the point of use: the permission can be revoked while the service is running.
            if (!hasRecordPermission()) throw SecurityException("RECORD_AUDIO is required")

            val chain = PlaybackChain(sampleRate, CHANNELS)
            // The voicing published at start-up, in place before the first block.
            pendingSettings.getAndSet(null)?.let { chain.update(it) }

            io = CaptureIo(projection, sampleRate, framesPerBurst, chain.latencyFrames, emptySet())
            latencyMs = io.latencyMs

            // Session discovery runs on its own thread: a scan spawns `dumpsys` and parses
            // a large text dump, far longer than one audio buffer period.
            scanner = Thread({ scanLoop(muter) }, "BoostX-SessionScan").apply { start() }
            audioManager().registerAudioPlaybackCallback(playbackCallback, handler)

            val buffer = FloatArray(framesPerBurst * CHANNELS)

            while (keepRunning) {
                // Anything the user changed since the last block lands here, at a boundary.
                pendingSettings.getAndSet(null)?.let { chain.update(it) }
                chain.bypassed = bypassed

                if (recaptureRequested.getAndSet(false) && hasRecordPermission()) {
                    io!!.reopenRecord(uncapturableUids.toSet())
                }

                val read = io!!.read(buffer)
                if (read == AudioRecord.ERROR_DEAD_OBJECT || read == AudioRecord.ERROR_INVALID_OPERATION) {
                    io = recover(io, projection, sampleRate, framesPerBurst, chain, recoveries)
                    if (io == null) break
                    continue
                }
                if (read <= 0) continue

                // Measured before processing: the chain's own gain would turn a silent block into
                // a slightly less silent one and hide what the watchdog is looking for.
                var peak = 0f
                for (i in 0 until read) {
                    val magnitude = abs(buffer[i])
                    if (magnitude > peak) peak = magnitude
                }
                if (peak >= SILENCE_FLOOR) lastAudibleNanos = System.nanoTime()

                chain.process(buffer, read / CHANNELS)
                if (!io.write(buffer, read)) {
                    io = recover(io, projection, sampleRate, framesPerBurst, chain, recoveries)
                    if (io == null) break
                    continue
                }
                io.maintain()
                latencyMs = io.latencyMs
            }
        } catch (e: Throwable) {
            Log.e(TAG, "capture loop failed", e)
            endSession(Status.FAILED)
        } finally {
            keepRunning = false
            runCatching { audioManager().unregisterAudioPlaybackCallback(playbackCallback) }
            // Wake the scanner out of its wait so shutdown does not sit through an interval.
            scanSignal.release()
            // Give an in-flight scan a moment to finish — but do not depend on it: close()
            // below turns anything the scanner does after this point into a no-op.
            scanner?.join(2000)
            // The copy goes first, so it cannot overlap the originals coming back...
            io?.silence()
            // ...then the originals, faded up rather than switched on mid-waveform. Before any
            // other cleanup: every other failure leaves a working phone, a session left muted
            // leaves a silent one.
            muter.close(UNMUTE_FADE_MS)
            activePackages = emptyList()
            unprocessedPackages = emptyList()
            io?.release()
            isRunning = false
            latencyMs = 0
            if (stopRequested) {
                Log.i(TAG, "session ended by the user")
            } else {
                val reason = status
                if (reason != Status.RUNNING) notifyStopped(reason)
                Log.i(TAG, "session ended: $reason")
            }
            stopSelf()
        }
    }

    /**
     * Rebuilds both streams after one died — the audio server restarting, a stream invalidated
     * underneath us. Returns null, with the session ended, once that keeps happening.
     */
    private fun recover(
        dead: CaptureIo,
        projection: MediaProjection,
        sampleRate: Int,
        framesPerBurst: Int,
        chain: PlaybackChain,
        recoveries: ArrayDeque<Long>
    ): CaptureIo? {
        dead.release()
        // Wait before deciding anything. A projection the system just ended kills the capture
        // stream first and reports onStop a moment later; reopening blindly would misreport
        // that as lost audio, or fail against a projection that is already gone.
        try {
            Thread.sleep(RECOVERY_DELAY_MS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        if (!keepRunning) return null

        val now = SystemClock.elapsedRealtime()
        recoveries.addLast(now)
        while (recoveries.isNotEmpty() && now - recoveries.first() > RECOVERY_WINDOW_MS) {
            recoveries.removeFirst()
        }
        if (recoveries.size > MAX_RECOVERIES || !hasRecordPermission()) {
            Log.w(TAG, "audio streams keep dying — giving up")
            endSession(Status.AUDIO_LOST)
            return null
        }
        Log.w(TAG, "an audio stream died — reopening (${recoveries.size}/$MAX_RECOVERIES)")
        return try {
            CaptureIo(projection, sampleRate, framesPerBurst, chain.latencyFrames, uncapturableUids.toSet())
        } catch (e: Exception) {
            Log.e(TAG, "could not reopen the audio streams", e)
            endSession(Status.AUDIO_LOST)
            null
        }
    }

    /**
     * Rescans on its own thread until the session ends. Waits on [scanSignal] with a timeout
     * rather than sleeping, so a playback change, a lost mute or a shutdown all wake it at once.
     */
    private fun scanLoop(muter: SessionMuter) {
        while (keepRunning) {
            // Drained before the scan, not after: a change that lands *while* syncMutes is
            // reading leaves a permit behind, so the next wait returns immediately.
            scanSignal.drainPermits()
            syncMutes(muter)
            scanSignal.tryAcquire(RESCAN_INTERVAL_MS, TimeUnit.MILLISECONDS)
        }
    }

    /** Re-reads the session list and brings the mutes in line with it. */
    private fun syncMutes(muter: SessionMuter) {
        val scan = SessionScanner.scan(this, scanCache)
        // Shutdown may have begun while the dump was being read.
        if (!keepRunning) return

        if (!scan.readable) {
            // A revoked permission is final; anything else may be one bad read.
            if (!ShellSetup.state(this).hasDump) {
                Log.w(TAG, "DUMP is no longer granted")
                endSession(Status.NEEDS_SETUP)
            } else if (++unreadableScans >= MAX_UNREADABLE_SCANS) {
                Log.w(TAG, "the session list stayed unreadable for $unreadableScans scans")
                endSession(Status.SCAN_FAILED)
            }
            return
        }
        unreadableScans = 0

        if (!retakeLostSessions(muter)) return

        val candidates = scan.sessions.filter {
            it.uid !in uncapturableUids && !refusals.isRefused(it)
        }
        muter.sync(candidates)
        excludeUnmutableApps(muter, scan.sessions)

        val muted = muter.mutedSessions
        activePackages = candidates
            .filter { it.captureAllowed && it.sessionId in muted }
            .map { it.packageName }
            .distinct()
        unprocessedPackages = (refusals.refusedPackages + uncapturableNames.values).distinct()

        watchSilence(muter, candidates, muted)
    }

    /**
     * Takes apps whose playing sessions refuse every muting effect out of the capture.
     *
     * Games are the common case: they play on the fast path, which takes no effects, so their
     * original cannot be silenced — and while they stay in the capture, their processed copy
     * plays on top of it. Out of the capture they play once, untouched, like any app that
     * opted out.
     */
    private fun excludeUnmutableApps(muter: SessionMuter, sessions: List<SessionScanner.Session>) {
        val unmutable = muter.unmutableSessions
        if (unmutable.isEmpty()) return
        val ownUid = Process.myUid()
        val newcomers = sessions.filter {
            it.sessionId in unmutable && it.isPlaying && it.captureAllowed &&
                it.uid != ownUid && it.uid !in uncapturableUids
        }
        if (newcomers.isEmpty()) return
        for (session in newcomers) {
            uncapturableUids += session.uid
            uncapturableNames[session.uid] = session.packageName
            Log.w(TAG, "${session.packageName} plays on a path that takes no effects — leaving it out of the capture")
        }
        // Its other sessions may already be held silent; once the app is out of the capture
        // nothing would replace them.
        muter.releaseSessions(sessions.filter { it.uid in uncapturableUids }.map { it.sessionId })
        recaptureRequested.set(true)
    }

    /**
     * The silence watchdog. A muted, audible session playing while the capture hands back pure
     * digital silence means that app forbids playback capture: its audio was taken away with
     * nothing to replace it. Only those sessions are let go — see [CaptureRefusals] — and the
     * session carries on for every other app.
     *
     * "Audible" matters: a player muted by its own app or by the volume (a feed's silent
     * autoplay, a zeroed media volume) produces silence for reasons that say nothing about
     * capture, and used to end the whole session.
     */
    private fun watchSilence(
        muter: SessionMuter,
        candidates: List<SessionScanner.Session>,
        muted: Set<Int>
    ) {
        val playing = candidates.filter { it.isAudible && it.sessionId in muted }
        if (playing.isEmpty()) {
            mutedPlayingSinceNanos = 0L
            return
        }
        val now = System.nanoTime()
        if (mutedPlayingSinceNanos == 0L) mutedPlayingSinceNanos = now
        val silentSince = max(lastAudibleNanos, mutedPlayingSinceNanos)
        if (now - silentSince < SILENCE_LIMIT_NANOS) return

        Log.w(
            TAG,
            "muted sessions play into a silent capture — releasing " +
                playing.joinToString { "${it.sessionId} (${it.packageName})" }
        )
        val refusedApps = refusals.record(playing)
        if (refusedApps.isNotEmpty()) Log.w(TAG, "leaving $refusedApps unprocessed for this session")
        muter.releaseSessions(playing.map { it.sessionId })
        mutedPlayingSinceNanos = 0L
    }

    /**
     * Wins back sessions another app took control of. Returns false when that keeps happening
     * and the session has been ended instead — fighting another app for the same effect slot
     * forever means the user hears everything twice every time it wins.
     */
    private fun retakeLostSessions(muter: SessionMuter): Boolean {
        while (true) {
            val sessionId = lostSessions.poll() ?: return true
            val now = SystemClock.elapsedRealtime()
            controlLosses.addLast(now)
            while (controlLosses.isNotEmpty() && now - controlLosses.first() > CONTROL_LOSS_WINDOW_MS) {
                controlLosses.removeFirst()
            }
            if (controlLosses.size > CONTROL_LOSS_LIMIT) {
                Log.w(TAG, "another app keeps taking over the muting effects — stopping")
                endSession(Status.CONTROL_LOST)
                return false
            }
            muter.reattach(sessionId)
        }
    }

    // ── Live voicing ──────────────────────────────────────────────────────────

    private fun prefs(): SharedPreferences =
        getSharedPreferences(AudioBoostService.PREFS, MODE_PRIVATE)

    private fun hardware(): HardwareProfile =
        hardware ?: HardwareProfile(this).also { hardware = it }

    private fun startFollowingSettings() {
        publishSettings()
        prefs().registerOnSharedPreferenceChangeListener(prefsListener)
        audioManager().registerAudioDeviceCallback(deviceCallback, handler)
        hardware().startThermalMonitoring { publishSettings() }
        hardware().startVolumeMonitoring { publishSettings() }
    }

    private fun stopFollowingSettings() {
        prefs().unregisterOnSharedPreferenceChangeListener(prefsListener)
        runCatching { audioManager().unregisterAudioDeviceCallback(deviceCallback) }
        hardware?.stopThermalMonitoring()
        hardware?.stopVolumeMonitoring()
    }

    /** Recomputes the voicing from the saved settings and the current hardware state. */
    private fun publishSettings() {
        pendingSettings.set(currentSettings())
    }

    /**
     * The voicing the user configured, computed exactly as the platform chain computes it — see
     * [Voicing] — so capture mode sounds like the app they already set up.
     */
    private fun currentSettings(): PlaybackChain.Settings {
        val prefs = prefs()
        val preset = AudioController.Preset.fromKey(
            prefs.getString(AudioBoostService.KEY_PRESET, null)
        )
        val enhance = prefs.getBoolean(AudioBoostService.KEY_ENHANCE, false)
        val gaming = prefs.getBoolean(AudioBoostService.KEY_GAMING_MODE, false)
        val boost = AudioController.migrateBoost(prefs.getFloat(AudioBoostService.KEY_BOOST, 0f))
        val features = Feature.load(prefs)

        val hardware = hardware()
        val device = hardware.activeOutputDevice()
        val route = device?.let { HardwareProfile.routeForDeviceType(it.type) }
            ?: HardwareProfile.Route.SPEAKER
        val codec = device?.let { hardware.codecTier(it) } ?: HardwareProfile.CodecTier.UNKNOWN
        val ceiling = HardwareProfile.gainCeilingDb(
            route = route,
            tier = hardware.tier,
            dolbyPresent = hardware.isDolbyPresent,
            // Unconditionally true here, and truthfully so: PlaybackChain always ends in a
            // limiter, unlike the platform path where it depends on DynamicsProcessing having
            // attached. The route's full budget is genuinely available.
            limiterAvailable = true,
            thermalScale = hardware.thermalScale
        )

        return PlaybackChain.Settings(
            // The volume shapes the tone only. Unlike the platform chain this one works on the
            // signal before the volume is applied, so thresholds and headroom stay as they are.
            tone = Voicing.tone(
                enhance, preset, features, route, codec,
                attenuationDb = device?.let { hardware.mediaAttenuationDb(it.type) } ?: 0f
            ),
            density = Voicing.density(enhance, gaming, preset),
            gainDb = boost / AudioController.MAX_BOOST_PERCENT * ceiling,
            stereoDepth = Voicing.stereoDepth(
                enhance, gaming, preset, features, route, hardware.isSpatializerActive
            )
        )
    }

    // ── Plumbing ──────────────────────────────────────────────────────────────

    private fun audioManager(): AudioManager =
        getSystemService(Context.AUDIO_SERVICE) as AudioManager

    private fun notificationManager(): NotificationManager =
        getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

    /** Matching the device's own rate avoids a resample on both the way in and the way out. */
    private fun nativeSampleRate(): Int =
        audioManager().getProperty(AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE)
            ?.toIntOrNull() ?: DEFAULT_SAMPLE_RATE

    private fun nativeFramesPerBurst(): Int =
        audioManager().getProperty(AudioManager.PROPERTY_OUTPUT_FRAMES_PER_BUFFER)
            ?.toIntOrNull() ?: DEFAULT_FRAMES_PER_BURST

    private fun setPlaybackChainSuspended(suspended: Boolean) {
        if (!AudioBoostService.isActive) return
        runCatching {
            startService(
                Intent(this, AudioBoostService::class.java).setAction(
                    if (suspended) AudioBoostService.ACTION_CAPTURE_ACTIVE
                    else AudioBoostService.ACTION_CAPTURE_IDLE
                )
            )
        }
    }

    /**
     * Leaves after a refused start, taking the notification with it. Paired with the
     * unconditional [startForegroundCompat] above — the service must become foreground to
     * satisfy the framework, so it must also drop that state rather than leave a notification
     * for a session that never began.
     */
    private fun stopWithoutNotification() {
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    /**
     * The user ending the session. The worker releases every mute and stops the service itself
     * — joining it here would park the main thread behind a scan that may be stuck in a dump.
     */
    private fun shutdown() {
        stopRequested = true
        keepRunning = false
        scanSignal.release()
        if (worker == null) stopWithoutNotification()
    }

    override fun onDestroy() {
        keepRunning = false
        scanSignal.release()
        // Normally the worker has already finished by now: it is what stopped the service.
        worker?.join(1000)
        worker = null
        isRunning = false
        if (status == Status.RUNNING) status = Status.IDLE
        stopFollowingSettings()
        projection?.unregisterCallback(projectionCallback)
        runCatching { projection?.stop() }
        projection = null
        // Only now, with every mute released, does the platform chain come back.
        setPlaybackChainSuspended(false)
        super.onDestroy()
    }

    /**
     * Tells the user the session ended without them asking, and why. Without this the only sign
     * was the sound changing — "it stops by itself" with no way to tell which of a dozen reasons.
     */
    private fun notifyStopped(reason: Status) {
        val message = messageFor(reason) ?: return
        val open = PendingIntent.getActivity(
            this, 2,
            Intent(this, MainActivity::class.java).apply { flags = Intent.FLAG_ACTIVITY_SINGLE_TOP },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val text = getString(message)
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.capture_stopped_title))
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setSmallIcon(R.drawable.ic_boost)
            .setContentIntent(open)
            .setAutoCancel(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
        runCatching { notificationManager().notify(STOPPED_NOTIFICATION_ID, notification) }
    }

    private fun startForegroundCompat() {
        ServiceCompat.startForeground(
            this,
            NOTIFICATION_ID,
            buildNotification(),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
        )
    }

    private fun buildNotification(): Notification {
        val open = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
            },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stop = PendingIntent.getService(
            this, 1,
            Intent(this, SystemAudioService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(getString(R.string.capture_notification))
            .setSmallIcon(R.drawable.ic_boost)
            .setContentIntent(open)
            .addAction(0, getString(R.string.service_stop), stop)
            .setOngoing(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.capture_channel_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = getString(R.string.capture_channel_desc)
            setShowBadge(false)
        }
        notificationManager().createNotificationChannel(channel)
    }
}
