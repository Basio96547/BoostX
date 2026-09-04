package com.example.boostx.ai

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.net.Uri
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.graphics.toColorInt
import com.example.boostx.Format
import com.example.boostx.R
import com.google.android.material.button.MaterialButton
import com.google.android.material.materialswitch.MaterialSwitch
import java.io.File
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Everything behind the neural card, kept out of `MainActivity` — which is already 700 lines
 * of playback controls and has no business also owning a benchmark scheduler, a file picker
 * and a service poller.
 *
 * Attach it from `onCreate` (the file picker registers an activity result, which must happen
 * before the activity is STARTED) and forward `onResume` / `onPause` / `onDestroy`.
 */
internal class NeuralPanel(private val activity: AppCompatActivity) {

    private companion object {
        const val ACTIVE = "#CCFF00"
        const val ACTIVE_TRACK = "#666600"
        const val STATUS_POLL_MS = 500L
    }

    private lateinit var statusText: TextView
    private lateinit var monitorSwitch: MaterialSwitch
    private lateinit var monitorLabel: TextView
    private lateinit var fileButton: MaterialButton
    private lateinit var remeasureButton: MaterialButton
    private lateinit var fileStatus: TextView

    private lateinit var picker: ActivityResultLauncher<Array<String>>

    private val handler = Handler(Looper.getMainLooper())

    /** One background thread: the benchmark and file cleanup must never overlap or race. */
    private val worker = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "BoostX-NeuralWorker").apply { isDaemon = true }
    }

    private val busy = AtomicBoolean(false)

    /** Suppresses the service call while the poller is writing the switch's own state back. */
    private var syncingSwitch = false

    private val statusPoller = object : Runnable {
        override fun run() {
            refreshMonitorState()
            handler.postDelayed(this, STATUS_POLL_MS)
        }
    }

    fun attach() {
        statusText = activity.findViewById(R.id.neuralStatusText)
        monitorSwitch = activity.findViewById(R.id.neuralMonitorSwitch)
        monitorLabel = activity.findViewById(R.id.neuralMonitorText)
        fileButton = activity.findViewById(R.id.neuralFileButton)
        remeasureButton = activity.findViewById(R.id.neuralRemeasureButton)
        fileStatus = activity.findViewById(R.id.neuralFileStatus)

        picker = activity.registerForActivityResult(
            ActivityResultContracts.OpenDocument()
        ) { uri -> uri?.let { enhanceFile(it) } }

        monitorSwitch.setOnCheckedChangeListener { _, isChecked ->
            if (syncingSwitch) return@setOnCheckedChangeListener
            if (isChecked) startMonitor() else LiveEnhanceService.stop(activity)
        }

        fileButton.setOnClickListener {
            if (busy.get()) return@setOnClickListener
            // Video too: the audio track of a downloaded clip is the most useful thing here,
            // and MediaExtractor pulls it out of an mp4 exactly the same way.
            picker.launch(arrayOf("audio/*", "video/*"))
        }

        remeasureButton.setOnClickListener {
            NeuralEngine.forgetAcceleratorChoice(activity)
            runBenchmark()
        }

        runBenchmark()
    }

    fun onResume() {
        refreshMonitorState()
        handler.post(statusPoller)
    }

    fun onPause() {
        handler.removeCallbacks(statusPoller)
    }

    fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        worker.shutdownNow()
    }

    // ── Accelerator selection ────────────────────────────────────────────────

    /**
     * Measures the execution providers once and reports the winner.
     *
     * Runs off the main thread and takes a couple of seconds: it builds a real session per
     * candidate and pushes a few hundred frames through each. The result is cached in
     * preferences, so this is a first-launch cost, not a per-launch one.
     */
    private fun runBenchmark() {
        statusText.text = activity.getString(R.string.neural_measuring)
        worker.execute {
            val chosen = NeuralEngine.chooseAccelerator(activity)
            // Building one real enhancer confirms the choice actually works end to end,
            // rather than reporting "ready" on the strength of a benchmark alone.
            NeuralEngine.newEnhancer(activity, chosen).close()
            handler.post { showEngineStatus() }
        }
    }

    private fun showEngineStatus() {
        if (!NeuralEngine.available) {
            statusText.text = activity.getString(R.string.neural_engine_unavailable)
            statusText.setTextColor(Color.GRAY)
            monitorSwitch.isEnabled = false
            fileButton.isEnabled = false
            return
        }

        monitorSwitch.isEnabled = true
        fileButton.isEnabled = true
        statusText.setTextColor(ACTIVE.toColorInt())

        val accelerator = NeuralEngine.activeAccelerator ?: Accelerator.CPU
        val micros = NeuralEngine.benchmark[accelerator] ?: 0L
        val detail = activity.getString(
            R.string.neural_benchmark_format,
            accelerator.name,
            micros,
            NeuralEngine.FRAME_BUDGET_US
        )
        statusText.text = activity.getString(R.string.neural_engine_ready, Format.ltr(detail))
    }

    // ── Live monitoring ──────────────────────────────────────────────────────

    private fun startMonitor() {
        if (ContextCompat.checkSelfPermission(activity, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            toast(R.string.neural_needs_permission)
            setSwitchSilently(false)
            return
        }
        LiveEnhanceService.start(activity)
        // The service publishes its verdict asynchronously; the poller picks it up.
    }

    /**
     * Mirrors the service's real state back into the card.
     *
     * The switch is not the source of truth — the service is. It refuses to start without
     * headphones and stops itself if they are unplugged mid-session, and a switch left sitting
     * in the "on" position after that would be a lie.
     */
    private fun refreshMonitorState() {
        val running = LiveEnhanceService.isRunning
        if (monitorSwitch.isChecked != running) setSwitchSilently(running)
        paintSwitch(running)

        when (LiveEnhanceService.status) {
            LiveEnhanceService.Status.NEEDS_HEADPHONES -> {
                monitorLabel.text = activity.getString(R.string.neural_monitor_label)
                showTransientStatus(R.string.neural_needs_headphones)
            }

            LiveEnhanceService.Status.NEEDS_PERMISSION ->
                showTransientStatus(R.string.neural_needs_permission)

            LiveEnhanceService.Status.FAILED ->
                showTransientStatus(R.string.neural_failed)

            LiveEnhanceService.Status.RUNNING -> {
                val micros = LiveEnhanceService.frameMicros
                if (micros > 0) {
                    statusText.setTextColor(ACTIVE.toColorInt())
                    statusText.text = activity.getString(
                        R.string.neural_engine_ready,
                        Format.ltr(
                            activity.getString(
                                R.string.neural_benchmark_format,
                                (NeuralEngine.activeAccelerator ?: Accelerator.CPU).name,
                                micros,
                                NeuralEngine.FRAME_BUDGET_US
                            )
                        )
                    )
                }
            }

            LiveEnhanceService.Status.IDLE -> Unit
        }
    }

    private fun showTransientStatus(resId: Int) {
        statusText.setTextColor(Color.GRAY)
        statusText.text = activity.getString(resId)
    }

    private fun setSwitchSilently(checked: Boolean) {
        syncingSwitch = true
        monitorSwitch.isChecked = checked
        syncingSwitch = false
    }

    private fun paintSwitch(on: Boolean) {
        val thumb = if (on) ACTIVE.toColorInt() else Color.GRAY
        val track = if (on) ACTIVE_TRACK.toColorInt() else Color.DKGRAY
        monitorSwitch.thumbTintList = ColorStateList.valueOf(thumb)
        monitorSwitch.trackTintList = ColorStateList.valueOf(track)
        monitorLabel.setTextColor(if (on) Color.WHITE else Color.GRAY)
    }

    // ── File cleanup ─────────────────────────────────────────────────────────

    private fun enhanceFile(input: Uri) {
        if (!busy.compareAndSet(false, true)) return

        fileButton.isEnabled = false
        fileStatus.visibility = View.VISIBLE
        fileStatus.text = activity.getString(R.string.neural_file_progress, 0)

        worker.execute {
            val output = File(
                activity.getExternalFilesDir(Environment.DIRECTORY_MUSIC),
                "boostx-clean-${System.currentTimeMillis()}.wav"
            )
            try {
                var lastReported = -1
                val result = FileEnhancer.enhance(activity, input, output) { fraction ->
                    val percent = (fraction * 100).toInt()
                    // Only touch the UI when the number actually changes — the decoder calls
                    // back per packet, which is far more often than a person can read.
                    if (percent != lastReported) {
                        lastReported = percent
                        handler.post {
                            fileStatus.text =
                                activity.getString(R.string.neural_file_progress, percent)
                        }
                    }
                }
                val speedUp = if (result.elapsedSeconds > 0f) {
                    result.durationSeconds / result.elapsedSeconds
                } else {
                    0f
                }
                handler.post { onFileDone(result, speedUp) }
            } catch (e: Throwable) {
                output.delete()
                handler.post {
                    fileStatus.text = activity.getString(R.string.neural_file_failed)
                    fileStatus.setTextColor(Color.GRAY)
                }
            } finally {
                busy.set(false)
                handler.post { fileButton.isEnabled = true }
            }
        }
    }

    private fun onFileDone(result: FileEnhancer.Result, speedUp: Float) {
        fileStatus.setTextColor(ACTIVE.toColorInt())
        fileStatus.text = activity.getString(
            R.string.neural_file_done,
            // Locale.US for the same reason Format pins it: the UI locale renders digits
            // Arabic-Indic, and these sit in a line beside Western ones.
            Format.ltr(String.format(Locale.US, "%.1f", result.durationSeconds)),
            Format.ltr(String.format(Locale.US, "%.0f", speedUp))
        )
        Toast.makeText(activity, result.output.name, Toast.LENGTH_LONG).show()
    }

    private fun toast(resId: Int) {
        Toast.makeText(activity, activity.getString(resId), Toast.LENGTH_SHORT).show()
    }
}
