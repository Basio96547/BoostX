package com.example.boostx.ai

import java.io.Closeable
import java.io.File
import java.io.RandomAccessFile

/**
 * Streaming 16-bit PCM WAV writer.
 *
 * WAV stores two byte counts in its header that cannot be known until the audio has been
 * written, so the header goes down with zeroes in those two fields and is patched on [close] —
 * which is why this takes a [File] and a [RandomAccessFile] rather than an arbitrary stream.
 *
 * Chosen over re-encoding to AAC or Opus deliberately: the point of the file path is to hand
 * back the model's output, and putting a lossy codec after a denoiser adds artefacts on top of
 * the ones it just removed. A minute of 16 kHz mono WAV is under 2 MB.
 */
internal class WavWriter(
    private val file: File,
    private val sampleRate: Int = Stft.SAMPLE_RATE,
    private val channels: Int = 1
) : Closeable {

    private companion object {
        const val HEADER_BYTES = 44
        const val BITS_PER_SAMPLE = 16
        const val FORMAT_PCM: Short = 1
    }

    private val out = RandomAccessFile(file, "rw")
    private var dataBytes = 0L
    private val scratch = ByteArray(8192)

    init {
        out.setLength(0)
        out.write(ByteArray(HEADER_BYTES))
    }

    /**
     * Appends [count] float samples in [-1, 1].
     *
     * Values outside that range are clamped rather than allowed to wrap: an overflow that
     * wraps turns a loud peak into full-scale noise of the opposite sign, which is far more
     * audible than the clipping it replaces. The voicing limiter should already have made this
     * unreachable — this is the backstop, not the strategy.
     */
    fun write(samples: FloatArray, count: Int = samples.size) {
        var index = 0
        while (index < count) {
            val chunk = minOf(scratch.size / 2, count - index)
            for (i in 0 until chunk) {
                val clamped = samples[index + i].coerceIn(-1f, 1f)
                // Round half away from zero, not the JVM's half-up: half-up is asymmetric
                // about zero (+0.5 → 1, −0.5 → 0), which biases the whole file by half an LSB
                // and shows up as DC on quiet material.
                val scaled = clamped * 32767f
                val value = (if (scaled >= 0f) scaled + 0.5f else scaled - 0.5f)
                    .toInt()
                    .coerceIn(-32767, 32767)
                scratch[2 * i] = (value and 0xFF).toByte()
                scratch[2 * i + 1] = ((value shr 8) and 0xFF).toByte()
            }
            out.write(scratch, 0, chunk * 2)
            dataBytes += chunk * 2
            index += chunk
        }
    }

    override fun close() {
        out.seek(0)
        out.write(buildHeader())
        out.close()
    }

    private fun buildHeader(): ByteArray {
        val byteRate = sampleRate * channels * BITS_PER_SAMPLE / 8
        val blockAlign = channels * BITS_PER_SAMPLE / 8
        val header = ByteArray(HEADER_BYTES)
        var offset = 0

        fun ascii(text: String) {
            for (c in text) header[offset++] = c.code.toByte()
        }

        fun int32(value: Long) {
            header[offset++] = (value and 0xFF).toByte()
            header[offset++] = ((value shr 8) and 0xFF).toByte()
            header[offset++] = ((value shr 16) and 0xFF).toByte()
            header[offset++] = ((value shr 24) and 0xFF).toByte()
        }

        fun int16(value: Int) {
            header[offset++] = (value and 0xFF).toByte()
            header[offset++] = ((value shr 8) and 0xFF).toByte()
        }

        ascii("RIFF")
        int32(36 + dataBytes)
        ascii("WAVE")
        ascii("fmt ")
        int32(16)
        int16(FORMAT_PCM.toInt())
        int16(channels)
        int32(sampleRate.toLong())
        int32(byteRate.toLong())
        int16(blockAlign)
        int16(BITS_PER_SAMPLE)
        ascii("data")
        int32(dataBytes)

        return header
    }
}
