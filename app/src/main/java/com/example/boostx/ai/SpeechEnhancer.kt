package com.example.boostx.ai

import java.io.Closeable

/**
 * The full chain: framing → STFT → GTCRN → inverse STFT → weighted overlap-add → voicing.
 *
 * Callers hand it mono 16 kHz float samples in whatever block size is convenient — an
 * `AudioRecord` read, a chunk of a file — and get the same number of samples back, delayed by
 * [latencySamples]. Everything that does not divide evenly into a hop is carried to the next
 * call, so no sample is ever dropped or duplicated at a block boundary.
 *
 * Not thread-safe: one instance belongs to one stream on one thread.
 */
internal class SpeechEnhancer private constructor(
    private val session: GtcrnSession?,
    private val stft: Stft,
    val voicing: SpeechVoicing
) : Closeable {

    companion object {
        /**
         * Builds an enhancer around a loaded model.
         *
         * @param session `null` runs the chain with the neural stage bypassed — the analysis,
         *   overlap-add and voicing still happen, so the app degrades to a plain speech
         *   voicer rather than failing outright when the model or its runtime is unavailable.
         */
        fun create(session: GtcrnSession?): SpeechEnhancer {
            val stft = Stft()
            session?.let {
                require(it.specSize == stft.specSize) {
                    "model expects ${it.specSize / 2} bins, STFT produces ${stft.bins}"
                }
            }
            return SpeechEnhancer(session, stft, SpeechVoicing(Stft.SAMPLE_RATE))
        }
    }

    private val nFft = stft.nFft
    private val hop = stft.hop

    /**
     * Algorithmic delay in samples: one analysis window minus one hop. At 16 kHz that is
     * 256 samples — 16 ms, low enough that live monitoring still feels attached to the room.
     */
    val latencySamples: Int = nFft - hop

    /** True when the neural stage is actually loaded and running. */
    val neuralAvailable: Boolean = session != null

    private val analysis = FloatArray(nFft)
    private val overlap = FloatArray(nFft)
    private val specIn = FloatArray(stft.specSize)
    private val specOut = FloatArray(stft.specSize)
    private val frame = FloatArray(nFft)

    private val carry = FloatArray(hop)
    private var carryLen = 0

    fun reset() {
        session?.reset()
        voicing.reset()
        analysis.fill(0f)
        overlap.fill(0f)
        carry.fill(0f)
        carryLen = 0
    }

    /** How many samples [processInto] would emit for [count] new input samples. */
    fun outputSizeFor(count: Int): Int = ((carryLen + count) / hop) * hop

    /**
     * Enhances [count] samples from [input] into [output] at [outputOffset].
     *
     * @return the number of samples written — always a whole number of hops, and always
     *   [outputSizeFor] as measured before the call.
     */
    fun processInto(
        input: FloatArray,
        count: Int,
        output: FloatArray,
        outputOffset: Int = 0
    ): Int {
        var read = 0
        var written = 0

        while (true) {
            val needed = hop - carryLen
            if (count - read < needed) break
            System.arraycopy(input, read, carry, carryLen, needed)
            read += needed
            carryLen = hop

            processHop(output, outputOffset + written)
            written += hop
            carryLen = 0
        }

        val leftover = count - read
        if (leftover > 0) {
            System.arraycopy(input, read, carry, carryLen, leftover)
            carryLen += leftover
        }
        return written
    }

    /** Allocating convenience wrapper around [processInto]. */
    fun process(input: FloatArray, count: Int = input.size): FloatArray {
        val output = FloatArray(outputSizeFor(count))
        processInto(input, count, output)
        return output
    }

    /**
     * Drains the tail: pads the partial hop with silence and pushes one more empty hop through
     * so the last real window finishes overlap-adding. Call once at the end of a file.
     */
    fun flush(): FloatArray {
        val padding = FloatArray(hop - carryLen + hop)
        return process(padding)
    }

    private fun processHop(output: FloatArray, outputOffset: Int) {
        // Slide the analysis window: drop the oldest hop, append the newest.
        System.arraycopy(analysis, hop, analysis, 0, nFft - hop)
        System.arraycopy(carry, 0, analysis, nFft - hop, hop)

        stft.analyze(analysis, 0, specIn)

        if (session != null) {
            session.processFrame(specIn, specOut)
        } else {
            System.arraycopy(specIn, 0, specOut, 0, specIn.size)
        }

        stft.synthesize(specOut, frame)

        for (i in 0 until nFft) overlap[i] += frame[i]

        System.arraycopy(overlap, 0, output, outputOffset, hop)
        voicing.process(output, outputOffset, hop)

        // Shift the accumulator down by a hop and clear the space that opened at the top.
        System.arraycopy(overlap, hop, overlap, 0, nFft - hop)
        java.util.Arrays.fill(overlap, nFft - hop, nFft, 0f)
    }

    override fun close() {
        session?.close()
    }
}
