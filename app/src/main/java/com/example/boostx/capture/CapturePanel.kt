package com.example.boostx.capture

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.graphics.toColorInt
import com.example.boostx.Format
import com.example.boostx.R
import com.google.android.material.button.MaterialButton
import com.google.android.material.materialswitch.MaterialSwitch

/**
 * The system-wide capture card: setup state, the one-time shell commands, and the switch.
 *
 * Kept apart from `MainActivity` for the same reason the neural card is — the activity already
 * owns the playback controls and does not need a MediaProjection result contract and a service
 * poller bolted onto it as well.
 *
 * Attach from `onCreate` (the projection launcher registers an activity result, which must
 * happen before the activity is STARTED) and forward `onResume` / `onPause` / `onDestroy`.
 */
internal class CapturePanel(private val activity: AppCompatActivity) {

    private companion object {
        const val ACTIVE = "#CCFF00"
        const val ACTIVE_TRACK = "#666600"
        const val STATUS_POLL_MS = 1000L
    }

    private lateinit var card: View
    private lateinit var statusText: TextView
    private lateinit var switch: MaterialSwitch
    private lateinit var label: TextView
    private lateinit var setupTitle: TextView
    private lateinit var setupHint: TextView
    private lateinit var commandsScroll: View
    private lateinit var commands: TextView
    private lateinit var copyButton: MaterialButton

    private lateinit var projectionLauncher: ActivityResultLauncher<Intent>

    private val handler = Handler(Looper.getMainLooper())

    /** Suppresses the service call while the poller writes the switch's own state back. */
    private var syncing = false

    private val supported = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q

    private val poller = object : Runnable {
        override fun run() {
            refresh()
            handler.postDelayed(this, STATUS_POLL_MS)
        }
    }

    fun attach() {
        card = activity.findViewById(R.id.captureCard)

        // AudioPlaybackCapture arrived in Android 10. Below that the card is not "disabled",
        // it is absent — there is no version of this feature to offer.
        if (!supported) {
            card.visibility = View.GONE
            return
        }

        statusText = activity.findViewById(R.id.captureStatusText)
        switch = activity.findViewById(R.id.captureSwitch)
        label = activity.findViewById(R.id.captureText)
        setupTitle = activity.findViewById(R.id.captureSetupTitle)
        setupHint = activity.findViewById(R.id.captureSetupHint)
        commandsScroll = activity.findViewById(R.id.captureCommandsScroll)
        commands = activity.findViewById(R.id.captureCommands)
        copyButton = activity.findViewById(R.id.captureCopyButton)

        commands.text = Format.ltr(ShellSetup.setupCommands(activity))

        projectionLauncher = activity.registerForActivityResult(
            ActivityResultContracts.StartActivityForResult()
        ) { result ->
            val data = result.data
            if (result.resultCode == Activity.RESULT_OK && data != null) {
                SystemAudioService.start(activity, result.resultCode, data)
            } else {
                setSwitchSilently(false)
                showStatus(R.string.capture_no_projection, active = false)
            }
        }

        switch.setOnCheckedChangeListener { _, isChecked ->
            if (syncing) return@setOnCheckedChangeListener
            if (isChecked) start() else SystemAudioService.stop(activity)
        }

        copyButton.setOnClickListener {
            val clipboard =
                activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(
                ClipData.newPlainText("BoostX setup", ShellSetup.setupCommands(activity))
            )
            Toast.makeText(
                activity, activity.getString(R.string.capture_copied), Toast.LENGTH_SHORT
            ).show()
        }
    }

    fun onResume() {
        if (!supported) return
        refresh()
        handler.post(poller)
    }

    fun onPause() {
        handler.removeCallbacks(poller)
    }

    fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
    }

    private fun start() {
        // Repeated from [supported] rather than relying on it: lint tracks an inline SDK check,
        // not a boolean field that happens to hold the same answer, and every SystemAudioService
        // reference below is Android 10+ API.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return

        val setup = ShellSetup.state(activity)
        if (!setup.hasDump) {
            setSwitchSilently(false)
            showStatus(R.string.capture_needs_setup, active = false)
            return
        }
        val manager = activity.getSystemService(Context.MEDIA_PROJECTION_SERVICE)
            as MediaProjectionManager
        // Still goes through the consent intent even when the PROJECT_MEDIA app-op is allowed —
        // the op is what lets the system approve it without putting a dialog in front of the
        // user, not a way to skip the request.
        projectionLauncher.launch(manager.createScreenCaptureIntent())
    }

    /**
     * Mirrors the service's real state into the card.
     *
     * The switch is not the source of truth. The service stops itself when the projection is
     * revoked or the dump becomes unreadable, and a switch left sitting in the "on" position
     * after that would be claiming to process audio that is running untouched.
     */
    private fun refresh() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return

        val setup = ShellSetup.state(activity)
        val setupVisibility = if (setup.isComplete) View.GONE else View.VISIBLE
        setupTitle.visibility = setupVisibility
        setupHint.visibility = setupVisibility
        commandsScroll.visibility = setupVisibility
        copyButton.visibility = setupVisibility

        // DUMP alone is what gates the feature; the two app-ops only smooth it out. Gating the
        // switch on all three would refuse to start a session that would actually work.
        switch.isEnabled = setup.hasDump

        val running = SystemAudioService.isRunning
        if (switch.isChecked != running) setSwitchSilently(running)
        paint(running)

        when (SystemAudioService.status) {
            SystemAudioService.Status.RUNNING -> {
                val packages = SystemAudioService.activePackages
                statusText.setTextColor(ACTIVE.toColorInt())
                statusText.text = if (packages.isEmpty()) {
                    activity.getString(R.string.capture_running_none)
                } else {
                    activity.getString(
                        R.string.capture_running_format,
                        SystemAudioService.latencyMs,
                        packages.size
                    )
                }
            }

            SystemAudioService.Status.NEEDS_SETUP ->
                showStatus(R.string.capture_needs_setup, active = false)

            SystemAudioService.Status.NO_PROJECTION ->
                showStatus(R.string.capture_no_projection, active = false)

            SystemAudioService.Status.FAILED ->
                showStatus(R.string.capture_failed, active = false)

            SystemAudioService.Status.CAPTURE_REFUSED ->
                showStatus(R.string.capture_refused, active = false)

            SystemAudioService.Status.IDLE ->
                if (setup.isComplete) {
                    showStatus(R.string.capture_setup_done, active = true)
                } else {
                    showStatus(R.string.capture_needs_setup, active = false)
                }
        }
    }

    private fun showStatus(resId: Int, active: Boolean) {
        statusText.setTextColor(if (active) ACTIVE.toColorInt() else Color.GRAY)
        statusText.text = activity.getString(resId)
    }

    private fun setSwitchSilently(checked: Boolean) {
        syncing = true
        switch.isChecked = checked
        syncing = false
    }

    private fun paint(on: Boolean) {
        switch.thumbTintList =
            ColorStateList.valueOf(if (on) ACTIVE.toColorInt() else Color.GRAY)
        switch.trackTintList =
            ColorStateList.valueOf(if (on) ACTIVE_TRACK.toColorInt() else Color.DKGRAY)
        label.setTextColor(if (on) Color.WHITE else Color.GRAY)
    }
}
