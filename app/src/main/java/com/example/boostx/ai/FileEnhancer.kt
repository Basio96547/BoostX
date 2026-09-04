package com.example.boostx.ai

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.util.Log
import java.io.File
import java.nio.ByteOrder
import kotlin.math.min

/**
 * Offline cleanup of an audio or video file already on the device.
 *
 * This is the one path where the neural stage reaches content from other apps. It cannot
 * filter a stream while YouTube is playing it — Android gives an app a copy of playback, never
 * the stream itself — but a file that has been *downloaded* is just bytes, and those we own.
 * A saved lecture, a voice note, the audio of a downloaded clip: all fair game.
 *
 * Decoding goes through [MediaCodec], so anything the device can play is accepted — m4a, mp3,
 * opus, the audio track of an mp4. Output is 16 kHz mono WAV, because that is what GTCRN
 * actually produces; writing it back at 48 kHz would be upsampling silence above 8 kHz and
 * pretending otherwise.
 *
 * Runs far faster than real time — the model is the cheap part, and there is no 16 ms deadline
 * to respect — but it is still blocking work and belongs on a background thread.
 */
internal object FileEnhancer {

    private const val TAG = "BoostX/FileEnhancer"
    private const val DEQUEUE_TIMEOUT_US = 10_000L

    /** Samples handed to the enhancer at a time. Large enough that per-call overhead vanishes. */
    private const val CHUNK = 4096

    class UnsupportedInput(message: String) : Exception(message)

    data class Result(
        val output: File,
        val durationSeconds: Float,
        /** Wall-clock seconds spent. Divided into [durationSeconds] this is the speed-up. */
        val elapsedSeconds: Float,
        /** False when the model was unavailable and only voicing was applied. */
        val neuralApplied: Boolean
    )

    /**
     * Decodes [input], runs it through the full chain, and writes [output].
     *
     * @param onProgress called with 0..1 on the calling thread; may be invoked often.
     * @throws UnsupportedInput when the file has no decodable audio track.
     */
    fun enhance(
        context: Context,
        input: Uri,
        output: File,
        onProgress: (Float) -> Unit = {}
    ): Result {
        val startedAt = System.nanoTime()
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        val enhancer = NeuralEngine.newEnhancer(context)

        try {
            extractor.setDataSource(context, input, null)
            val trackIndex = (0 until extractor.trackCount).firstOrNull { index ->
                extractor.getTrackFormat(index)
                    .getString(MediaFormat.KEY_MIME)
                    ?.startsWith("audio/") == true
            } ?: throw UnsupportedInput("no audio track in $input")

            extractor.selectTrack(trackIndex)
            val inputFormat = extractor.getTrackFormat(trackIndex)
            val mime = inputFormat.getString(MediaFormat.KEY_MIME)
                ?: throw UnsupportedInput("track has no MIME type")

            val totalDurationUs = runCatching { inputFormat.getLong(MediaFormat.KEY_DURATION) }
                .getOrDefault(0L)

            codec = MediaCodec.createDecoderByType(mime).apply {
                configure(inputFormat, null, null, 0)
                start()
            }

            return decodeLoop(
                extractor, codec, enhancer, output, totalDurationUs, startedAt, onProgress
            )
        } finally {
            runCatching { codec?.stop() }
            codec?.release()
            extractor.release()
            enhancer.close()
        }
    }

    private fun decodeLoop(
        extractor: MediaExtractor,
        codec: MediaCodec,
        enhancer: SpeechEnhancer,
        output: File,
        totalDurationUs: Long,
        startedAt: Long,
        onProgress: (Float) -> Unit
    ): Result {
        val bufferInfo = MediaCodec.BufferInfo()
        var inputDone = false
        var outputDone = false
        var writtenSamples = 0L

        // Filled once the decoder reports its real output format, which is the only reliable
        // source for channel count and rate — the extractor's format can disagree.
        var resampler: Resampler? = null
        var channels = 1
        var pcmFloat = false

        WavWriter(output).use { writer ->
            while (!outputDone) {
                if (!inputDone) {
                    val inputIndex = codec.dequeueInputBuffer(DEQUEUE_TIMEOUT_US)
                    if (inputIndex >= 0) {
                        val buffer = codec.getInputBuffer(inputIndex)!!
                        val size = extractor.readSampleData(buffer, 0)
                        if (size < 0) {
                            codec.queueInputBuffer(
                                inputIndex, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM
                            )
                            inputDone = true
                        } else {
                            codec.queueInputBuffer(inputIndex, 0, size, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                    }
                }

                when (val outputIndex = codec.dequeueOutputBuffer(bufferInfo, DEQUEUE_TIMEOUT_US)) {
                    MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val format = codec.outputFormat
                        channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                        val rate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        pcmFloat = runCatching {
                            format.getInteger(MediaFormat.KEY_PCM_ENCODING)
                        }.getOrNull() == android.media.AudioFormat.ENCODING_PCM_FLOAT
                        resampler = Resampler(rate, Stft.SAMPLE_RATE)
                        Log.d(TAG, "decoding ${rate}Hz x$channels float=$pcmFloat")
                    }

                    MediaCodec.INFO_TRY_AGAIN_LATER -> Unit

                    else -> {
                        if (outputIndex < 0) continue

                        if (bufferInfo.size > 0) {
                            val buffer = codec.getOutputBuffer(outputIndex)!!
                            buffer.position(bufferInfo.offset)
                            buffer.limit(bufferInfo.offset + bufferInfo.size)

                            val mono = toMonoFloat(buffer, channels, pcmFloat)
                            val at16k = resampler?.process(mono) ?: mono
                            var offset = 0
                            while (offset < at16k.size) {
                                val take = min(CHUNK, at16k.size - offset)
                                val slice = at16k.copyOfRange(offset, offset + take)
                                val enhanced = enhancer.process(slice)
                                if (enhanced.isNotEmpty()) {
                                    writer.write(enhanced)
                                    writtenSamples += enhanced.size
                                }
                                offset += take
                            }

                            if (totalDurationUs > 0) {
                                onProgress(
                                    (bufferInfo.presentationTimeUs.toFloat() / totalDurationUs)
                                        .coerceIn(0f, 1f)
                                )
                            }
                        }

                        codec.releaseOutputBuffer(outputIndex, false)
                        if (bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                            outputDone = true
                        }
                    }
                }
            }

            // Drain the analysis window so the final ~30 ms is not truncated.
            val tail = enhancer.flush()
            if (tail.isNotEmpty()) {
                writer.write(tail)
                writtenSamples += tail.size
            }
        }

        onProgress(1f)
        return Result(
            output = output,
            durationSeconds = writtenSamples.toFloat() / Stft.SAMPLE_RATE,
            elapsedSeconds = (System.nanoTime() - startedAt) / 1e9f,
            neuralApplied = enhancer.neuralAvailable
        )
    }

    /**
     * Flattens a decoded buffer to mono floats.
     *
     * Averaging the channels rather than taking the left one: a phone recording often has one
     * microphone noticeably closer to the source, and picking a channel at random throws away
     * half the signal-to-noise ratio the model is about to work with.
     */
    private fun toMonoFloat(
        buffer: java.nio.ByteBuffer,
        channels: Int,
        pcmFloat: Boolean
    ): FloatArray {
        buffer.order(ByteOrder.nativeOrder())
        return if (pcmFloat) {
            val floats = buffer.asFloatBuffer()
            val frames = floats.remaining() / channels
            FloatArray(frames) { frame ->
                var sum = 0f
                for (c in 0 until channels) sum += floats.get(frame * channels + c)
                sum / channels
            }
        } else {
            val shorts = buffer.asShortBuffer()
            val frames = shorts.remaining() / channels
            FloatArray(frames) { frame ->
                var sum = 0f
                for (c in 0 until channels) sum += shorts.get(frame * channels + c) / 32768f
                sum / channels
            }
        }
    }
}
