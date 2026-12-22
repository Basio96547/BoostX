package com.example.boostx

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.ServiceInfo
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.edit
import com.example.boostx.capture.SystemAudioService

class AudioBoostService : Service() {

    inner class LocalBinder : Binder() {
        fun getService(): AudioBoostService = this@AudioBoostService
    }

    /**
     * What a bound UI hears about. Every callback arrives on the main thread.
     *
     * One listener, set on bind and cleared before unbind: the engine lives as long as the
     * service, and lambdas handed straight to it used to keep a stopped — or destroyed —
     * activity alive and keep drawing into it.
     */
    interface Listener {
        /** Boost, preset or enhancement changed without the UI asking: a device profile, the tile. */
        fun onSettingsChanged() {}

        /** The output device changed; read [currentOutput] and [hasProfileForCurrentOutput]. */
        fun onOutputChanged() {}

        /** The effects engine failed or recovered; read `audioController.effectsFailed`. */
        fun onEffectsAvailabilityChanged() {}

        /** The gain budget moved — route change or thermal throttling. */
        fun onHeadroomChanged() {}
    }

    /** The output the engine is currently voicing for. */
    data class Output(val profileKey: String, val name: String, val isBluetooth: Boolean)

    private val binder = LocalBinder()
    lateinit var audioController: AudioController
        private set

    var listener: Listener? = null

    var boostLevel: Float = 0f
        private set

    var currentOutput: Output? = null
        private set

    private val profiles by lazy { DeviceProfileManager(this) }

    /**
     * False until this instance has restored the saved settings. Device profiles wait for it:
     * the engine finds the output while it is being constructed, and a profile applied then
     * would be overwritten by the restore a moment later.
     */
    private var restored = false

    companion object {
        private const val TAG = "BoostX/Service"

        const val CHANNEL_ID = "boostx_service"
        const val NOTIFICATION_ID = 1
        const val EXTRA_BOOST = "boost_level"
        const val ACTION_STOP = "com.example.boostx.STOP"

        /**
         * Sent by the system-wide capture service. Capture mode takes over the whole signal
         * path, so the platform effects have to stand down completely for the duration — see
         * `AudioController.setCaptureModeActive`.
         */
        const val ACTION_CAPTURE_ACTIVE = "com.example.boostx.CAPTURE_ACTIVE"
        const val ACTION_CAPTURE_IDLE = "com.example.boostx.CAPTURE_IDLE"

        /**
         * True once the playback chain is up and holding effects.
         *
         * The capture service checks this before sending a handover intent: `startService` on a
         * service that is not running *creates* it, and this one attaches the whole global
         * effect chain in `onCreate`. Spinning that up as a side effect of capture starting or
         * stopping — and leaving it as a killable background service, because the handover
         * branch returns before `startForeground` — would be a real bug rather than a tidy one.
         */
        @Volatile
        var isActive: Boolean = false
            private set

        const val PREFS = "BoostXPrefs"
        const val KEY_BOOST = "boost_value"
        const val KEY_PRESET = "preset_key"
        const val KEY_ENHANCE = "enhance_enabled"
        const val KEY_BALANCE = "balance_value"
        const val KEY_CALL_BOOST = "call_boost_enabled"
        const val KEY_GAMING_MODE = "gaming_mode_enabled"
        const val KEY_LAST_ACTIVE_BOOST = "last_active_boost"
        const val KEY_BOOT_START = "boot_start"

        /** Debounce window for UI-driven writes (notification refresh, slider-tick prefs). */
        private const val PERSIST_DEBOUNCE_MS = 400L
    }

    private val handler = Handler(Looper.getMainLooper())
    private var pendingEditor: SharedPreferences.Editor? = null
    private val flushPendingEditsRunnable = Runnable {
        pendingEditor?.apply()
        pendingEditor = null
    }
    private val notificationUpdateRunnable = Runnable { updateNotification() }

    override fun onCreate() {
        super.onCreate()
        audioController = AudioController(this).apply {
            onDeviceChanged = { key, name, isBt -> onOutputChanged(Output(key, name, isBt)) }
            onDeviceRemoved = {
                currentOutput = null
                listener?.onOutputChanged()
            }
            onEffectsFailed = { listener?.onEffectsAvailabilityChanged() }
            onEffectsRecovered = { listener?.onEffectsAvailabilityChanged() }
            onHeadroomChanged = { listener?.onHeadroomChanged() }
        }
        // The engine detected the output during construction, before the callbacks above were
        // attached. Ask again so currentOutput is known from the start.
        audioController.emitCurrentDevice()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }

        // Gain-control handover. These arrive while the service is already up and foreground,
        // and must not re-run start-up.
        val handover = intent?.action
        if (handover == ACTION_CAPTURE_ACTIVE || handover == ACTION_CAPTURE_IDLE) {
            if (!isActive) {
                // Raced with our own shutdown, or delivered to a fresh instance. There is no
                // chain to suspend, so leave without becoming a background service.
                stopSelf(startId)
                return START_NOT_STICKY
            }
            audioController.setCaptureModeActive(handover == ACTION_CAPTURE_ACTIVE)
            return START_STICKY
        }

        if (!startForegroundCompat()) {
            // The system refused the foreground start — a sticky restart it no longer allows from
            // the background, say. Leave quietly rather than crash the process.
            stopSelf(startId)
            return START_NOT_STICKY
        }

        // Re-synced on every start, not only through the handover intents: an instance created
        // while capture was already running never received ACTION_CAPTURE_ACTIVE, and would
        // otherwise switch the platform chain back on underneath the software one.
        audioController.setCaptureModeActive(captureRunning())

        if (!restored) {
            restoreSavedSettings(intent)
        } else if (intent?.hasExtra(EXTRA_BOOST) == true) {
            // The quick tile toggling boost on a service that is already running.
            audioController.applyBoost(intent.getFloatExtra(EXTRA_BOOST, boostLevel))
            boostLevel = audioController.boostLevel
            savePrefs()
            listener?.onSettingsChanged()
        }
        // Any other start — the activity coming to the foreground — changes nothing. The running
        // engine is the source of truth, and the system volume is never touched from here.

        updateNotification()
        isActive = true
        return START_STICKY
    }

    /**
     * First start of this instance: bring the engine up to the saved state. A START_STICKY
     * relaunch hands us a null intent, so the prefs — not hard defaults — are the fallback.
     */
    private fun restoreSavedSettings(intent: Intent?) {
        val savedPrefs = prefs()
        val savedBoost = savedPrefs.getFloat(KEY_BOOST, 0f)
        val requestedBoost = intent?.getFloatExtra(EXTRA_BOOST, savedBoost) ?: savedBoost

        // Voicing before the boost, so the first frames are already shaped.
        audioController.setEnhanceEnabled(savedPrefs.getBoolean(KEY_ENHANCE, false))
        audioController.applyPreset(
            AudioController.Preset.fromKey(savedPrefs.getString(KEY_PRESET, null))
        )
        audioController.applyBalance(savedPrefs.getInt(KEY_BALANCE, 0))
        audioController.setCallBoostEnabled(savedPrefs.getBoolean(KEY_CALL_BOOST, false))
        audioController.setGamingModeEnabled(savedPrefs.getBoolean(KEY_GAMING_MODE, false))
        audioController.applyBoost(requestedBoost)
        // applyBoost() migrates the legacy 0–100 scale and clamps — read the real value back.
        boostLevel = audioController.boostLevel

        restored = true
        // The device that is connected right now may have its own tuning.
        applyProfileForCurrentOutput()
        // A boost asked for on this very start — the quick tile — outranks the profile's.
        if (intent?.hasExtra(EXTRA_BOOST) == true && audioController.boostLevel != requestedBoost) {
            audioController.applyBoost(requestedBoost)
            boostLevel = audioController.boostLevel
            savePrefs()
        }
    }

    override fun onBind(intent: Intent?): IBinder = binder

    // ── Settings, driven by the UI ────────────────────────────────────────────

    fun applyBoost(level: Float) {
        audioController.applyBoost(level)
        // A boost the user just asked for is the one moment a playback kick is wanted.
        audioController.kickPlaybackIfNeeded()
        boostLevel = audioController.boostLevel
        scheduleNotificationUpdate()
        savePrefs()
    }

    fun applyPreset(preset: AudioController.Preset) {
        audioController.applyPreset(preset)
        prefs().edit { putString(KEY_PRESET, preset.key) }
        updateNotification()
    }

    fun setEnhanceEnabled(enabled: Boolean) {
        audioController.setEnhanceEnabled(enabled)
        prefs().edit { putBoolean(KEY_ENHANCE, enabled) }
        updateNotification()
    }

    fun applyBalance(value: Int) {
        audioController.applyBalance(value)
        putDebounced { putInt(KEY_BALANCE, value) }
    }

    fun setCallBoostEnabled(enabled: Boolean) {
        audioController.setCallBoostEnabled(enabled)
        prefs().edit { putBoolean(KEY_CALL_BOOST, enabled) }
    }

    fun setGamingModeEnabled(enabled: Boolean) {
        audioController.setGamingModeEnabled(enabled)
        prefs().edit { putBoolean(KEY_GAMING_MODE, enabled) }
    }

    // ── Device profiles ───────────────────────────────────────────────────────
    //
    // Owned here rather than by the activity, so a profile loads when the device connects —
    // with the app closed, at boot, whenever — instead of only once someone opens the UI.

    private fun onOutputChanged(output: Output) {
        currentOutput = output
        if (restored) applyProfileForCurrentOutput()
        listener?.onOutputChanged()
    }

    fun hasProfileForCurrentOutput(): Boolean =
        currentOutput?.let { profiles.has(it.profileKey) } == true

    /** Saves the current voicing for the connected device. False when there is no device. */
    fun saveProfileForCurrentOutput(): Boolean {
        val output = currentOutput ?: return false
        profiles.save(
            output.profileKey,
            DeviceProfileManager.Profile(
                boostLevel = audioController.boostLevel,
                preset = audioController.preset,
                enhance = audioController.enhanceEnabled
            )
        )
        return true
    }

    private fun applyProfileForCurrentOutput() {
        val output = currentOutput ?: return
        val profile = profiles.load(output.profileKey) ?: return

        audioController.setEnhanceEnabled(profile.enhance)
        audioController.applyPreset(profile.preset)
        audioController.applyBoost(profile.boostLevel)
        boostLevel = audioController.boostLevel

        // Persisted like any other change, so the tile, a restart and the capture chain all see
        // the voicing that is actually playing.
        prefs().edit {
            putBoolean(KEY_ENHANCE, profile.enhance)
            putString(KEY_PRESET, profile.preset.key)
        }
        savePrefs()
        updateNotification()
        listener?.onSettingsChanged()
    }

    // ── Plumbing ──────────────────────────────────────────────────────────────

    private fun captureRunning(): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && SystemAudioService.isRunning

    private fun prefs() = getSharedPreferences(PREFS, MODE_PRIVATE)

    private fun savePrefs() {
        prefs().edit {
            putFloat(KEY_BOOST, boostLevel)
            // Single owner for this key: QuickBoostTileService's "last non-zero boost" memory.
            if (boostLevel > 0f) putFloat(KEY_LAST_ACTIVE_BOOST, boostLevel)
        }
    }

    /** Batches rapid slider-driven pref writes (balance) into one delayed commit. */
    private fun putDebounced(edit: SharedPreferences.Editor.() -> Unit) {
        val editor = pendingEditor ?: prefs().edit().also { pendingEditor = it }
        editor.edit()
        handler.removeCallbacks(flushPendingEditsRunnable)
        handler.postDelayed(flushPendingEditsRunnable, PERSIST_DEBOUNCE_MS)
    }

    private fun scheduleNotificationUpdate() {
        handler.removeCallbacks(notificationUpdateRunnable)
        handler.postDelayed(notificationUpdateRunnable, PERSIST_DEBOUNCE_MS)
    }

    /**
     * The foreground type has to be named at start time as well as in the manifest.
     *
     * From Android 14 it is `specialUse`. Two reasons. Android 15 forbids starting a
     * `mediaPlayback` foreground service from `BOOT_COMPLETED` for apps targeting it — it throws
     * `ForegroundServiceStartNotAllowedException`, which is what start-on-boot was doing on both
     * target devices. And `mediaPlayback` was never an honest description: this service plays
     * nothing, it holds the effect chain that processes what other apps play.
     */
    private fun foregroundType(): Int = when {
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE ->
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q ->
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
        else -> 0
    }

    private fun startForegroundCompat(): Boolean = try {
        ServiceCompat.startForeground(this, NOTIFICATION_ID, buildNotification(), foregroundType())
        true
    } catch (e: Exception) {
        // ForegroundServiceStartNotAllowedException (API 31+) is an IllegalStateException.
        Log.w(TAG, "could not enter the foreground", e)
        false
    }

    private fun buildNotification(): Notification {
        val openIntent = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
            },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val stopIntent = PendingIntent.getService(
            this, 1,
            Intent(this, AudioBoostService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE
        )

        val boostText = when {
            boostLevel > 0f && audioController.enhanceEnabled -> getString(
                R.string.service_boost_and_enhance,
                Format.boost(boostLevel),
                getString(audioController.preset.labelRes)
            )
            boostLevel > 0f -> getString(R.string.service_boost_active, Format.boost(boostLevel))
            audioController.enhanceEnabled -> getString(
                R.string.service_enhance_only,
                getString(audioController.preset.labelRes)
            )
            else -> getString(R.string.service_boost_off)
        }

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(boostText)
            .setSmallIcon(R.drawable.ic_boost)
            .setContentIntent(openIntent)
            .addAction(0, getString(R.string.service_stop), stopIntent)
            .setOngoing(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    private fun updateNotification() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIFICATION_ID, buildNotification())
    }

    private fun createNotificationChannel() {
        // Channels arrived in Android 8; before it notifications need none.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.service_channel_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = getString(R.string.service_channel_desc)
            setShowBadge(false)
        }
        (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
            .createNotificationChannel(channel)
    }

    override fun onDestroy() {
        isActive = false
        listener = null
        // Flush anything still debounced rather than lose the last slider position.
        handler.removeCallbacksAndMessages(null)
        pendingEditor?.apply()
        pendingEditor = null
        audioController.release()
        super.onDestroy()
    }
}
