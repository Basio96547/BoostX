package com.example.boostx.capture

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Process
import android.util.Log
import androidx.annotation.RequiresApi
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.example.boostx.AudioBoostService
import com.example.boostx.AudioController
import com.example.boostx.HardwareProfile
import com.example.boostx.MainActivity
import com.example.boostx.R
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
 * The honest costs, which the UI states plainly: a one-time ADB grant per device
 * ([ShellSetup]), added latency — audio lags video, which is felt most on film and least on
 * music — and apps that opt out of playback capture stay unprocessed rather than being muted
 * into silence.
 */
@RequiresApi(Build.VERSION_CODES.Q)
class SystemAudioService : Service() {

    enum class Status { IDLE, RUNNING, NEEDS_SETUP, NO_PROJECTION, FAILED }

    companion object {
        private const val TAG = "BoostX/SystemAudio"

        const val CHANNEL_ID = "boostx_capture"
        const val NOTIFICATION_ID = 3
        const val ACTION_STOP = "com.example.boostx.CAPTURE_STOP"

        private const val EXTRA_RESULT_CODE = "result_code"
        private const val EXTRA_RESULT_DATA = "result_data"

        /** How often the session list is re-read so newly started apps get muted. */
        private const val RESCAN_INTERVAL_MS = 1000L

        /** Granularity of the scanner's sleep, so shutdown does not wait out a whole interval. */
        private const val SHUTDOWN_POLL_MS = 50L

        /**
         * Buffer depth, in device bursts, for both the capture and the playback side.
         *
         * Deliberately generous. This path is not a low-latency path and cannot be made into
         * one — the audio has already been through a capture round trip before this code sees
         * it — so trading a few more milliseconds for room to absorb a scheduling hiccup is
         * free. Running it tight only buys dropouts.
         */
        private const val BUFFER_BURSTS = 8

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

        /** Round-trip buffer latency in milliseconds, once measured. */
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
    private var worker: Thread? = null
    private var projection: MediaProjection? = null

    private val handler = Handler(Looper.getMainLooper())

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            Log.i(TAG, "projection revoked by the system")
            shutdown()
        }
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
        setPlaybackChainSuspended(true)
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
        val muter = SessionMuter(Process.myUid())
        val sampleRate = nativeSampleRate()
        val framesPerBurst = nativeFramesPerBurst()

        try {
            val chain = buildChain(sampleRate)
            record = openCapture(projection, sampleRate, framesPerBurst)
            track = openTrack(sampleRate, framesPerBurst)

            record.startRecording()
            track.play()

            latencyMs = (framesPerBurst * BUFFER_BURSTS * 1000) / sampleRate

            // Session discovery runs on its own thread, and that is not a nicety.
            //
            // A scan spawns two `dumpsys` processes and parses well over a hundred kilobytes of
            // text. Doing that between two record/write calls — which is where it started out —
            // stalls the audio loop for far longer than one buffer period, once a second, and
            // it is plainly audible as a stutter on the beat of the rescan interval. The audio
            // thread now does nothing but read, process and write.
            scanner = Thread({ scanLoop(muter) }, "BoostX-SessionScan").apply { start() }

            val frames = framesPerBurst
            val buffer = FloatArray(frames * CHANNELS)

            while (keepRunning) {
                val read = record.read(buffer, 0, buffer.size, AudioRecord.READ_BLOCKING)
                if (read <= 0) {
                    if (read == AudioRecord.ERROR_DEAD_OBJECT ||
                        read == AudioRecord.ERROR_INVALID_OPERATION
                    ) break
                    continue
                }

                chain.process(buffer, read / CHANNELS)
                track.write(buffer, 0, read, AudioTrack.WRITE_BLOCKING)
            }
        } catch (e: Throwable) {
            Log.e(TAG, "capture loop failed", e)
            status = Status.FAILED
        } finally {
            keepRunning = false
            // Join before releasing: the scanner thread is the only one that touches the muter,
            // and unmuting underneath it would race with a sync already in flight.
            scanner?.join(2000)
            // Unmute before anything else: every other cleanup failure leaves the user with a
            // working phone, but a session left muted leaves them with a silent one.
            muter.releaseAll()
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
     * Sleeps in short steps rather than one long one so that stopping the service is prompt
     * instead of waiting out a full interval before the mutes are released.
     */
    private fun scanLoop(muter: SessionMuter) {
        while (keepRunning) {
            syncMutes(muter)
            var slept = 0L
            while (keepRunning && slept < RESCAN_INTERVAL_MS) {
                Thread.sleep(SHUTDOWN_POLL_MS)
                slept += SHUTDOWN_POLL_MS
            }
        }
    }

    /** Re-reads the session list and brings the mutes in line with it. */
    private fun syncMutes(muter: SessionMuter) {
        val scan = SessionScanner.scan(this)
        if (!scan.readable) {
            status = Status.NEEDS_SETUP
            keepRunning = false
            return
        }
        muter.sync(scan.sessions)
        activePackages = scan.sessions
            .filter { it.captureAllowed && it.sessionId in muter.mutedSessions }
            .map { it.packageName }
            .distinct()
    }

    /**
     * Builds the software voicing from the user's saved settings, so capture mode sounds like
     * the app they already configured rather than like a separate product.
     */
    private fun buildChain(sampleRate: Int): PlaybackChain {
        val prefs = getSharedPreferences(AudioBoostService.PREFS, MODE_PRIVATE)
        val preset = AudioController.Preset.fromKey(
            prefs.getString(AudioBoostService.KEY_PRESET, null)
        )
        val enhance = prefs.getBoolean(AudioBoostService.KEY_ENHANCE, false)
        val boost = prefs.getFloat(AudioBoostService.KEY_BOOST, 0f)

        val hardware = HardwareProfile(this)
        val route = hardware.activeOutputDevice()
            ?.let { HardwareProfile.routeForDeviceType(it.type) }
            ?: HardwareProfile.Route.SPEAKER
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

        return PlaybackChain(sampleRate, CHANNELS).apply {
            curve = if (enhance) preset.curve else FloatArray(PlaybackChain.BAND_EDGES.size)
            gainDb = (boost / AudioController.MAX_BOOST_PERCENT) * ceiling
            balance = prefs.getInt(AudioBoostService.KEY_BALANCE, 0)
            autoLoudness = prefs.getBoolean(AudioBoostService.KEY_NORMALIZE, false)
        }
    }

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

        // No PERFORMANCE_MODE_LOW_LATENCY here, unlike the microphone monitor. That mode pins
        // the track to the smallest buffer the device will grant, which is the wrong trade on
        // this path: the audio has already been through a capture round trip, so a couple more
        // milliseconds change nothing a listener can hear, while the extra room is the
        // difference between riding out a scheduling hiccup and dropping a buffer.
        return AudioTrack.Builder()
            .setAudioAttributes(attributes)
            .setAudioFormat(format)
            .setBufferSizeInBytes(
                max(minBytes, framesPerBurst * CHANNELS * Float.SIZE_BYTES * BUFFER_BURSTS)
            )
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
    }

    /** Matching the device's own rate avoids a resample on both the way in and the way out. */
    private fun nativeSampleRate(): Int {
        val audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        return audioManager.getProperty(AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE)
            ?.toIntOrNull() ?: DEFAULT_SAMPLE_RATE
    }

    private fun nativeFramesPerBurst(): Int {
        val audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        return audioManager.getProperty(AudioManager.PROPERTY_OUTPUT_FRAMES_PER_BUFFER)
            ?.toIntOrNull() ?: DEFAULT_FRAMES_PER_BURST
    }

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

    private fun shutdown() {
        keepRunning = false
        worker?.join(1000)
        worker = null
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        keepRunning = false
        worker?.join(1000)
        worker = null
        isRunning = false
        if (status == Status.RUNNING) status = Status.IDLE
        projection?.unregisterCallback(projectionCallback)
        runCatching { projection?.stop() }
        projection = null
        setPlaybackChainSuspended(false)
        super.onDestroy()
    }

    private fun startForegroundCompat() {
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
        } else {
            0
        }
        ServiceCompat.startForeground(this, NOTIFICATION_ID, buildNotification(), type)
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
