package com.example.boostx.ai

import android.content.Context
import android.util.Log
import kotlin.math.roundToInt
import kotlin.random.Random

/**
 * Owns the model bytes, decides which processor runs them, and hands out enhancers.
 *
 * The `.onnx` file is read from assets exactly once per process and cached: it is half a
 * megabyte, and both the recorder and the file cleaner want their own independent session
 * (each carries its own recurrent state) but neither should re-read the asset to get one.
 *
 * Everything that can fail here is *expected* to fail on some device, and none of it is worth
 * a crash:
 *
 *  - the native runtime is missing for the ABI (see `abiFilters` in the build script);
 *  - the requested execution provider refuses the graph;
 *  - the asset is absent because someone built a variant without it.
 *
 * In each case [available] stays false and [newEnhancer] still returns a working chain with
 * the neural stage bypassed. The user loses denoising and keeps voicing, which is a degraded
 * feature rather than a broken app.
 */
internal object NeuralEngine {

    private const val TAG = "BoostX/NeuralEngine"
    const val MODEL_ASSET = "gtcrn_simple.onnx"

    private const val PREFS = "BoostXPrefs"
    private const val KEY_ACCELERATOR = "neural_accelerator"
    private const val KEY_BENCHMARK = "neural_benchmark_us"

    /** Frames discarded before timing, so lazy kernel init is not charged to the result. */
    private const val WARMUP_FRAMES = 24

    /** ~3.2 s of audio. Long enough to average out scheduler noise, short enough to not stall. */
    private const val BENCHMARK_FRAMES = 200

    /** One hop is 16 ms of audio; anything slower than this cannot keep up in real time. */
    const val FRAME_BUDGET_US = 1_000_000L * Stft.HOP / Stft.SAMPLE_RATE

    private var modelBytes: ByteArray? = null
    private var loadAttempted = false

    /** Non-null once a load has failed — surfaced in the UI so the failure is not silent. */
    @Volatile
    var lastError: String? = null
        private set

    /** True when the model loaded and a real session was constructed at least once. */
    @Volatile
    var available: Boolean = false
        private set

    /** The provider currently in use, once one has been chosen. */
    @Volatile
    var activeAccelerator: Accelerator? = null
        private set

    /** Microseconds per frame measured for each provider that could be built, if benchmarked. */
    @Volatile
    var benchmark: Map<Accelerator, Long> = emptyMap()
        private set

    @Synchronized
    private fun bytes(context: Context): ByteArray? {
        if (loadAttempted) return modelBytes
        loadAttempted = true
        return try {
            context.applicationContext.assets.open(MODEL_ASSET).use { it.readBytes() }
                .also { modelBytes = it }
        } catch (e: Exception) {
            Log.w(TAG, "model asset '$MODEL_ASSET' unavailable", e)
            lastError = e.message ?: e.javaClass.simpleName
            null
        }
    }

    /**
     * Returns the provider to run on, benchmarking the candidates the first time and
     * remembering the winner.
     *
     * Blocking and slow — a few seconds — so it belongs on a background thread. Callers that
     * cannot wait get whatever was stored previously, or [Accelerator.CPU].
     *
     * The result is cached in preferences rather than re-measured per launch. It can be
     * cleared with [forgetAcceleratorChoice] after a system update, when a vendor driver may
     * have changed underneath the app.
     */
    fun chooseAccelerator(context: Context): Accelerator {
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        Accelerator.fromKey(prefs.getString(KEY_ACCELERATOR, null))?.let {
            activeAccelerator = it
            restoreBenchmark(prefs)
            return it
        }

        val model = bytes(context) ?: return Accelerator.CPU
        val results = LinkedHashMap<Accelerator, Long>()

        for (candidate in Accelerator.CANDIDATES) {
            val micros = timeProvider(model, candidate)
            if (micros != null) {
                results[candidate] = micros
                Log.i(TAG, "$candidate: ${micros} us/frame (budget $FRAME_BUDGET_US us)")
            } else {
                Log.i(TAG, "$candidate: unavailable on this device")
            }
        }

        val winner = results.minByOrNull { it.value }?.key ?: Accelerator.CPU
        benchmark = results
        activeAccelerator = winner

        prefs.edit()
            .putString(KEY_ACCELERATOR, winner.key)
            .putString(KEY_BENCHMARK, results.entries.joinToString(",") { "${it.key.key}=${it.value}" })
            .apply()

        return winner
    }

    /** Drops the remembered choice so the next [chooseAccelerator] measures again. */
    fun forgetAcceleratorChoice(context: Context) {
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .remove(KEY_ACCELERATOR)
            .remove(KEY_BENCHMARK)
            .apply()
        activeAccelerator = null
        benchmark = emptyMap()
    }

    private fun restoreBenchmark(prefs: android.content.SharedPreferences) {
        val stored = prefs.getString(KEY_BENCHMARK, null) ?: return
        benchmark = stored.split(',').mapNotNull { entry ->
            val (key, value) = entry.split('=').takeIf { it.size == 2 } ?: return@mapNotNull null
            val accelerator = Accelerator.fromKey(key) ?: return@mapNotNull null
            val micros = value.toLongOrNull() ?: return@mapNotNull null
            accelerator to micros
        }.toMap()
    }

    /**
     * Median microseconds per frame for [accelerator], or null if it cannot run the graph.
     *
     * Median rather than mean deliberately: on a phone a handful of frames will land on a
     * scheduler hiccup or a core migration, and a mean lets those decide which provider wins.
     */
    private fun timeProvider(model: ByteArray, accelerator: Accelerator): Long? {
        val session = try {
            GtcrnSession.create(model, accelerator)
        } catch (e: Throwable) {
            Log.d(TAG, "cannot place graph on $accelerator", e)
            return null
        }

        return try {
            val random = Random(20240101)
            val input = FloatArray(session.specSize) { random.nextFloat() * 0.2f - 0.1f }
            val output = FloatArray(session.specSize)

            repeat(WARMUP_FRAMES) { session.processFrame(input, output) }

            val samples = LongArray(BENCHMARK_FRAMES)
            for (i in 0 until BENCHMARK_FRAMES) {
                val start = System.nanoTime()
                session.processFrame(input, output)
                samples[i] = System.nanoTime() - start
            }
            samples.sort()
            (samples[BENCHMARK_FRAMES / 2] / 1000.0).roundToInt().toLong()
        } catch (e: Throwable) {
            Log.d(TAG, "$accelerator failed mid-benchmark", e)
            null
        } finally {
            session.close()
        }
    }

    /**
     * Builds a fresh enhancer with its own inference session and recurrent state.
     *
     * Callers must [SpeechEnhancer.close] it; sessions hold native memory that the garbage
     * collector knows nothing about.
     *
     * @param accelerator provider to use, or null to take the remembered/benchmarked choice.
     *   Passing null from a thread that cannot block is safe — it only measures once.
     */
    fun newEnhancer(context: Context, accelerator: Accelerator? = null): SpeechEnhancer {
        val model = bytes(context)
        val requested = accelerator ?: chooseAccelerator(context)

        var session = tryCreate(model, requested)
        if (session == null && requested != Accelerator.CPU) {
            // A provider that benchmarked fine can still refuse later — a vendor driver
            // updated underneath us, or the NPU is held by another app. CPU always works.
            Log.w(TAG, "$requested unavailable now, falling back to CPU")
            session = tryCreate(model, Accelerator.CPU)
        }

        if (session != null) {
            available = true
            activeAccelerator = session.accelerator
            lastError = null
        }
        return SpeechEnhancer.create(session)
    }

    private fun tryCreate(model: ByteArray?, accelerator: Accelerator): GtcrnSession? = try {
        model?.let { GtcrnSession.create(it, accelerator) }
    } catch (e: Throwable) {
        // Throwable, not Exception: a missing native library arrives as
        // UnsatisfiedLinkError / NoClassDefFoundError, both of which are Errors.
        Log.w(TAG, "inference runtime unavailable on $accelerator", e)
        lastError = e.message ?: e.javaClass.simpleName
        null
    }
}
