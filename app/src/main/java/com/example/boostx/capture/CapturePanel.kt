package com.example.boostx.capture

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.RequiresApi
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.example.boostx.Format
import com.example.boostx.R
import com.google.android.material.button.MaterialButton
import com.google.android.material.materialswitch.MaterialSwitch

/**
 * The system-wide capture card: setup state, the one-time shell commands, and the switch.
 *
 * Kept apart from `MainActivity` — the activity already owns the playback controls and does not
 * need a MediaProjection result contract and a service poller bolted onto it as well.
 *
 * Attach from `onCreate` (the projection launcher registers an activity result, which must
 * happen before the activity is STARTED) and forward `onResume` / `onPause` / `onDestroy`.
 */
internal class CapturePanel(private val activity: AppCompatActivity) {

    private companion object {
        const val STATUS_POLL_MS = 1000L
    }

    // Single-sourced from colors.xml — see the matching set in MainActivity.
    private val colorAccent by lazy { ContextCompat.getColor(activity, R.color.neon_yellow) }
    private val colorAccentDim by lazy { ContextCompat.getColor(activity, R.color.accent_dim) }
    private val colorInactiveThumb by lazy { ContextCompat.getColor(activity, R.color.text_tertiary) }
    private val colorInactiveTrack by lazy { ContextCompat.getColor(activity, R.color.surface_outline) }
    private val colorTextActive by lazy { ContextCompat.getColor(activity, R.color.white) }
    private val colorTextInactive by lazy { ContextCompat.getColor(activity, R.color.text_secondary) }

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
    private lateinit var permissionLauncher: ActivityResultLauncher<String>

    private val handler = Handler(Looper.getMainLooper())

    /** Suppresses the service call while the poller writes the switch's own state back. */
    private var syncing = false

    /**
     * Why the last start attempt went nowhere, when the refusal happened here rather than in
     * the service — so the poller, which only knows the service's status, does not paint over
     * it a second later. Cleared by the next attempt.
     */
    private var notice: Int? = null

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
                refuse(R.string.capture_no_projection)
            }
        }

        // Playback capture counts as recording even though it never opens the microphone, so
        // the permission is asked for here, when the feature is switched on — not at launch.
        permissionLauncher = activity.registerForActivityResult(
            ActivityResultContracts.RequestPermission()
        ) { granted ->
            if (granted) requestProjection() else refuse(R.string.capture_needs_record_permission)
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
        notice = null

        val setup = ShellSetup.state(activity)
        if (!setup.hasDump) {
            refuse(R.string.capture_needs_setup)
            return
        }
        if (ContextCompat.checkSelfPermission(activity, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            permissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
            return
        }
        requestProjection()
    }

    private fun requestProjection() {
        val manager = activity.getSystemService(Context.MEDIA_PROJECTION_SERVICE)
            as MediaProjectionManager
        // Still goes through the consent intent even when the PROJECT_MEDIA app-op is allowed —
        // the op is what lets the system approve it without putting a dialog in front of the
        // user, not a way to skip the request.
        projectionLauncher.launch(manager.createScreenCaptureIntent())
    }

    /** A start that ended before the service got involved: switch back off and say why. */
    private fun refuse(message: Int) {
        notice = message
        setSwitchSilently(false)
        showStatus(message, active = false)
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

        val pending = notice
        if (pending != null && !running) {
            showStatus(pending, active = false)
            return
        }

        val status = SystemAudioService.status
        when {
            status == SystemAudioService.Status.RUNNING -> showRunning()

            status == SystemAudioService.Status.IDLE ->
                if (setup.isComplete) {
                    showStatus(R.string.capture_setup_done, active = true)
                } else {
                    showStatus(R.string.capture_needs_setup, active = false)
                }

            // Every way a session can end has its own explanation.
            else -> showStatus(
                SystemAudioService.messageFor(status) ?: R.string.capture_failed,
                active = false
            )
        }
    }

    /**
     * The running line names the apps — "processing YouTube, Spotify" says far more than a
     * count — and, on a second line, the ones playing untouched, so an app that is not boosted
     * has a visible reason instead of looking like a fault.
     */
    @RequiresApi(Build.VERSION_CODES.Q)
    private fun showRunning() {
        // As a string, so it keeps the Western digits of every other number on screen.
        val latency = SystemAudioService.latencyMs.toString()
        val separator = activity.getString(R.string.list_separator)
        val processed = SystemAudioService.activePackages.map(::labelFor)
        val running = if (processed.isEmpty()) {
            activity.getString(R.string.capture_running_idle, latency)
        } else {
            activity.getString(R.string.capture_running_apps, latency, processed.joinToString(separator) { Format.auto(it) })
        }
        val unprocessed = SystemAudioService.unprocessedPackages.map(::labelFor)
        statusText.setTextColor(colorAccent)
        statusText.text = if (unprocessed.isEmpty()) running else {
            running + "\n" + activity.getString(
                R.string.capture_unprocessed, unprocessed.joinToString(separator) { Format.auto(it) }
            )
        }
    }

    private val labels = HashMap<String, String>()

    /** The app's name as the launcher shows it; the package name when it cannot be resolved. */
    private fun labelFor(packageName: String): String = labels.getOrPut(packageName) {
        try {
            val pm = activity.packageManager
            pm.getApplicationLabel(pm.getApplicationInfo(packageName, 0)).toString()
        } catch (_: Exception) {
            packageName
        }
    }

    private fun showStatus(resId: Int, active: Boolean) {
        statusText.setTextColor(if (active) colorAccent else colorTextInactive)
        statusText.text = activity.getString(resId)
    }

    private fun setSwitchSilently(checked: Boolean) {
        syncing = true
        switch.isChecked = checked
        syncing = false
    }

    private fun paint(on: Boolean) {
        switch.thumbTintList =
            ColorStateList.valueOf(if (on) colorAccent else colorInactiveThumb)
        switch.trackTintList =
            ColorStateList.valueOf(if (on) colorAccentDim else colorInactiveTrack)
        label.setTextColor(if (on) colorTextActive else colorTextInactive)
    }
}
