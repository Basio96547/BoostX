package com.example.boostx.ai

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AudioEffect
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import android.os.Build
import android.os.IBinder
import android.os.Process
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.example.boostx.AudioBoostService
import com.example.boostx.MainActivity
import com.example.boostx.R
import kotlin.math.max

/**
 * Live neural monitoring: microphone → GTCRN → voicing → your headphones.
 *
 * This is the only real-time surface the neural stage can legitimately have. Android hands an
 * app a *copy* of other apps' playback, never the stream itself, so there is no way to filter
 * what YouTube is playing and substitute the result — the original keeps going to the output
 * and the two would comb-filter against each other. The microphone, by contrast, is genuinely
 * ours end to end.
 *
 * **Headphones are mandatory.** Speaker output would feed straight back into the microphone,
 * and a denoiser in that loop does not prevent howling, it just decides which frequency wins.
 * The service refuses to start on the built-in speaker and stops if the route changes to it.
 */
class LiveEnhanceService : Service() {

    enum class Status {
        IDLE,

        /** Running normally. */
        RUNNING,

        /** Refused: audio would loop back from the speaker into the microphone. */
        NEEDS_HEADPHONES,

        /** Refused: RECORD_AUDIO has not been granted. */
        NEEDS_PERMISSION,

        /** The capture or playback path could not be opened at all. */
        FAILED
    }

    companion object {
        private const val TAG = "BoostX/LiveEnhance"

        const val CHANNEL_ID = "boostx_neural"
        const val NOTIFICATION_ID = 2
        const val ACTION_STOP = "com.example.boostx.NEURAL_STOP"

        @Volatile
        var isRunning: Boolean = false
            private set

        /** Why the last start attempt ended where it did — read by the UI. */
        @Volatile
        var status: Status = Status.IDLE
            private set

        /** Median inference time in microseconds over the last window, or 0 before one. */
        @Volatile
        var frameMicros: Long = 0
            private set

        fun start(context: Context) {
            ContextCompat.startForegroundService(
                context, Intent(context, LiveEnhanceService::class.java)
            )
        }

        fun stop(context: Context) {
            context.startService(
                Intent(context, LiveEnhanceService::class.java).setAction(ACTION_STOP)
            )
        }

        /**
         * Output routes that put a speaker somewhere other than the user's ear canal.
         * Everything else is a loopback risk.
         */
        private val SAFE_OUTPUTS = intArrayOf(
            AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
            AudioDeviceInfo.TYPE_WIRED_HEADSET,
            AudioDeviceInfo.TYPE_USB_HEADSET,
            AudioDeviceInfo.TYPE_USB_DEVICE,
            AudioDeviceInfo.TYPE_USB_ACCESSORY,
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
            AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
            AudioDeviceInfo.TYPE_HEARING_AID
        )

        /** How many hops between status/metric publications. ~1 s. */
        private const val METRIC_INTERVAL_FRAMES = 62
    }

    @Volatile
    private var keepRunning = false
    private var worker: Thread? = null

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
        // startForeground FIRST, before any check that might refuse the start.
        //
        // The framework gives a service started with startForegroundService() a few seconds to
        // call startForeground(), and missing that deadline is not a warning — it throws
        // ForegroundServiceDidNotStartInTimeException and kills the process. Calling stopSelf()
        // instead does not excuse it. This service refuses to start whenever headphones are
        // not connected, which is the common case, so every one of those refusals used to take
        // the whole app down with it.
        startForegroundCompat()

        if (worker != null) return START_NOT_STICKY

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            status = Status.NEEDS_PERMISSION
            stopWithoutNotification()
            return START_NOT_STICKY
        }
        if (!headphonesConnected()) {
            status = Status.NEEDS_HEADPHONES
            stopWithoutNotification()
            return START_NOT_STICKY
        }

        suspendPlaybackNormalisation(true)

        keepRunning = true
        isRunning = true
        status = Status.RUNNING
        worker = Thread({ runLoop() }, "BoostX-NeuralMonitor").apply { start() }

        // Not sticky: a silent restart would reopen the microphone without the user asking.
        return START_NOT_STICKY
    }

    private fun runLoop() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)

        var record: AudioRecord? = null
        var track: AudioTrack? = null
        val suppressed = mutableListOf<AudioEffect>()
        val enhancer = NeuralEngine.newEnhancer(this)

        try {
            record = openRecord()
            track = openTrack()
            disablePlatformPreprocessing(record.audioSessionId, suppressed)

            record.startRecording()
            track.play()

            val hop = Stft.HOP
            val input = FloatArray(hop)
            val output = FloatArray(hop)
            val timings = LongArray(METRIC_INTERVAL_FRAMES)
            var tick = 0

            while (keepRunning) {
                val read = record.read(input, 0, hop, AudioRecord.READ_BLOCKING)
                if (read <= 0) {
                    if (read == AudioRecord.ERROR_INVALID_OPERATION || read == AudioRecord.ERROR_DEAD_OBJECT) break
                    continue
                }

                val started = System.nanoTime()
                val produced = enhancer.processInto(input, read, output)
                timings[tick % METRIC_INTERVAL_FRAMES] = System.nanoTime() - started

                if (produced > 0) track.write(output, 0, produced, AudioTrack.WRITE_BLOCKING)

                if (++tick % METRIC_INTERVAL_FRAMES == 0) {
                    val sorted = timings.copyOf().also { it.sort() }
                    frameMicros = sorted[sorted.size / 2] / 1000
                    // Re-check the route rather than trusting the start-time check: unplugging
                    // mid-session is exactly how a monitoring loop turns into feedback.
                    if (!headphonesConnected()) {
                        status = Status.NEEDS_HEADPHONES
                        break
                    }
                }
            }
        } catch (e: SecurityException) {
            Log.w(TAG, "microphone permission gone", e)
            status = Status.NEEDS_PERMISSION
        } catch (e: Throwable) {
            Log.e(TAG, "monitor loop failed", e)
            status = Status.FAILED
        } finally {
            runCatching { record?.stop() }
            record?.release()
            runCatching { track?.stop() }
            track?.release()
            suppressed.forEach { runCatching { it.release() } }
            enhancer.close()
            isRunning = false
            frameMicros = 0
            // stopSelf() from the worker so a route change or a device error tears the
            // foreground notification down too, instead of leaving a dead "running" chip.
            stopSelf()
        }
    }

    /**
     * Opens the capture path with as little platform processing as the device will allow.
     *
     * `UNPROCESSED` is the whole point where it exists: it is the only source that promises no
     * vendor tuning between the microphone and this code. Vendor noise suppression is not a
     * head start for a denoiser, it is damage — it has already made irreversible decisions
     * about which time-frequency bins were noise, and GTCRN was trained on unprocessed audio.
     * Where the device does not advertise it, `VOICE_RECOGNITION` is the next-least-processed
     * source, and never `VOICE_COMMUNICATION`, which enables the full call-processing stack.
     */
    private fun openRecord(): AudioRecord {
        // Re-checked here, not just in onStartCommand. The user can revoke the permission
        // between that check and this thread reaching the microphone, and the window is real
        // because the benchmark and session build sit in between. Checking at the point of use
        // is also what lets lint verify the guard.
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            throw SecurityException("RECORD_AUDIO was revoked before capture started")
        }

        val audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val unprocessedSupported = audioManager
            .getProperty(AudioManager.PROPERTY_SUPPORT_AUDIO_SOURCE_UNPROCESSED) == "true"

        val source = if (unprocessedSupported) {
            MediaRecorder.AudioSource.UNPROCESSED
        } else {
            MediaRecorder.AudioSource.VOICE_RECOGNITION
        }

        val format = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
            .setSampleRate(Stft.SAMPLE_RATE)
            .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
            .build()

        val minBytes = AudioRecord.getMinBufferSize(
            Stft.SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_FLOAT
        )
        val bufferBytes = max(minBytes, Stft.HOP * Float.SIZE_BYTES * 8)

        return AudioRecord.Builder()
            .setAudioSource(source)
            .setAudioFormat(format)
            .setBufferSizeInBytes(bufferBytes)
            .build()
    }

    /**
     * Playback at [AudioAttributes.USAGE_MEDIA] on purpose: that lands it on the music stream,
     * where BoostX's own global effect chain is already attached. The monitored voice
     * therefore inherits the user's EQ, boost and limiter for free — which is what "add sound
     * enhancement" means here — instead of arriving dry through a separate path.
     */
    private fun openTrack(): AudioTrack {
        val attributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()

        val format = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
            .setSampleRate(Stft.SAMPLE_RATE)
            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
            .build()

        val minBytes = AudioTrack.getMinBufferSize(
            Stft.SAMPLE_RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_FLOAT
        )

        return AudioTrack.Builder()
            .setAudioAttributes(attributes)
            .setAudioFormat(format)
            .setBufferSizeInBytes(max(minBytes, Stft.HOP * Float.SIZE_BYTES * 8))
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
            .build()
    }

    /**
     * Explicitly switches off the platform effects that may be attached to the capture session
     * by default, and keeps them alive in [holder] so they stay off — releasing an effect
     * hands the session back to its default state.
     *
     * All three fight the model rather than help it: noise suppression pre-empts its job with
     * a cruder algorithm, automatic gain control moves the level underneath a network trained
     * on stable input, and echo cancellation is meaningless here because nothing of ours is
     * coming out of a speaker.
     */
    private fun disablePlatformPreprocessing(sessionId: Int, holder: MutableList<AudioEffect>) {
        fun disable(name: String, available: Boolean, create: () -> AudioEffect?) {
            if (!available) return
            runCatching {
                create()?.let {
                    it.enabled = false
                    holder += it
                    Log.d(TAG, "$name disabled on session $sessionId")
                }
            }.onFailure { Log.d(TAG, "could not take control of $name", it) }
        }

        disable("NoiseSuppressor", NoiseSuppressor.isAvailable()) { NoiseSuppressor.create(sessionId) }
        disable("AutomaticGainControl", AutomaticGainControl.isAvailable()) {
            AutomaticGainControl.create(sessionId)
        }
        disable("AcousticEchoCanceler", AcousticEchoCanceler.isAvailable()) {
            AcousticEchoCanceler.create(sessionId)
        }
    }

    private fun headphonesConnected(): Boolean {
        val audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        return audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            .any { device -> SAFE_OUTPUTS.any { it == device.type } }
    }

    /** Tells the playback chain to hold its own auto-loudness while we own gain. */
    private fun suspendPlaybackNormalisation(suspend: Boolean) {
        if (!AudioBoostService.isActive) return
        runCatching {
            startService(
                Intent(this, AudioBoostService::class.java).setAction(
                    if (suspend) AudioBoostService.ACTION_NEURAL_ACTIVE
                    else AudioBoostService.ACTION_NEURAL_IDLE
                )
            )
        }
    }

    /**
     * Leaves after a refused start, taking the notification with it.
     *
     * Paired with the unconditional [startForegroundCompat] above: the service has to become
     * foreground to satisfy the framework, so it also has to drop that state explicitly rather
     * than leaving a notification for a session that never began.
     */
    private fun stopWithoutNotification() {
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun shutdown() {
        keepRunning = false
        worker?.join(500)
        worker = null
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        keepRunning = false
        worker?.join(500)
        worker = null
        isRunning = false
        if (status == Status.RUNNING) status = Status.IDLE
        suspendPlaybackNormalisation(false)
        super.onDestroy()
    }

    private fun startForegroundCompat() {
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE or
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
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
            Intent(this, LiveEnhanceService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(getString(R.string.neural_monitor_notification))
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
            getString(R.string.neural_channel_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = getString(R.string.neural_channel_desc)
            setShowBadge(false)
        }
        (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
            .createNotificationChannel(channel)
    }
}
