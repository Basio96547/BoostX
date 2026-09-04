package com.example.boostx.ai

/**
 * Which execution provider ONNX Runtime should place the graph on.
 *
 * There is a strong intuition that an NPU must beat a CPU, and for this particular model it is
 * often wrong — which is exactly why [NeuralEngine.chooseAccelerator] measures instead of
 * assuming. Three properties of the workload fight hardware offload:
 *
 *  - **The model is tiny.** 23.7 K parameters and ~33 MMAC/s is well under a millisecond of
 *    arithmetic on one big core. Fixed dispatch overhead per inference is on the same order,
 *    so it is not amortised by anything.
 *  - **It is invoked 62.5 times a second**, once per 16 ms hop, and never in a batch. Every
 *    one of those is a separate submission.
 *  - **It is recurrent.** Three cache tensors go in and come back out on every single frame,
 *    so each inference drags ~72 KB across the host/accelerator boundary in both directions —
 *    the access pattern accelerators are worst at.
 *
 * On top of that, a delegate that cannot place every operator partitions the graph and runs
 * the remainder on CPU, paying a transfer at each seam. So the honest answer for any given
 * phone is whichever one actually wins on that phone, and the app finds out by timing them.
 */
internal enum class Accelerator(val key: String) {

    /** Plain CPU kernels. Always available; the fallback when everything else fails. */
    CPU("cpu"),

    /**
     * XNNPACK — still the CPU, but with hand-tuned NEON kernels for exactly the convolution
     * and GEMM shapes this model is built from. Usually the quiet winner on small graphs
     * because it adds no dispatch boundary at all.
     */
    XNNPACK("xnnpack"),

    /**
     * NNAPI — the platform's own route to the Hexagon NPU.
     *
     * Deprecated by Google as of Android 15 in favour of vendor SDKs, and on Snapdragon it is
     * strictly the longer way round to the same silicon that [QNN] reaches directly. It stays
     * in the list because it is occasionally the only one of the two that will accept the
     * graph, and losing the NPU entirely would be worse than reaching it through a deprecated
     * shim. Where it is unavailable, session creation throws and the caller falls back.
     */
    NNAPI("nnapi"),

    /**
     * QNN — Qualcomm AI Engine Direct, straight onto the Hexagon tensor processor.
     *
     * **Not reachable in the shipped build**, and deliberately so. It needs the
     * `onnxruntime-android-qnn` artifact, whose Qualcomm libraries decompress to roughly
     * 200 MB and took a measured build from 33 MB to 209 MB — for a model with 23.7 thousand
     * parameters. The build script records the full accounting.
     *
     * It stays in the list because the swap is one line in the version catalog, the benchmark
     * will then measure it honestly against the others, and someone will eventually want to
     * know the answer. Until then session creation simply throws and the candidate is skipped,
     * once, before the choice is cached.
     *
     * Applied reflectively: `addQnn` is absent from runtime builds compiled without the
     * provider, and a hard reference would turn "this provider is unavailable" — a case the
     * caller already handles — into a link error at startup.
     */
    QNN("qnn");

    companion object {
        fun fromKey(key: String?): Accelerator? = entries.firstOrNull { it.key == key }

        /** Everything worth measuring, in the order the benchmark tries them. */
        val CANDIDATES = listOf(XNNPACK, QNN, NNAPI, CPU)
    }
}
