package com.example.boostx.capture

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.AudioTimestamp
import android.media.AudioTrack
import android.media.projection.MediaProjection
import android.os.Build
import android.os.Process
import android.os.SystemClock
import android.util.Log
import androidx.annotation.RequiresApi
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * The two audio streams of system-wide processing — the capture coming in and the processed
 * copy going out — and everything that decides how late that copy is.
 *
 * **Output path.** The track asks for the low-latency path. Without it, a media track playing
 * music is routed to the deep-buffer output, whose large hardware periods exist to save power on
 * background music; measured on the S25 Ultra that put the copy around 185 ms behind before the
 * system's own capture pipeline was even counted. Lip sync on video is the cost this feature
 * pays, and that path doubled it.
 *
 * **Buffer size.** The track's capacity is large, but the size it runs at is set by
 * [LatencyTuner]: small to begin with, one step larger whenever the track runs dry. It settles on
 * the least this device can sustain instead of paying for the worst case all the time.
 *
 * **Latency readout.** Measured, not added up: a capture timestamp and a playback timestamp,
 * taken together, give the delay of the whole path — see [CaptureLatency.estimateMs].
 *
 * Owned by the audio thread; nothing here is thread-safe.
 */
@RequiresApi(Build.VERSION_CODES.Q)
internal class CaptureIo(
    private val projection: MediaProjection,
    private val sampleRate: Int,
    private val framesPerBurst: Int,
    private val chainDelayFrames: Int,
    excludedUids: Set<Int>
) {
    private companion object {
        const val TAG = "BoostX/CaptureIo"
        const val CHANNELS = 2

        /** Capture buffer depth in device bursts. Read promptly, so it adds little delay. */
        const val RECORD_BURSTS = 8

        /**
         * Where the playback buffer starts. The capture arrives in bursts of the system's
         * capture period — about 21 ms on the target devices — so the track has to ride out one
         * whole burst plus some scheduling slack before it can be fed again.
         */
        const val TRACK_FLOOR_MS = 32
        const val TRACK_STEP_MS = 8
        const val TRACK_CAPACITY_MS = 200

        /** A ramp over the first frames after a stream opens, so it does not start on a click. */
        const val FADE_IN_MS = 10

        const val LATENCY_INTERVAL_NANOS = 1_000_000_000L

        /** Measurements outside this are a timestamp glitch, not a delay. */
        const val LATENCY_SANE_MAX_MS = 2000.0
    }

    private var record: AudioRecord = openRecord(excludedUids)
    private val track: AudioTrack = try {
        openTrack()
    } catch (e: Exception) {
        record.release()
        throw e
    }
    private val tuner = LatencyTuner(
        floorFrames = msToFrames(TRACK_FLOOR_MS),
        stepFrames = msToFrames(TRACK_STEP_MS),
        capacityFrames = track.bufferCapacityInFrames
    )

    private var framesWritten = 0L
    private var writtenAtRecordStart = 0L
    private var fadeInRemaining = 0
    private val fadeInFrames = msToFrames(FADE_IN_MS)

    private val recordStamp = AudioTimestamp()
    private val trackStamp = AudioTimestamp()
    private var nextLatencyCheck = 0L
    private var measuredLatencyMs = -1.0

    /** Delay of the processed copy, in milliseconds: measured once possible, estimated until then. */
    val latencyMs: Int
        get() = if (measuredLatencyMs >= 0) measuredLatencyMs.roundToInt()
                else ((track.bufferSizeInFrames + framesPerBurst + chainDelayFrames) * 1000L / sampleRate).toInt()

    init {
        try {
            track.setBufferSizeInFrames(tuner.targetFrames)
            // Prime the track with silence so it starts with a full buffer instead of a string
            // of underruns that would each push the tuner one step higher.
            prefill(track.bufferSizeInFrames)
            track.play()
            startRecord()
            Log.i(
                TAG,
                "streams open: track mode=${performanceModeName(track.performanceMode)} " +
                    "size=${track.bufferSizeInFrames}/${track.bufferCapacityInFrames} frames, " +
                    "record buffer=${record.bufferSizeInFrames} frames, rate=$sampleRate, " +
                    "excluded uids=$excludedUids"
            )
        } catch (e: Exception) {
            release()
            throw e
        }
    }

    /** Blocking read; the return value is [AudioRecord.read]'s. */
    fun read(buffer: FloatArray): Int =
        record.read(buffer, 0, buffer.size, AudioRecord.READ_BLOCKING)

    /** Blocking write of [samples] interleaved samples. False when the track has died. */
    fun write(buffer: FloatArray, samples: Int): Boolean {
        if (fadeInRemaining > 0) applyFadeIn(buffer, samples / CHANNELS)
        val written = track.write(buffer, 0, samples, AudioTrack.WRITE_BLOCKING)
        if (written < 0) {
            if (written == AudioTrack.ERROR_DEAD_OBJECT) return false
            Log.w(TAG, "track write failed: $written")
            return true
        }
        framesWritten += written / CHANNELS
        return true
    }

    /** Per-block upkeep: grows the buffer after an underrun, and samples the latency once a second. */
    fun maintain() {
        if (tuner.onUnderrunCount(track.underrunCount, SystemClock.elapsedRealtime())) {
            track.setBufferSizeInFrames(tuner.targetFrames)
            Log.i(TAG, "underrun — playback buffer now ${track.bufferSizeInFrames} frames, latency ~$latencyMs ms")
        }

        val now = System.nanoTime()
        if (now < nextLatencyCheck) return
        nextLatencyCheck = now + LATENCY_INTERVAL_NANOS
        if (record.getTimestamp(recordStamp, AudioTimestamp.TIMEBASE_MONOTONIC) != AudioRecord.SUCCESS) return
        if (!track.getTimestamp(trackStamp)) return
        val ms = CaptureLatency.estimateMs(
            recordFrame = recordStamp.framePosition,
            recordNanos = recordStamp.nanoTime,
            trackFrame = trackStamp.framePosition,
            trackNanos = trackStamp.nanoTime,
            writtenAtRecordStart = writtenAtRecordStart,
            chainDelayFrames = chainDelayFrames,
            sampleRate = sampleRate
        )
        if (ms < 0 || ms > LATENCY_SANE_MAX_MS) return
        val first = measuredLatencyMs < 0
        measuredLatencyMs = if (first) ms else measuredLatencyMs * 0.8 + ms * 0.2
        if (first) Log.i(TAG, "latency measured: ~${ms.roundToInt()} ms")
    }

    /**
     * Rebuilds the capture with a new exclusion list, leaving the track playing. A capture
     * configuration cannot change once built, so taking an app out of it means a new one.
     */
    fun reopenRecord(excludedUids: Set<Int>) {
        runCatching { record.stop() }
        record.release()
        record = openRecord(excludedUids)
        startRecord()
        Log.i(TAG, "capture reopened, excluded uids=$excludedUids")
    }

    /**
     * Stops the copy at once. Pausing lets the mixer ramp it out rather than cut it, and the
     * flush drops whatever is still queued so none of it can overlap the originals coming back.
     */
    fun silence() {
        runCatching {
            track.pause()
            track.flush()
        }
    }

    fun release() {
        runCatching { record.stop() }
        record.release()
        runCatching { track.stop() }
        track.release()
    }

    private fun startRecord() {
        // Frame positions restart with every capture stream; remember where the track was.
        writtenAtRecordStart = framesWritten
        measuredLatencyMs = -1.0
        fadeInRemaining = fadeInFrames
        record.startRecording()
        tuner.restart(SystemClock.elapsedRealtime())
    }

    private fun prefill(frames: Int) {
        val silence = FloatArray(frames * CHANNELS)
        val written = track.write(silence, 0, silence.size, AudioTrack.WRITE_NON_BLOCKING)
        if (written > 0) framesWritten += written / CHANNELS
    }

    private fun applyFadeIn(buffer: FloatArray, frames: Int) {
        val done = fadeInFrames - fadeInRemaining
        val count = minOf(frames, fadeInRemaining)
        for (frame in 0 until count) {
            val gain = (done + frame + 1).toFloat() / fadeInFrames
            for (channel in 0 until CHANNELS) buffer[frame * CHANNELS + channel] *= gain
        }
        fadeInRemaining -= count
    }

    private fun msToFrames(ms: Int): Int = sampleRate * ms / 1000

    // SystemAudioService verifies RECORD_AUDIO before it builds this class or asks for a reopen.
    @SuppressLint("MissingPermission")
    private fun openRecord(excludedUids: Set<Int>): AudioRecord {
        val config = AudioPlaybackCaptureConfiguration.Builder(projection)
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
            .addMatchingUsage(AudioAttributes.USAGE_GAME)
            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
            // Without this the service captures its own output and re-processes it forever —
            // an echo that builds on itself until it is the only thing audible.
            .excludeUid(Process.myUid())
            .apply {
                // Apps whose sessions cannot be muted: capturing them as well would play them
                // twice, the untouched original and the processed copy on top of it.
                for (uid in excludedUids) excludeUid(uid)
            }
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
                max(minBytes, framesPerBurst * CHANNELS * Float.SIZE_BYTES * RECORD_BURSTS)
            )
            .setAudioPlaybackCaptureConfig(config)
            .build()
    }

    private fun openTrack(): AudioTrack {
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
        val capacityBytes = max(minBytes, msToFrames(TRACK_CAPACITY_MS) * CHANNELS * Float.SIZE_BYTES)

        fun build(lowLatency: Boolean): AudioTrack = AudioTrack.Builder()
            .setAudioAttributes(attributes)
            .setAudioFormat(format)
            .setBufferSizeInBytes(capacityBytes)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .apply { if (lowLatency) setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY) }
            .build()

        // The low-latency path is a request the platform may decline; if building with it fails
        // outright, the ordinary path still works.
        return try {
            build(lowLatency = true)
        } catch (e: Exception) {
            Log.w(TAG, "low-latency track refused, using the standard path", e)
            build(lowLatency = false)
        }
    }

    private fun performanceModeName(mode: Int): String = when (mode) {
        AudioTrack.PERFORMANCE_MODE_LOW_LATENCY -> "low-latency"
        AudioTrack.PERFORMANCE_MODE_POWER_SAVING -> "power-saving"
        else -> "standard"
    }
}
