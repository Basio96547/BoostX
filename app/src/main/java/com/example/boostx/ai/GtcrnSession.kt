package com.example.boostx.ai

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import java.io.Closeable
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer

/**
 * One streaming inference session over GTCRN — "Grouped Temporal Convolutional Recurrent
 * Network", an ultra-lightweight speech enhancement model (MIT licence, 23.7 K parameters,
 * ~33 MMAC/s). Small enough that a single phone core runs it at roughly 5 % load, which is
 * the whole reason it was chosen over DeepFilterNet or a Demucs variant.
 *
 * The model is *stateful by contract*. It consumes exactly one STFT frame per call and, along
 * with the enhanced frame, hands back three updated recurrent caches that must be fed into the
 * next call. Skipping that feedback does not merely lose quality — the convolutional and GRU
 * state resets every frame and the output becomes unusable. [reset] exists so a new stream
 * starts from silence rather than inheriting the tail of the previous one.
 *
 * Tensor layout: shapes are row-major, so `mix` at `[1, 257, 1, 2]` is simply 257 interleaved
 * `[re, im]` pairs — the same layout [Stft] produces, deliberately.
 */
internal class GtcrnSession private constructor(
    private val env: OrtEnvironment,
    private val session: OrtSession,
    /** Which execution provider this session was actually placed on. */
    val accelerator: Accelerator
) : Closeable {

    companion object {
        const val INPUT_MIX = "mix"
        const val INPUT_CONV = "conv_cache"
        const val INPUT_TRA = "tra_cache"
        const val INPUT_INTER = "inter_cache"

        private val MIX_SHAPE = longArrayOf(1, 257, 1, 2)
        private val CONV_SHAPE = longArrayOf(2, 1, 16, 16, 33)
        private val TRA_SHAPE = longArrayOf(2, 3, 1, 1, 16)
        private val INTER_SHAPE = longArrayOf(2, 1, 33, 16)

        private fun elementCount(shape: LongArray): Int =
            shape.fold(1L) { acc, d -> acc * d }.toInt()

        /**
         * Builds a session from the raw `.onnx` bytes, placed on [accelerator].
         *
         * Inference is pinned to a single thread on purpose. The per-frame tensors are tiny,
         * so a thread pool spends more time in handoff than in arithmetic, and on a phone the
         * extra cores cost battery and invite the thermal throttling that
         * `HardwareProfile.thermalScale` already has to fight.
         *
         * @throws ai.onnxruntime.OrtException if the model is malformed, the requested
         *   provider refuses the graph, or the runtime's native library is missing for this
         *   ABI. Callers are expected to fall back rather than propagate.
         */
        fun create(modelBytes: ByteArray, accelerator: Accelerator = Accelerator.CPU): GtcrnSession {
            val env = OrtEnvironment.getEnvironment()
            val options = OrtSession.SessionOptions().apply {
                setIntraOpNumThreads(1)
                setInterOpNumThreads(1)
                setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
                when (accelerator) {
                    Accelerator.CPU -> Unit
                    Accelerator.XNNPACK -> addXnnpack(mapOf("intra_op_num_threads" to "1"))
                    Accelerator.NNAPI -> addNnapi()
                    Accelerator.QNN -> addQnnHtp()
                }
            }
            val session = env.createSession(modelBytes, options)
            return GtcrnSession(env, session, accelerator)
        }

        /**
         * Adds the QNN execution provider with the HTP (Hexagon tensor) backend.
         *
         * Reflective on purpose. `addQnn` exists only in runtime builds that were compiled
         * with the provider, and a direct call would fail to resolve at class-load time on
         * any other build — turning a condition the caller already handles gracefully
         * ("this provider is unavailable, try the next one") into a startup crash. Every
         * failure mode here surfaces as an exception from `create`, which is what the
         * benchmark and the fallback path both expect.
         */
        private fun OrtSession.SessionOptions.addQnnHtp() {
            val method = OrtSession.SessionOptions::class.java
                .getMethod("addQnn", Map::class.java)
            method.invoke(this, mapOf("backend_path" to "libQnnHtp.so"))
        }

        private fun directBuffer(count: Int): FloatBuffer =
            ByteBuffer.allocateDirect(count * Float.SIZE_BYTES)
                .order(ByteOrder.nativeOrder())
                .asFloatBuffer()
    }

    private val mixBuf = directBuffer(elementCount(MIX_SHAPE))
    private val convBuf = directBuffer(elementCount(CONV_SHAPE))
    private val traBuf = directBuffer(elementCount(TRA_SHAPE))
    private val interBuf = directBuffer(elementCount(INTER_SHAPE))

    /** Scratch for reading a cache back out before it overwrites its own input buffer. */
    private val convStage = FloatArray(elementCount(CONV_SHAPE))
    private val traStage = FloatArray(elementCount(TRA_SHAPE))
    private val interStage = FloatArray(elementCount(INTER_SHAPE))

    val specSize: Int = elementCount(MIX_SHAPE)

    init {
        val names = session.inputNames
        val expected = setOf(INPUT_MIX, INPUT_CONV, INPUT_TRA, INPUT_INTER)
        require(names.containsAll(expected)) {
            "model input names are $names, expected $expected — wrong .onnx in assets?"
        }
        require(session.numOutputs == 4L) {
            "model exposes ${session.numOutputs} outputs, expected 4 (enh + three caches)"
        }
        reset()
    }

    /** Clears the recurrent state. Call before every new stream or file. */
    fun reset() {
        zero(convBuf)
        zero(traBuf)
        zero(interBuf)
    }

    private fun zero(buffer: FloatBuffer) {
        buffer.rewind()
        while (buffer.hasRemaining()) buffer.put(0f)
        buffer.rewind()
    }

    /**
     * Enhances one spectral frame.
     *
     * @param spec 514 interleaved `[re, im]` floats from [Stft.analyze].
     * @param out receives the enhanced frame in the same layout; may alias [spec].
     */
    fun processFrame(spec: FloatArray, out: FloatArray) {
        require(spec.size >= specSize && out.size >= specSize) {
            "frame buffers must hold $specSize floats"
        }

        mixBuf.rewind()
        mixBuf.put(spec, 0, specSize)
        mixBuf.rewind()
        convBuf.rewind()
        traBuf.rewind()
        interBuf.rewind()

        val mixTensor = OnnxTensor.createTensor(env, mixBuf, MIX_SHAPE)
        val convTensor = OnnxTensor.createTensor(env, convBuf, CONV_SHAPE)
        val traTensor = OnnxTensor.createTensor(env, traBuf, TRA_SHAPE)
        val interTensor = OnnxTensor.createTensor(env, interBuf, INTER_SHAPE)

        try {
            val inputs = mapOf(
                INPUT_MIX to mixTensor,
                INPUT_CONV to convTensor,
                INPUT_TRA to traTensor,
                INPUT_INTER to interTensor
            )
            session.run(inputs).use { result ->
                // Stage the caches before writing them back: they are about to overwrite the
                // very buffers the (still open) input tensors are wrapping.
                (result[0] as OnnxTensor).floatBuffer.get(out, 0, specSize)
                (result[1] as OnnxTensor).floatBuffer.get(convStage)
                (result[2] as OnnxTensor).floatBuffer.get(traStage)
                (result[3] as OnnxTensor).floatBuffer.get(interStage)
            }
        } finally {
            mixTensor.close()
            convTensor.close()
            traTensor.close()
            interTensor.close()
        }

        convBuf.rewind(); convBuf.put(convStage); convBuf.rewind()
        traBuf.rewind(); traBuf.put(traStage); traBuf.rewind()
        interBuf.rewind(); interBuf.put(interStage); interBuf.rewind()
    }

    override fun close() {
        session.close()
        // OrtEnvironment is a process-wide singleton — closing it here would break any other
        // session, so it is deliberately left alone.
    }
}
