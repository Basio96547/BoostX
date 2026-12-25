package com.example.boostx

import android.Manifest
import android.annotation.SuppressLint
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.database.ContentObserver
import android.graphics.Typeface
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.text.SpannableString
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.method.LinkMovementMethod
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.text.style.StyleSpan
import android.text.style.URLSpan
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import androidx.core.net.toUri
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import com.example.boostx.capture.CapturePanel
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.slider.Slider
import kotlin.math.roundToInt

class MainActivity : AppCompatActivity() {

    companion object {
        private const val KEY_BATTERY_PROMPTED = "battery_prompt_shown"
    }

    /** System-wide capture: setup state, the shell commands, and the on/off switch. */
    private val capturePanel = CapturePanel(this)

    private lateinit var volumeSlider: Slider
    private lateinit var bootStartSwitch: MaterialSwitch
    private lateinit var callBoostSwitch: MaterialSwitch
    private lateinit var gamingModeSwitch: MaterialSwitch
    private lateinit var gamingModeText: TextView
    private lateinit var callBoostText: TextView
    private lateinit var bootStartText: TextView
    private lateinit var volumeTextView: TextView
    private lateinit var modeStatus: TextView
    private lateinit var boostButton: MaterialButton
    private lateinit var featurePanel: LinearLayout
    private lateinit var outputDeviceTextView: TextView
    private lateinit var serviceStatusView: TextView
    private lateinit var deviceProfileBar: LinearLayout
    private lateinit var deviceProfileText: TextView
    private lateinit var saveProfileButton: MaterialButton
    private lateinit var compareButton: MaterialButton
    private lateinit var effectsFailedBanner: LinearLayout
    private lateinit var retryEffectsButton: MaterialButton
    private lateinit var hardwareCard: LinearLayout
    private lateinit var hardwareText: TextView
    private lateinit var hardwareNote: TextView

    private val modeButtons by lazy {
        mapOf(
            AudioController.Preset.BALANCED to findViewById<MaterialButton>(R.id.modeBalanced),
            AudioController.Preset.ULTRA to findViewById(R.id.modeUltra),
            AudioController.Preset.BASS to findViewById(R.id.modeBass),
            AudioController.Preset.VOCAL to findViewById(R.id.modeVocal),
            AudioController.Preset.MOVIE to findViewById(R.id.modeMovie),
            AudioController.Preset.NIGHT to findViewById(R.id.modeNight)
        )
    }

    private val featureButtons by lazy {
        mapOf(
            Feature.BASS to findViewById<MaterialButton>(R.id.featureBass),
            Feature.CLARITY to findViewById(R.id.featureClarity),
            Feature.SPACE to findViewById(R.id.featureSpace),
            Feature.FULLNESS to findViewById(R.id.featureFullness)
        )
    }

    private var audioService: AudioBoostService? = null

    /**
     * True from bindService() until unbindService() — *requested*, not merely connected. Tied to
     * the connection callback instead, an activity stopped before the service connected never
     * unbound, and the late connection then wired a listener into a stopped activity.
     */
    private var isBound = false

    /**
     * True while the controls are being written from saved or service state. The listeners
     * still restyle, but do not send the value back to the service it just came from.
     */
    private var syncing = false

    /** True while a finger is on the volume slider — external volume changes wait for it. */
    private var volumeTracking = false

    // Switch/text on-off styling, resolved once from colors.xml rather than re-parsed from a
    // hex literal at every toggle — one source of truth shared with the XML defaults.
    private val colorAccent by lazy { ContextCompat.getColor(this, R.color.neon_yellow) }
    private val colorAccentDim by lazy { ContextCompat.getColor(this, R.color.accent_dim) }
    private val colorInactiveThumb by lazy { ContextCompat.getColor(this, R.color.text_tertiary) }
    private val colorInactiveTrack by lazy { ContextCompat.getColor(this, R.color.surface_outline) }
    private val colorTextActive by lazy { ContextCompat.getColor(this, R.color.white) }
    private val colorTextInactive by lazy { ContextCompat.getColor(this, R.color.text_secondary) }
    private val colorDialogSurface by lazy { ContextCompat.getColor(this, R.color.dialog_surface) }

    private val audioManager by lazy { getSystemService(Context.AUDIO_SERVICE) as AudioManager }

    private val handler = Handler(Looper.getMainLooper())
    private val deviceInfoRunnable = object : Runnable {
        override fun run() {
            updateOutputDeviceInfoUI()
            // Fallback for ROMs that do not report volume changes through Settings.System.
            syncVolumeFromSystem()
            handler.postDelayed(this, 1800)
        }
    }

    /**
     * Follows the media volume as the hardware keys, other apps or the system change it, so
     * the slider always shows the real level rather than the last one set from here.
     */
    private val volumeObserver = object : ContentObserver(handler) {
        override fun onChange(selfChange: Boolean) = syncVolumeFromSystem()
    }

    private val serviceListener = object : AudioBoostService.Listener {
        override fun onSettingsChanged() = syncControlsFromService()

        override fun onOutputChanged() = updateProfileBar()

        override fun onEffectsAvailabilityChanged() =
            showEffectsFailedBanner(audioService?.audioController?.effectsFailed == true)

        override fun onHeadroomChanged() {
            // The gain budget moves with the output route and with SoC throttling — keep the
            // readout honest instead of showing a ceiling that is no longer being applied.
            updateHardwareCard()
        }
    }

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            val boostService = (service as AudioBoostService.LocalBinder).getService()
            audioService = boostService
            serviceStatusView.text = getString(R.string.service_running)
            boostService.listener = serviceListener

            // The service may have changed things while no UI was attached — a device profile
            // loaded, the tile toggled boost. It is the source of truth; read it back.
            syncControlsFromService()
            updateProfileBar()
            showEffectsFailedBanner(boostService.audioController.effectsFailed)
            // The service found the output long before this activity bound to it.
            boostService.audioController.describeCurrentDevice()?.let { outputDeviceTextView.text = it }
            showEngineHint()
            updateHardwareCard()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            // The binding itself stays requested; the system reconnects if the service returns.
            audioService = null
            serviceStatusView.text = getString(R.string.service_stopped)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setTheme(R.style.Theme_BoostX)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        setContentView(R.layout.activity_main)
        applyEdgeToEdgeInsets()

        checkPermissions()
        bindViews()
        setupControls()
        loadSavedState()
        // Once per launch at most — not again on every rotation.
        if (savedInstanceState == null) maybePromptBatteryOptimization(onlyOnce = true)

        // Must be attached from onCreate: it registers activity results (permission, projection
        // consent), and that is only legal before the activity reaches STARTED.
        capturePanel.attach()
    }

    /**
     * From Android 15 (targetSdk 35+) the system draws edge-to-edge by default — content would
     * sit under the status bar and gesture/nav bar with no adjustment. Adds the system bars'
     * insets on top of the layout's own 20dp padding rather than replacing it, and re-applies
     * on every pass (rotation, IME) instead of accumulating.
     */
    private fun applyEdgeToEdgeInsets() {
        val root = findViewById<View>(R.id.rootLayout)
        val basePadding = root.paddingLeft
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            view.setPadding(
                basePadding + bars.left,
                basePadding + bars.top,
                basePadding + bars.right,
                basePadding + bars.bottom
            )
            insets
        }
    }

    // The touch listener returns false, so the button's own onTouchEvent still runs and still
    // performs the click (and its accessibility event) on ACTION_UP — the hold is layered on top.
    @SuppressLint("ClickableViewAccessibility")
    private fun bindViews() {
        volumeSlider = findViewById(R.id.volumeSlider)
        bootStartSwitch = findViewById(R.id.bootStartSwitch)
        callBoostSwitch = findViewById(R.id.callBoostSwitch)
        gamingModeSwitch = findViewById(R.id.gamingModeSwitch)
        gamingModeText = findViewById(R.id.gamingModeText)
        callBoostText = findViewById(R.id.callBoostText)
        bootStartText = findViewById(R.id.bootStartText)
        volumeTextView = findViewById(R.id.volumeLevel)
        modeStatus = findViewById(R.id.modeStatus)
        boostButton = findViewById(R.id.boostButton)
        featurePanel = findViewById(R.id.featurePanel)
        outputDeviceTextView = findViewById(R.id.outputDeviceText)
        serviceStatusView = findViewById(R.id.serviceStatus)
        deviceProfileBar = findViewById(R.id.deviceProfileBar)
        deviceProfileText = findViewById(R.id.deviceProfileText)
        saveProfileButton = findViewById(R.id.saveProfileButton)
        compareButton = findViewById(R.id.compareButton)
        effectsFailedBanner = findViewById(R.id.effectsFailedBanner)
        retryEffectsButton = findViewById(R.id.retryEffectsButton)
        hardwareCard = findViewById(R.id.hardwareCard)
        hardwareText = findViewById(R.id.hardwareText)
        hardwareNote = findViewById(R.id.hardwareNote)

        deviceProfileBar.visibility = View.GONE
        effectsFailedBanner.visibility = View.GONE
        hardwareCard.visibility = View.GONE

        saveProfileButton.setOnClickListener { saveCurrentProfile() }
        findViewById<TextView>(R.id.infoIcon).setOnClickListener { showAppInfo() }
        retryEffectsButton.setOnClickListener { audioService?.audioController?.retrySetup() }

        compareButton.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> playOriginal(true)
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> playOriginal(false)
            }
            false
        }
    }

    private fun playOriginal(held: Boolean) {
        audioService?.setBypassed(held)
        compareButton.setText(if (held) R.string.compare_active_label else R.string.compare_button_label)
    }

    private fun setupControls() {
        // A checkable button has already flipped when its click arrives, so its new state is the
        // request. The service answers with what is now true, and that is what gets drawn.
        for ((preset, button) in modeButtons) button.setOnClickListener {
            audioService?.chooseMode(if (button.isChecked) preset else null)
            showSoundChoices()
        }
        for ((feature, button) in featureButtons) button.setOnClickListener {
            audioService?.setFeatureEnabled(feature, button.isChecked)
            showSoundChoices()
        }
        boostButton.setOnClickListener {
            audioService?.setBoostEnabled(boostButton.isChecked)
            showSoundChoices()
        }

        bootStartSwitch.setOnCheckedChangeListener { _, isChecked ->
            handleAccentSwitch(bootStartSwitch, bootStartText, isChecked)
            if (syncing) return@setOnCheckedChangeListener
            saveBoolean(AudioBoostService.KEY_BOOT_START, isChecked)
            // Start-on-boot is the feature battery optimisation actually breaks, so this is
            // where asking for the exemption makes sense to the user.
            if (isChecked) maybePromptBatteryOptimization(onlyOnce = false)
        }

        callBoostSwitch.setOnCheckedChangeListener { _, isChecked ->
            handleAccentSwitch(callBoostSwitch, callBoostText, isChecked)
            if (!syncing) audioService?.setCallBoostEnabled(isChecked)
        }

        gamingModeSwitch.setOnCheckedChangeListener { _, isChecked ->
            handleAccentSwitch(gamingModeSwitch, gamingModeText, isChecked)
            if (!syncing) audioService?.setGamingModeEnabled(isChecked)
            updateHardwareCard()
        }

        // The volume slider is a remote for the system media volume, nothing more: it reads the
        // real level and only ever writes when a finger moves it.
        volumeSlider.addOnChangeListener { _, value, fromUser ->
            updateVolumeUI(value.roundToInt())
            if (fromUser) setSystemVolumePercent(value.roundToInt())
        }
        volumeSlider.addOnSliderTouchListener(object : Slider.OnSliderTouchListener {
            override fun onStartTrackingTouch(slider: Slider) {
                volumeTracking = true
            }

            override fun onStopTrackingTouch(slider: Slider) {
                volumeTracking = false
                // Snap to the step the system actually landed on.
                syncVolumeFromSystem()
            }
        })
    }

    private fun loadSavedState() {
        val prefs = getSharedPreferences(AudioBoostService.PREFS, Context.MODE_PRIVATE)
        val savedBootStart = prefs.getBoolean(AudioBoostService.KEY_BOOT_START, false)
        val savedCallBoost = prefs.getBoolean(AudioBoostService.KEY_CALL_BOOST, false)
        val savedGaming = prefs.getBoolean(AudioBoostService.KEY_GAMING_MODE, false)

        syncing = true
        try {
            bootStartSwitch.isChecked = savedBootStart
            handleAccentSwitch(bootStartSwitch, bootStartText, savedBootStart)

            callBoostSwitch.isChecked = savedCallBoost
            handleAccentSwitch(callBoostSwitch, callBoostText, savedCallBoost)

            gamingModeSwitch.isChecked = savedGaming
            handleAccentSwitch(gamingModeSwitch, gamingModeText, savedGaming)
        } finally {
            syncing = false
        }

        showSoundChoices()
        syncVolumeFromSystem()
    }

    /** Writes the service's live state into the controls without sending any of it back. */
    private fun syncControlsFromService() {
        val ctrl = audioService?.audioController ?: return
        syncing = true
        try {
            callBoostSwitch.isChecked = ctrl.callBoostEnabled
            handleAccentSwitch(callBoostSwitch, callBoostText, ctrl.callBoostEnabled)

            gamingModeSwitch.isChecked = ctrl.gamingModeEnabled
            handleAccentSwitch(gamingModeSwitch, gamingModeText, ctrl.gamingModeEnabled)
        } finally {
            syncing = false
        }
        showSoundChoices()
    }

    /** Draws the mode, feature and boost buttons from the one place their state is kept. */
    private fun showSoundChoices() {
        val prefs = getSharedPreferences(AudioBoostService.PREFS, MODE_PRIVATE)
        val mode = AudioController.Preset.fromKey(prefs.getString(AudioBoostService.KEY_PRESET, null))
            .takeIf { prefs.getBoolean(AudioBoostService.KEY_ENHANCE, false) }
        val features = Feature.load(prefs)

        for ((preset, button) in modeButtons) {
            showChoice(button, preset.labelRes, preset.hintRes, preset == mode, checkedText = R.color.black)
        }
        for ((feature, button) in featureButtons) {
            showChoice(button, feature.labelRes, feature.hintRes, feature in features)
        }
        showChoice(
            boostButton, R.string.boost_label, R.string.boost_hint,
            prefs.getFloat(AudioBoostService.KEY_BOOST, 0f) > 0f
        )

        modeStatus.text = if (mode == null) getString(R.string.mode_off_hint)
        else getString(R.string.mode_on_hint, getString(mode.labelRes))

        // The features are parts of a mode. Without one they stay in place, but inert.
        featurePanel.alpha = if (mode != null) 1f else 0.35f
        setPanelEnabled(featurePanel, mode != null)
    }

    private fun showChoice(
        button: MaterialButton,
        label: Int,
        hint: Int,
        checked: Boolean,
        checkedText: Int = R.color.white
    ) {
        button.isChecked = checked
        val text = SpannableStringBuilder(getString(label))
        text.setSpan(StyleSpan(Typeface.BOLD), 0, text.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        val hintStart = text.length
        text.append("\n").append(getString(hint))
        text.setSpan(RelativeSizeSpan(0.8f), hintStart, text.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        if (!checked) {
            text.setSpan(
                ForegroundColorSpan(colorTextInactive), hintStart, text.length,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )
        }
        button.text = text
        button.setTextColor(ContextCompat.getColor(this, if (checked) checkedText else R.color.white))
    }

    override fun onStart() {
        super.onStart()
        val intent = Intent(this, AudioBoostService::class.java)
        // Starting an already-running service changes nothing in it — the engine keeps its
        // state and the system volume is left alone.
        ContextCompat.startForegroundService(this, intent)
        isBound = bindService(intent, serviceConnection, Context.BIND_AUTO_CREATE)
    }

    override fun onStop() {
        super.onStop()
        // The finger may still be down, and its release would arrive after the service is let go.
        playOriginal(false)
        // Detach before unbinding: the service outlives this activity and must not keep it.
        audioService?.listener = null
        if (isBound) {
            unbindService(serviceConnection)
            isBound = false
        }
        audioService = null
    }

    override fun onResume() {
        super.onResume()
        contentResolver.registerContentObserver(Settings.System.CONTENT_URI, true, volumeObserver)
        syncVolumeFromSystem()
        handler.post(deviceInfoRunnable)
        capturePanel.onResume()
    }

    override fun onPause() {
        super.onPause()
        contentResolver.unregisterContentObserver(volumeObserver)
        handler.removeCallbacks(deviceInfoRunnable)
        capturePanel.onPause()
    }

    override fun onDestroy() {
        capturePanel.onDestroy()
        super.onDestroy()
    }

    // ──────────────────────────────────────────────────────────────────────────
    // System media volume
    // ──────────────────────────────────────────────────────────────────────────

    private fun systemVolumePercent(): Int {
        val max = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        if (max <= 0) return 0
        return (audioManager.getStreamVolume(AudioManager.STREAM_MUSIC) * 100f / max).roundToInt()
    }

    private fun setSystemVolumePercent(percent: Int) {
        val max = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        try {
            audioManager.setStreamVolume(
                AudioManager.STREAM_MUSIC,
                (percent / 100f * max).roundToInt(),
                0
            )
        } catch (_: SecurityException) {
            // Do Not Disturb can refuse the change; the observer puts the slider back.
        }
    }

    private fun syncVolumeFromSystem() {
        if (volumeTracking) return
        val percent = systemVolumePercent().coerceIn(0, 100)
        if (volumeSlider.value != percent.toFloat()) volumeSlider.value = percent.toFloat()
        updateVolumeUI(percent)
    }

    /**
     * Shows what BoostX detected under the hood and — more usefully — anything currently
     * holding the gain budget down, so a quieter-than-expected boost has a visible reason.
     */
    private fun updateHardwareCard() {
        val ctrl = audioService?.audioController ?: return
        hardwareCard.visibility = View.VISIBLE
        hardwareText.text = ctrl.getDeviceSummary()

        val note = ctrl.advisoryNote()
        hardwareNote.text = note ?: ""
        hardwareNote.visibility = if (note != null) View.VISIBLE else View.GONE
    }

    private fun updateVolumeUI(level: Int) {
        volumeTextView.text = Format.percent(level)
    }

    /** Shared on/off styling for the switches (gaming mode, call boost, start on boot). */
    private fun handleAccentSwitch(switch: MaterialSwitch, label: TextView, isChecked: Boolean) {
        switch.thumbTintList =
            ColorStateList.valueOf(if (isChecked) colorAccent else colorInactiveThumb)
        switch.trackTintList =
            ColorStateList.valueOf(if (isChecked) colorAccentDim else colorInactiveTrack)
        label.setTextColor(if (isChecked) colorTextActive else colorTextInactive)
    }

    /** Shows or hides the "audio effects unavailable" banner without disturbing other UI. */
    private fun showEffectsFailedBanner(show: Boolean) {
        effectsFailedBanner.visibility = if (show) View.VISIBLE else View.GONE
    }

    /**
     * Dolby Atmos (One UI) sits after us in the chain and re-EQs everything we do,
     * so on a Samsung device the hint points at turning it off for a clean result.
     */
    private fun showEngineHint() {
        val ctrl = audioService?.audioController ?: return
        val message = when {
            ctrl.isDolbyPresent -> R.string.enhance_hint_dolby
            !ctrl.supportsAdvancedEngine -> R.string.enhance_hint_legacy
            else -> null
        }
        val hint = findViewById<TextView>(R.id.enhanceHint)
        hint.visibility = if (message != null) View.VISIBLE else View.GONE
        if (message != null) hint.setText(message)
    }

    private fun setPanelEnabled(view: View, enabled: Boolean) {
        view.isEnabled = enabled
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) setPanelEnabled(view.getChildAt(i), enabled)
        }
    }

    // ──────────────────────────────────────────────────────────────────────────
    // Device profiles — applied by the service; this only shows and saves them
    // ──────────────────────────────────────────────────────────────────────────

    private fun updateProfileBar() {
        val service = audioService
        val output = service?.currentOutput
        if (output == null || !output.isBluetooth) {
            deviceProfileBar.visibility = View.GONE
            return
        }
        deviceProfileBar.visibility = View.VISIBLE
        deviceProfileText.text = getString(
            if (service.hasProfileForCurrentOutput()) R.string.profile_loaded
            else R.string.profile_none,
            output.name
        )
    }

    private fun saveCurrentProfile() {
        val service = audioService ?: return
        val output = service.currentOutput ?: return
        if (!service.saveProfileForCurrentOutput()) return
        val message = getString(R.string.profile_saved, output.name)
        deviceProfileText.text = message
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    private fun updateOutputDeviceInfoUI() {
        val info = audioService?.audioController?.getOutputDeviceInfo() ?: return
        outputDeviceTextView.text = info
    }

    // ──────────────────────────────────────────────────────────────────────────
    // Permissions / battery
    // ──────────────────────────────────────────────────────────────────────────

    /**
     * Only what the core features need on first launch. RECORD_AUDIO is not here: it exists
     * solely for system-wide capture, so the capture card asks for it when that is switched on.
     */
    private fun checkPermissions() {
        val needed = mutableListOf<String>()

        // From Android 13 the foreground-service notification is silently dropped without
        // this — which takes the whole ongoing-service UI with it.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED) {
            needed += Manifest.permission.POST_NOTIFICATIONS
        }

        // The manifest already scopes this to API 31+ via minSdkVersion, but declaring it there
        // only lets the app hold it — BLUETOOTH_CONNECT is still a dangerous permission that
        // needs a runtime grant, or Bluetooth device name/codec detection silently degrades to
        // "unrecognised" on every API 31+ device without ever asking the user for it.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT)
            != PackageManager.PERMISSION_GRANTED) {
            needed += Manifest.permission.BLUETOOTH_CONNECT
        }

        if (needed.isNotEmpty()) {
            ActivityCompat.requestPermissions(this, needed.toTypedArray(), 1001)
        }
    }

    /**
     * Asks for the battery-optimisation exemption. With [onlyOnce] it asks on the first launch
     * and never again; turning on start-on-boot asks again, because that is the feature the
     * optimisation actually breaks.
     */
    private fun maybePromptBatteryOptimization(onlyOnce: Boolean) {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        if (pm.isIgnoringBatteryOptimizations(packageName)) return

        val prefs = getSharedPreferences(AudioBoostService.PREFS, MODE_PRIVATE)
        if (onlyOnce && prefs.getBoolean(KEY_BATTERY_PROMPTED, false)) return
        prefs.edit { putBoolean(KEY_BATTERY_PROMPTED, true) }

        MaterialAlertDialogBuilder(this, R.style.CustomDialogTheme)
            .setTitle(getString(R.string.battery_opt_title))
            .setMessage(getString(R.string.battery_opt_message))
            .setPositiveButton(getString(R.string.settings_label)) { _, _ ->
                startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                    data = "package:$packageName".toUri()
                })
            }
            .setNegativeButton(getString(R.string.cancel_label), null)
            .show()
    }

    private fun showAppInfo() {
        val dialog = MaterialAlertDialogBuilder(this, R.style.CustomDialogTheme)
        val title = SpannableString(getString(R.string.app_info_title))
        title.setSpan(StyleSpan(Typeface.BOLD), 0, title.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        dialog.setTitle(title)

        val ver = packageManager.getPackageInfo(packageName, 0).versionName
        val builder = SpannableStringBuilder()
        builder.append("${getString(R.string.version_label)}\t\t\t\t$ver\n")
        builder.append("${getString(R.string.api_level_label)}\t${Build.VERSION.SDK_INT}\n")

        // Snapdragon / Samsung info
        audioService?.audioController?.let { ctrl ->
            val summary = ctrl.getDeviceSummary()
            if (summary.isNotEmpty()) {
                builder.append("${getString(R.string.device_label)}\t\t\t\t\t$summary\n")
            }
        }

        val devLink = SpannableString("Om Gupta")
        devLink.setSpan(URLSpan("https://github.com/AumGupta"), 0, devLink.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        builder.append("${getString(R.string.developer_label)}\t")
        builder.append(devLink)
        builder.append("\n")

        val srcLink = SpannableString("GitHub")
        srcLink.setSpan(URLSpan("https://github.com/AumGupta/BoostX"), 0, srcLink.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        builder.append("${getString(R.string.source_label)}\t\t\t\t\t")
        builder.append(srcLink)
        builder.append("\n\n")

        val note = SpannableString(
            "${getString(R.string.session_id_label)}\t\t${audioService?.audioController?.audioSessionID ?: "—"}\n" +
            "${getString(R.string.package_label)}\t\t\t\t\t\t$packageName\n\n" +
            getString(R.string.warning_text)
        )
        note.setSpan(ForegroundColorSpan(colorTextInactive), 0, note.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        note.setSpan(RelativeSizeSpan(0.85f), 0, note.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        builder.append(note)

        val tv = TextView(this).apply {
            text = builder
            setBackgroundColor(colorDialogSurface)
            setTextColor(colorTextActive)
            textSize = 16f
            movementMethod = LinkMovementMethod.getInstance()
            setPadding(48, 48, 48, 48)
        }

        val spacer = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 50)
        }
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(colorAccent)
            addView(spacer)
            addView(tv)
        }

        dialog.setView(layout).create().show()
    }

    private fun saveBoolean(key: String, value: Boolean) {
        getSharedPreferences(AudioBoostService.PREFS, MODE_PRIVATE).edit { putBoolean(key, value) }
    }
}
