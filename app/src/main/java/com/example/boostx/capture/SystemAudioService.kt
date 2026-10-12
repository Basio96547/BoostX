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
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioPlaybackConfiguration
import android.media.AudioRecord
import android.media.AudioTrack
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
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import com.example.boostx.AudioBoostService
import com.example.boostx.AudioController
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
 *     chain does normally; that chain is stood down for the duration.
 *
 * The chain follows the app live: a change to boost, preset, enhancement, balance or gaming
 * mode, a new output device and a change of thermal state all reach it at the next block. It
 * used to be built once at start-up, which also meant that unplugging the headphones left the
 * headphone gain budget driving the built-in speaker.
 *
 * The honest costs, which the UI states plainly: a one-time ADB grant per device
 * ([ShellSetup]), added latency — audio lags video, which is felt most on film and least on
 * music — and apps that opt out of playback capture stay unprocessed rather than being muted
 * into silence.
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
         * Sessions were muted and playing, and nothing came back through the capture — the
         * apps forbid playback capture. Everything is unmuted and the session ends rather than
         * leaving the user with a silent phone.
         */
        CAPTURE_REFUSED,

        /**
         * Another app kept taking control of the muting effects — an equaliser or sound app on
         * the same sessions. Each loss lets the original through on top of the processed copy,
         * so after repeated losses the session ends rather than play everything twice.
         */
        CONTROL_LOST
    }

    companion object {
        private const val TAG = "BoostX/SystemAudio"

        const val CHANNEL_ID = "boostx_capture"
        const val NOTIFICATION_ID = 3
        const val ACTION_STOP = "com.example.boostx.CAPTURE_STOP"

        private const val EXTRA_RESULT_CODE = "result_code"
        private const val EXTRA_RESULT_DATA = "result_data"

        /** How often the session list is re-read so newly started apps get muted. */
        private const val RESCAN_INTERVAL_MS = 1000L

        /**
         * Buffer depth, in device bursts, for both the capture and the playback side.
         *
         * Deliberately generous. This path is not a low-latency path and cannot be made into
         * one — the audio has already been through a capture round trip before this code sees
         * it — so trading a few more milliseconds for room to absorb a scheduling hiccup is
         * free. Running it tight only buys dropouts.
         */
        private const val BUFFER_BURSTS = 8

        /**
         * How long a muted session may be playing while nothing at all comes through the
         * capture before the session is abandoned and every mute released.
         *
         * This is the last guard against silencing an app that forbids playback capture. The
         * symptom is unmistakable and device-independent: a session in `started` state, muted by
         * us, and pure digital silence arriving. Two seconds is well past any buffering gap and
         * well short of the user reaching for the volume key.
         */
        private const val SILENCE_LIMIT_NANOS = 2_000_000_000L

        /** Below this a captured block is digital silence, not quiet music. */
        private const val SILENCE_FLOOR = 1e-6f

        /** More control losses than this within [CONTROL_LOSS_WINDOW_MS] ends the session. */
        private const val CONTROL_LOSS_LIMIT = 3
        private const val CONTROL_LOSS_WINDOW_MS = 10_000L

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

        /** Buffering this path adds, in milliseconds, once measured. */
        @Volatile
        var latencyMs: Int = 0
            private set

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

    /**
     * `System.nanoTime()` of the last captured block that carried any signal; 0 until the first.
     * Written by the audio thread, read by the scanner thread.
     */
    @Volatile
    private var lastAudibleNanos = 0L

    /**
     * When the scanner first saw a muted session playing, in `nanoTime`; 0 while none is.
     * Scanner thread only.
     *
     * The watchdog measures silence from here and from [lastAudibleNanos], whichever is later.
     * It used to count every silent block since the last audible one — including the whole time
     * playback was paused — so resuming a track that opens on a fraction of a second of digital
     * silence tripped it instantly.
     */
    private var mutedPlayingSinceNanos = 0L

    /** Sessions whose mute another app took over, waiting for the scanner. */
    private val lostSessions = ConcurrentLinkedQueue<Int>()

    /** Times of recent control losses. Scanner thread only. */
    private val controlLosses = ArrayDeque<Long>()

    /** Newest voicing for the audio thread to pick up at its next block. */
    private val pendingSettings = AtomicReference<PlaybackChain.Settings?>(null)

    private var worker: Thread? = null
    private var projection: MediaProjection? = null
    private var hardware: HardwareProfile? = null

    private val handler = Handler(Looper.getMainLooper())

    /**
     * Wakes the scanner the instant playback changes anywhere on the device.
     *
     * Polling alone left a window up to [RESCAN_INTERVAL_MS] wide between an app starting a new
     * audio session and that session being muted — and during it the user hears the original
     * *and* the processed copy at once. It is not an edge case: sessions churn constantly, a
     * new one is minted on every track change, and a full second of doubled audio at every
     * track boundary is the single most audible thing this feature could do wrong.
     */
    private val scanSignal = Semaphore(0)

    private val playbackCallback = object : AudioManager.AudioPlaybackCallback() {
        override fun onPlaybackConfigChanged(configs: MutableList<AudioPlaybackConfiguration>) {
            // The callback cannot tell us the session id — that is not public API — but it can
            // tell us *when* to go and look, which turns a one-second window into the time it
            // takes to read a dump.
            scanSignal.release()
        }
    }

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            Log.i(TAG, "projection revoked by the system")
            shutdown()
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

        keepRunning = true
        isRunning = true
        status = Status.RUNNING
        lastAudibleNanos = 0L
        mutedPlayingSinceNanos = 0L
        lostSessions.clear()
        controlLosses.clear()
        setPlaybackChainSuspended(true)
        startFollowingSettings()
        worker = Thread({ runLoop(activeProjection) }, "BoostX-SystemAudio").apply { start() }

        // Never sticky: silently reopening a capture of everything the user plays is not a
        // decision the system gets to make on their behalf.
        return START_NOT_STICKY
    }

    private fun runLoop(projection: MediaProjection) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)

        var record: AudioRecord? = null
        var track: AudioTrack? = null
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

        try {
            val chain = PlaybackChain(sampleRate, CHANNELS)
            // The voicing published at start-up, in place before the first block.
            pendingSettings.getAndSet(null)?.let { chain.update(it) }

            record = openCapture(projection, sampleRate, framesPerBurst)
            track = openTrack(sampleRate, framesPerBurst)

            record.startRecording()
            track.play()

            // Everything this path buffers: the capture side, the playback side and the
            // limiter's lookahead. The system's own mixing and the output link come on top.
            latencyMs = ((record.bufferSizeInFrames + track.bufferSizeInFrames +
                chain.latencyFrames) * 1000L / sampleRate).toInt()

            // Session discovery runs on its own thread, and that is not a nicety.
            //
            // A scan spawns two `dumpsys` processes and parses well over a hundred kilobytes of
            // text. Doing that between two record/write calls — which is where it started out —
            // stalls the audio loop for far longer than one buffer period, once a second, and
            // it is plainly audible as a stutter on the beat of the rescan interval. The audio
            // thread now does nothing but read, process and write.
            scanner = Thread({ scanLoop(muter) }, "BoostX-SessionScan").apply { start() }
            audioManager().registerAudioPlaybackCallback(playbackCallback, handler)

            val buffer = FloatArray(framesPerBurst * CHANNELS)

            while (keepRunning) {
                // Anything the user changed since the last block lands here, at a boundary.
                pendingSettings.getAndSet(null)?.let { chain.update(it) }

                val read = record.read(buffer, 0, buffer.size, AudioRecord.READ_BLOCKING)
                if (read <= 0) {
                    if (read == AudioRecord.ERROR_DEAD_OBJECT ||
                        read == AudioRecord.ERROR_INVALID_OPERATION
                    ) break
                    continue
                }

                // Measured before processing: the chain's own limiter and gain would turn a
                // silent block into a slightly less silent one and hide exactly the condition
                // the watchdog is looking for.
                var peak = 0f
                for (i in 0 until read) {
                    val magnitude = abs(buffer[i])
                    if (magnitude > peak) peak = magnitude
                }
                if (peak >= SILENCE_FLOOR) lastAudibleNanos = System.nanoTime()

                chain.process(buffer, read / CHANNELS)
                track.write(buffer, 0, read, AudioTrack.WRITE_BLOCKING)
            }
        } catch (e: Throwable) {
            Log.e(TAG, "capture loop failed", e)
            status = Status.FAILED
        } finally {
            keepRunning = false
            runCatching { audioManager().unregisterAudioPlaybackCallback(playbackCallback) }
            // Wake the scanner out of its wait so shutdown does not sit through an interval.
            scanSignal.release()
            // Give an in-flight scan a moment to finish — but do not depend on it: close()
            // below turns anything the scanner does after this point into a no-op, so a scan
            // stuck in a slow dump cannot attach a mute after the mutes have been released.
            scanner?.join(2000)
            // Unmute before anything else: every other cleanup failure leaves the user with a
            // working phone, but a session left muted leaves them with a silent one.
            muter.close()
            activePackages = emptyList()
            runCatching { record?.stop() }
            record?.release()
            runCatching { track?.stop() }
            track?.release()
            isRunning = false
            latencyMs = 0
            stopSelf()
        }
    }

    /**
     * Rescans on its own thread until the session ends.
     *
     * Waits on [scanSignal] with a timeout rather than sleeping, so a playback change, a lost
     * mute or a shutdown all wake it at once instead of after a full interval.
     */
    private fun scanLoop(muter: SessionMuter) {
        while (keepRunning) {
            // Drained before the scan, not after: a change that lands *while* syncMutes is
            // reading leaves a permit behind, so the next wait returns immediately instead of
            // sleeping through a session that has already started.
            scanSignal.drainPermits()
            syncMutes(muter)
            scanSignal.tryAcquire(RESCAN_INTERVAL_MS, TimeUnit.MILLISECONDS)
        }
    }

    /** Re-reads the session list and brings the mutes in line with it. */
    private fun syncMutes(muter: SessionMuter) {
        val scan = SessionScanner.scan(this)
        // Shutdown may have begun while the dump was being read.
        if (!keepRunning) return
        if (!scan.readable) {
            status = Status.NEEDS_SETUP
            keepRunning = false
            return
        }

        if (!retakeLostSessions(muter)) return

        muter.sync(scan.sessions)
        val muted = muter.mutedSessions
        activePackages = scan.sessions
            .filter { it.captureAllowed && it.sessionId in muted }
            .map { it.packageName }
            .distinct()

        // The silence watchdog. If something we muted is genuinely playing and the capture is
        // handing back nothing at all, the app forbids playback capture and we have taken its
        // audio away with no way to give it back. Let go of everything and stop.
        val mutedAndPlaying = scan.sessions.any { it.isPlaying && it.sessionId in muted }
        if (!mutedAndPlaying) {
            mutedPlayingSinceNanos = 0L
            return
        }
        val now = System.nanoTime()
        if (mutedPlayingSinceNanos == 0L) mutedPlayingSinceNanos = now
        val silentSince = max(lastAudibleNanos, mutedPlayingSinceNanos)
        if (now - silentSince >= SILENCE_LIMIT_NANOS) {
            Log.w(TAG, "muted sessions are playing but the capture is silent — releasing")
            muter.close()
            status = Status.CAPTURE_REFUSED
            keepRunning = false
        }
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
                muter.close()
                status = Status.CONTROL_LOST
                keepRunning = false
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
    }

    private fun stopFollowingSettings() {
        prefs().unregisterOnSharedPreferenceChangeListener(prefsListener)
        runCatching { audioManager().unregisterAudioDeviceCallback(deviceCallback) }
        hardware?.stopThermalMonitoring()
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
            .coerceIn(0f, AudioController.MAX_BOOST_PERCENT)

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
            curve = Voicing.eqCurve(enhance, preset, Voicing.toneLiftFor(boost), route, codec),
            density = Voicing.density(enhance, gaming, preset),
            gainDb = boost / AudioController.MAX_BOOST_PERCENT * ceiling,
            balance = prefs.getInt(AudioBoostService.KEY_BALANCE, 0)
        )
    }

    // ── Audio I/O ─────────────────────────────────────────────────────────────

    private fun openCapture(
        projection: MediaProjection,
        sampleRate: Int,
        framesPerBurst: Int
    ): AudioRecord {
        // Playback capture is still a recording as far as the platform is concerned. Checked
        // here at the point of use rather than at start-up: the permission can be revoked
        // while the service is running, and this is also what lets lint verify the guard.
        if (ContextCompat.checkSelfPermission(this, android.Manifest.permission.RECORD_AUDIO)
            != android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            throw SecurityException("RECORD_AUDIO is required to capture playback")
        }

        val config = AudioPlaybackCaptureConfiguration.Builder(projection)
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
            .addMatchingUsage(AudioAttributes.USAGE_GAME)
            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
            // Without this the service captures its own output and re-processes it forever —
            // an echo that builds on itself until it is the only thing audible.
            .excludeUid(Process.myUid())
            .build()

        val format = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
            .setSampleRate(sampleRate)
            .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
            .build()

        val minBytes = AudioRecord.getMinBufferSize(
            sampleRate, AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_FLOAT
        )

        return AudioRecord.Builder()
            .setAudioFormat(format)
            .setBufferSizeInBytes(
                max(minBytes, framesPerBurst * CHANNELS * Float.SIZE_BYTES * BUFFER_BURSTS)
            )
            .setAudioPlaybackCaptureConfig(config)
            .build()
    }

    private fun openTrack(sampleRate: Int, framesPerBurst: Int): AudioTrack {
        val attributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
            .build()

        val format = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
            .setSampleRate(sampleRate)
            .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
            .build()

        val minBytes = AudioTrack.getMinBufferSize(
            sampleRate, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_FLOAT
        )

        // No PERFORMANCE_MODE_LOW_LATENCY here. That mode pins the track to the smallest buffer
        // the device will grant, which is the wrong trade on this path: the audio has already
        // been through a capture round trip, so a couple more milliseconds change nothing a
        // listener can hear, while the extra room is the difference between riding out a
        // scheduling hiccup and dropping a buffer.
        return AudioTrack.Builder()
            .setAudioAttributes(attributes)
            .setAudioFormat(format)
            .setBufferSizeInBytes(
                max(minBytes, framesPerBurst * CHANNELS * Float.SIZE_BYTES * BUFFER_BURSTS)
            )
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
    }

    private fun audioManager(): AudioManager =
        getSystemService(Context.AUDIO_SERVICE) as AudioManager

    /** Matching the device's own rate avoids a resample on both the way in and the way out. */
    private fun nativeSampleRate(): Int =
        audioManager().getProperty(AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE)
            ?.toIntOrNull() ?: DEFAULT_SAMPLE_RATE

    private fun nativeFramesPerBurst(): Int =
        audioManager().getProperty(AudioManager.PROPERTY_OUTPUT_FRAMES_PER_BUFFER)
            ?.toIntOrNull() ?: DEFAULT_FRAMES_PER_BURST

    // ── Lifecycle ─────────────────────────────────────────────────────────────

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
     * Asks a running session to end. The worker releases every mute and stops the service
     * itself — joining it here would park the main thread behind a scan that may be stuck in a
     * dump, for up to the worker's own two-second wait on it.
     */
    private fun shutdown() {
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
        (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
            .createNotificationChannel(channel)
    }
}
