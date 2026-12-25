package com.example.boostx

import android.content.Context
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.audiofx.BassBoost
import android.media.audiofx.DynamicsProcessing
import android.media.audiofx.Equalizer
import android.media.audiofx.LoudnessEnhancer
import android.media.audiofx.Virtualizer
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import androidx.annotation.RequiresApi
import kotlin.math.roundToInt

class AudioController(private val context: Context) {

    companion object {
        /**
         * The boost slider's scale. It is a percentage of *this device's* safe headroom,
         * not an absolute gain — 10 on a wired flagship is far more dB than 10 on the
         * built-in speaker of a mid-range phone. [HardwareProfile.gainCeilingDb] owns the
         * conversion; see [gainCeilingDb].
         */
        const val MAX_BOOST_PERCENT = 10f

        /**
         * Builds before the [MAX_BOOST_PERCENT] ceiling stored boost on a 0–100 scale. Every
         * reader of a stored boost goes through this, so a legacy value is rescaled wherever it
         * surfaces — engine, UI, quick tile or capture — instead of in one place only.
         */
        fun migrateBoost(level: Float): Float =
            if (level > MAX_BOOST_PERCENT) level / 10f else level

        private const val CHANNELS = 2
        private val MBC_BANDS = Voicing.MBC_CUTOFFS.size

        private val ENCODING_NAMES = mapOf(
            AudioFormat.ENCODING_PCM_16BIT to "PCM 16-bit",
            AudioFormat.ENCODING_PCM_8BIT to "PCM 8-bit",
            AudioFormat.ENCODING_PCM_FLOAT to "PCM Float",
            AudioFormat.ENCODING_AC3 to "Dolby AC3",
            AudioFormat.ENCODING_E_AC3 to "Dolby Digital+",
            AudioFormat.ENCODING_DTS to "DTS",
            AudioFormat.ENCODING_DTS_HD to "DTS-HD",
            AudioFormat.ENCODING_AAC_ELD to "AAC ELD",
            AudioFormat.ENCODING_AAC_HE_V1 to "AAC HE v1",
            AudioFormat.ENCODING_AAC_HE_V2 to "AAC HE v2"
        )

        /** Extra excursion margin on the built-in speaker: hold peaks further from the rails. */
        private const val SPEAKER_LIMITER_CEILING_DB = -2f

        /**
         * How far below the ceiling the platform limiter's threshold sits.
         *
         * The AOSP `DynamicsProcessing` limiter — the implementation behind the effect on both
         * target devices — does not detect peaks. It measures the RMS of each FFT block and
         * compresses that envelope at the configured ratio, so a waveform's peaks ride above the
         * threshold by their crest factor. Three dB is the crest factor of a sine: the steadiest
         * loud signal there is, and the one the detector reads most accurately. Anything spikier
         * still overshoots, which is why this is a margin and not a guarantee — and why the
         * software chain uses a true lookahead peak limiter instead.
         */
        private const val LIMITER_RMS_MARGIN_DB = 3f

        private const val CALL_POLL_INTERVAL_MS = 2000L

        /**
         * How long to wait after building the chain before pushing the tone stage again.
         *
         * The AIDL DynamicsProcessing HAL — seen on a Snapdragon 8 Elite running Android 16 —
         * rejects the first pre-EQ parameter push issued immediately after the effect opens:
         *
         *     AHAL_DynamicsProcessingLibEffects: setParameterSpecific:
         *         mContext->setPreEqBand(...) != RetCode::SUCCESS
         *
         * The framework surfaces no error for it, so the band update is simply lost. Every
         * later push succeeds, which is why this only bites the one applyAll() that follows
         * setupEffects() — after a route change that is the *only* push, and the voicing
         * would stay missing until the user happened to move a control.
         */
        private const val SETUP_SETTLE_MS = 150L
    }

    /**
     * Voicing presets. `curve` is the base pre-EQ shape in dB (one entry per [Voicing.EQ_CUTOFFS] band),
     * `density` drives the multiband compressor (perceived loudness without peaks) and
     * `space` drives the virtualizer (stereo depth / soundstage).
     */
    enum class Preset(
        val key: String,
        val labelRes: Int,
        val curve: FloatArray,
        val density: Float,
        val space: Float
    ) {
        BALANCED("balanced", R.string.preset_balanced,
            floatArrayOf(0.5f, -0.5f, 0f, 0.5f, 0.5f, 0.5f), 0.25f, 0.30f),
        VOCAL("vocal", R.string.preset_vocal,
            floatArrayOf(-1.0f, -1.5f, 0.5f, 2.0f, 1.5f, 0.5f), 0.35f, 0.15f),
        BASS("bass", R.string.preset_bass,
            floatArrayOf(3.0f, 0.5f, -0.5f, 0f, 0.5f, 0.5f), 0.30f, 0.35f),
        MOVIE("movie", R.string.preset_movie,
            floatArrayOf(2.0f, -1.0f, 0f, 1.0f, 1.5f, 1.5f), 0.45f, 0.80f),
        NIGHT("night", R.string.preset_night,
            floatArrayOf(-0.5f, -1.0f, 0.5f, 1.5f, 1.0f, 0f), 0.90f, 0.20f),

        /**
         * Everything the hardware will give: full-band lift, heavy multiband density so the
         * average sits high without the peaks moving, and a wide stage. Meant for capable
         * output — on the built-in speaker the route scaling pulls most of the sub back out.
         */
        ULTRA("ultra", R.string.preset_ultra,
            floatArrayOf(2.5f, -1.5f, -0.5f, 1.5f, 2.5f, 3.0f), 0.60f, 0.55f);

        companion object {
            fun fromKey(key: String?): Preset =
                entries.firstOrNull { it.key == key } ?: BALANCED
        }
    }

    private val audioManager: AudioManager =
        context.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    /** Everything we know about the silicon and the transducer currently being driven. */
    val hardware = HardwareProfile(context)

    private var loudnessEnhancer: LoudnessEnhancer? = null
    private var dynamicsProcessing: DynamicsProcessing? = null

    // Legacy chain — used on API < 28 where DynamicsProcessing does not exist.
    private var equalizer: Equalizer? = null
    private var bassBoost: BassBoost? = null
    private var virtualizer: Virtualizer? = null

    var audioSessionID: Int = 0
        private set

    private var lastDeviceId: Int? = null
    private var lastActiveDevice: AudioDeviceInfo? = null

    /** Set once the pause/play kick has been sent — it happens at most once per engine. */
    private var hasKickedPlayback = false
    private val handler = Handler(Looper.getMainLooper())

    /**
     * Plugging in headphones or connecting earbuds changes the gain budget outright, and it
     * has to be noticed by the service, not by whoever happens to have the UI open.
     */
    private val deviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) {
            refreshRoute()
        }

        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) {
            refreshRoute()
        }
    }

    // Tracked per engine — one engine repeatedly succeeding must not reset the
    // other's failure count, or a persistently-failing engine can retry forever
    // without ever tripping effectsFailed (see onSetupSucceeded/scheduleRetryOrFallback).
    private var loudnessRetryAttempt = 0
    private var dpRetryAttempt = 0

    private val callStatePoller = object : Runnable {
        override fun run() {
            checkCallState()
            handler.postDelayed(this, CALL_POLL_INTERVAL_MS)
        }
    }

    // ── Live state ────────────────────────────────────────────────────────────
    var boostLevel: Float = 0f
        private set

    /**
     * Clarity + depth lift, 0–100. No longer independent controls — merged into one value
     * tied to the boost percentage, so a harder boost automatically earns more presence/air
     * and more sub/stage without a separate knob to manage. See [applyBoost].
     */
    var toneLift: Int = 0
        private set
    var preset: Preset = Preset.BALANCED
        private set
    var enhanceEnabled: Boolean = false
        private set

    /** -100 (hard left) .. 0 (center) .. 100 (hard right). Per-channel gain trim, DynamicsProcessing only. */
    var balance: Int = 0
        private set
    var callBoostEnabled: Boolean = false
        private set

    /**
     * Gaming chain: tone, gain and the limiter, with no multiband compression and no stereo
     * widening. Compression's attack softens the transients a game needs to land on time, and
     * the widener's crossfeed smears the image positional audio depends on.
     */
    var gamingModeEnabled: Boolean = false
        private set

    /** What the current link appears to be carrying. Drives the top-band scaling. */
    var codecTier: HardwareProfile.CodecTier = HardwareProfile.CodecTier.UNKNOWN
        private set

    /** True while the A/B "hold to compare" control is pressed — mutes every effect without touching state. */
    var bypassed: Boolean = false
        private set

    /** True while system-wide capture owns the signal path — see [setCaptureModeActive]. */
    var captureModeActive: Boolean = false
        private set

    /**
     * Every effect stage is gated on this rather than on [bypassed] alone.
     *
     * Two unrelated things want the platform chain silent — the compare button and capture mode
     * — and they can overlap. Gating on either one individually meant releasing the compare
     * button switched the whole chain back on underneath a capture session that was already
     * processing the same audio in software.
     */
    private val effectsSuppressed: Boolean get() = bypassed || captureModeActive

    /** True once automatic retries are exhausted and the effects engine never attached. */
    var effectsFailed: Boolean = false
        private set

    private var wasInCallMode = false

    /** Which transducer the mix is currently going to. Decides the whole gain budget. */
    var route: HardwareProfile.Route = HardwareProfile.Route.SPEAKER
        private set

    private val onSpeaker: Boolean
        get() = Voicing.isSpeakerRoute(route)

    private val onHeadphones: Boolean
        get() = route == HardwareProfile.Route.WIRED ||
            route == HardwareProfile.Route.USB ||
            route == HardwareProfile.Route.BLUETOOTH ||
            route == HardwareProfile.Route.BLUETOOTH_LE

    // ── Hardware facts, surfaced for the UI ───────────────────────────────────

    val supportsAdvancedEngine: Boolean get() = hardware.hasAdvancedEngine
    val isSamsungDevice: Boolean get() = hardware.isSamsung
    val isSnapdragon: Boolean get() = hardware.isQualcomm
    val supportsSnapdragonSound: Boolean get() = hardware.supportsSnapdragonSound
    val isDolbyPresent: Boolean get() = hardware.isDolbyPresent

    /**
     * True only when a limiter sits at the end of the chain. Without it every dB of make-up
     * gain is a dB of potential clipping, and the ceiling collapses accordingly.
     */
    private val limiterAvailable: Boolean
        get() = supportsAdvancedEngine && dynamicsProcessing != null

    /** Make-up gain available on the current route, in dB, after thermal and Dolby derating. */
    val gainCeilingDb: Float
        get() = HardwareProfile.gainCeilingDb(
            route = route,
            tier = hardware.tier,
            dolbyPresent = hardware.isDolbyPresent,
            limiterAvailable = limiterAvailable,
            thermalScale = hardware.thermalScale
        )

    /** Clean gain the boost slider is currently asking for, in dB. */
    val boostGainDb: Float
        get() = boostLevel / MAX_BOOST_PERCENT * gainCeilingDb

    /** True while the SoC is throttling hard enough that we have pulled the ceiling down. */
    val isThermallyLimited: Boolean get() = hardware.thermalScale < 1f

    // Engine events. Owned by AudioBoostService, which applies device profiles itself and
    // forwards the rest to whichever UI is bound — never set from an activity, so the
    // service-lifetime engine cannot end up holding a dead one.
    var onDeviceChanged: ((key: String, deviceName: String, isBluetooth: Boolean) -> Unit)? = null
    var onDeviceRemoved: (() -> Unit)? = null
    var onEffectsFailed: (() -> Unit)? = null
    var onEffectsRecovered: (() -> Unit)? = null

    /** Fires when the headroom budget moves — route change or thermal throttling. */
    var onHeadroomChanged: (() -> Unit)? = null

    init {
        audioSessionID = audioManager.generateAudioSessionId()
        // Pick up whatever is already plugged in before the first sample goes out, then keep
        // following it for as long as the service lives. Finding a route already builds the
        // chain voiced for it, so only build blind when there was nothing to detect.
        if (refreshRoute() != RouteChange.CHANGED) setupEffects()
        audioManager.registerAudioDeviceCallback(deviceCallback, handler)
        // Throttling silently shrinks what the amplifier can do; follow it rather than
        // keep pushing a ceiling the hardware has already taken away.
        hardware.startThermalMonitoring {
            applyAll()
            onHeadroomChanged?.invoke()
        }
        // Call-state polling only starts once Call Boost is actually enabled — see setCallBoostEnabled.
    }

    // ──────────────────────────────────────────────────────────────────────────
    // Effect setup
    //
    // The whole chain hangs off session 0 (the global output mix) so it applies
    // to every app. On API 28+ DynamicsProcessing carries the tone shaping,
    // the multiband compressor, the peak limiter *and the make-up gain*; older
    // devices fall back to LoudnessEnhancer + Equalizer + BassBoost. Samsung
    // One UI intercepts LoudnessEnhancer at session 0, which is why
    // DynamicsProcessing is built first there.
    // ──────────────────────────────────────────────────────────────────────────

    private fun setupEffects() {
        releaseEffects()

        if (isSamsungDevice && supportsAdvancedEngine) {
            setupDynamicsProcessing()
            setupLoudnessEnhancer()
        } else {
            setupLoudnessEnhancer()
            if (supportsAdvancedEngine) setupDynamicsProcessing() else setupLegacyChain()
        }

        // Virtualizer is the only stereo-depth effect available without root and
        // it exists all the way back to API 9 — keep it on both paths.
        setupVirtualizer()

        // Re-send the tone stage once the freshly-opened effect has settled; the first push
        // can be silently dropped by the HAL. See [SETUP_SETTLE_MS].
        handler.removeCallbacks(resendToneStage)
        handler.postDelayed(resendToneStage, SETUP_SETTLE_MS)
    }

    /** Second attempt at the tone stage, for HALs that drop the first one. */
    private val resendToneStage = Runnable {
        applyDynamicsProcessing(buildEqCurve())
    }

    private fun setupLoudnessEnhancer() {
        try {
            loudnessEnhancer = LoudnessEnhancer(0)
            loudnessRetryAttempt = 0
            onSetupSucceeded()
        } catch (e: Exception) {
            scheduleRetryOrFallback(e, isLoudnessEnhancer = true)
        }
    }

    private fun setupDynamicsProcessing() {
        // Checked against SDK_INT directly rather than through supportsAdvancedEngine so the
        // guard stays visible to lint — DynamicsProcessing is API 28 throughout.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return
        try {
            val config = DynamicsProcessing.Config.Builder(
                DynamicsProcessing.VARIANT_FAVOR_FREQUENCY_RESOLUTION,
                CHANNELS,
                true, Voicing.EQ_CUTOFFS.size, // pre-EQ  — tone shaping (clarity / depth)
                true, MBC_BANDS,               // MBC     — density + the make-up gain
                false, 0,                      // post-EQ — unused
                true                           // limiter — last stage, peak safety
            ).build()
            dynamicsProcessing = DynamicsProcessing(0, 0, config)
            dpRetryAttempt = 0
            onSetupSucceeded()
        } catch (e: Exception) {
            scheduleRetryOrFallback(e, isLoudnessEnhancer = false)
        }
    }

    private fun onSetupSucceeded() {
        if (effectsFailed) {
            effectsFailed = false
            onEffectsRecovered?.invoke()
        }
    }

    private fun setupLegacyChain() {
        try {
            equalizer = Equalizer(0, 0)
        } catch (_: Exception) {}
        try {
            bassBoost = BassBoost(0, 0)
        } catch (_: Exception) {}
    }

    private fun setupVirtualizer() {
        try {
            virtualizer = Virtualizer(0, 0)
        } catch (_: Exception) {}
    }

    private fun scheduleRetryOrFallback(cause: Exception, isLoudnessEnhancer: Boolean) {
        val attempt = if (isLoudnessEnhancer) ++loudnessRetryAttempt else ++dpRetryAttempt
        if (attempt < 3) {
            // Samsung audio daemon may not be ready immediately after boot
            handler.postDelayed({
                setupEffects()
                applyAll()
            }, 600L * attempt)
        } else {
            cause.printStackTrace()
            if (!effectsFailed) {
                effectsFailed = true
                onEffectsFailed?.invoke()
            }
        }
    }

    /** Manual retry entry point for the UI's "Retry" button once [effectsFailed] is true. */
    fun retrySetup() {
        loudnessRetryAttempt = 0
        dpRetryAttempt = 0
        setupEffects()
        applyAll()
    }

    // ──────────────────────────────────────────────────────────────────────────
    // Call detection — no READ_PHONE_STATE needed, MODE_IN_CALL / MODE_IN_COMMUNICATION
    // covers both cellular and VoIP calls (WhatsApp, Meet, ...) alike.
    // ──────────────────────────────────────────────────────────────────────────

    private fun checkCallState() {
        val inCall = try {
            audioManager.mode == AudioManager.MODE_IN_CALL ||
                audioManager.mode == AudioManager.MODE_IN_COMMUNICATION
        } catch (_: Exception) { false }

        // Edge-triggered: max the call volume once when a call starts, then leave the user
        // alone — re-forcing it every poll would fight anyone who turns it back down.
        if (inCall && !wasInCallMode && callBoostEnabled) {
            try {
                audioManager.setStreamVolume(
                    AudioManager.STREAM_VOICE_CALL,
                    audioManager.getStreamMaxVolume(AudioManager.STREAM_VOICE_CALL),
                    0
                )
            } catch (_: Exception) {}
        }
        wasInCallMode = inCall
    }

    private fun releaseEffects() {
        loudnessEnhancer?.release()
        loudnessEnhancer = null
        dynamicsProcessing?.release()
        dynamicsProcessing = null
        equalizer?.release()
        equalizer = null
        bassBoost?.release()
        bassBoost = null
        virtualizer?.release()
        virtualizer = null
    }

    // ──────────────────────────────────────────────────────────────────────────
    // Public API
    // ──────────────────────────────────────────────────────────────────────────

    fun applyBoost(level: Float) {
        // Every caller (UI, service restore, boot, quick tile, device profile) is covered here,
        // whether or not it happened to pass a legacy-scale value straight through.
        boostLevel = migrateBoost(level).coerceIn(0f, MAX_BOOST_PERCENT)
        // Clarity/depth are no longer a separate control — they track the boost percentage.
        toneLift = Voicing.toneLiftFor(boostLevel)
        applyAll()
    }

    /**
     * One pause/play kick, so audio that was already playing before the chain came up re-routes
     * through it — the case that needs it is compressed offload playback, which only picks up a
     * newly enabled effect once its track is rebuilt.
     *
     * Called for a boost the user just asked for, never from a route change or a restore, and
     * only while music is actually playing. A PLAY key with nothing playing is delivered to
     * whichever app last held a media session and *starts* it: that is how unplugging the
     * headphones used to resume playback out of the speaker, and how opening the app used to
     * start the last song.
     */
    fun kickPlaybackIfNeeded() {
        if (hasKickedPlayback || boostLevel <= 0f || effectsSuppressed) return
        if (!audioManager.isMusicActive) return
        hasKickedPlayback = true
        restartAudioPlayback()
    }

    fun applyPreset(newPreset: Preset) {
        preset = newPreset
        applyAll()
    }

    fun setEnhanceEnabled(enabled: Boolean) {
        enhanceEnabled = enabled
        applyAll()
    }

    /** -100 (hard left) .. 100 (hard right). DynamicsProcessing only — no-op on the legacy chain. */
    fun applyBalance(value: Int) {
        balance = value.coerceIn(-100, 100)
        applyAll()
    }

    fun setGamingModeEnabled(enabled: Boolean) {
        gamingModeEnabled = enabled
        applyAll()
    }

    fun setCallBoostEnabled(enabled: Boolean) {
        callBoostEnabled = enabled
        // Always clear first — onStartCommand calls this on every service (re)start, not just
        // on a real toggle, so posting without removing would stack up duplicate poll chains.
        handler.removeCallbacks(callStatePoller)
        if (enabled) {
            handler.post(callStatePoller)
        }
    }

    /**
     * Stands the entire platform effect chain down while system-wide capture is running.
     *
     * In capture mode the audio is processed in software by
     * [com.example.boostx.capture.PlaybackChain] *before* it reaches the output, so leaving
     * these effects attached would voice and limit everything a second time. The chain also
     * mutes other apps' sessions with `DynamicsProcessing`, and an app cannot sensibly use that
     * API as a weapon against other sessions and as its own tone stage at the same time.
     *
     * Suspends rather than clears, so every saved parameter comes back untouched on stop.
     */
    fun setCaptureModeActive(active: Boolean) {
        if (captureModeActive == active) return
        captureModeActive = active
        applyAll()
    }

    /** Press-and-hold "A/B compare" — mutes every effect without disturbing any saved parameter. */
    fun setBypassed(enabled: Boolean) {
        if (bypassed == enabled) return
        bypassed = enabled
        applyAll()
    }

    /** Re-applies boost + enhancement to whatever effects currently exist. */
    fun applyAll() {
        try {
            // Not once the retries have given up: every slider tick would otherwise rebuild the
            // whole chain against an audio daemon that has already refused it three times. The
            // banner's Retry button (retrySetup) is the way back from there.
            if (loudnessEnhancer == null && dynamicsProcessing == null && !effectsFailed) {
                setupEffects()
            }

            val gains = buildEqCurve()
            applyLoudnessEnhancer()
            applyDynamicsProcessing(gains)
            applyLegacyChain(gains)
            applyVirtualizer()
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    // ──────────────────────────────────────────────────────────────────────────
    // Tone engine
    // ──────────────────────────────────────────────────────────────────────────

    /** The pre-EQ stage runs only for the voicing now. */
    private val toneStageActive: Boolean
        get() = enhanceEnabled

    /** Final pre-EQ curve — shared with the software chain, see [Voicing.eqCurve]. */
    private fun buildEqCurve(): FloatArray =
        Voicing.eqCurve(enhanceEnabled, preset, toneLift, route, codecTier)

    /**
     * LoudnessEnhancer is a plain gain stage with nothing after it, so it only carries the
     * boost when there is no DynamicsProcessing limiter to catch the peaks. When the limiter
     * *is* present the make-up gain belongs inside it — running both would apply the
     * requested gain twice and hand the limiter a signal already 2× too hot.
     */
    private fun applyLoudnessEnhancer() {
        loudnessEnhancer?.apply {
            try {
                if (limiterAvailable) {
                    setTargetGain(0)
                    enabled = false
                    return@apply
                }
                // Unlimited path: gain is capped hard.
                val totalGainDb = boostGainDb.coerceIn(0f, HardwareProfile.UNLIMITED_PATH_MAX_DB)
                setTargetGain((totalGainDb * 100).roundToInt())  // dB → mB
                enabled = totalGainDb > 0.01f && !effectsSuppressed
            } catch (_: Exception) {}
        }
    }

    /**
     * Gain staging, and why the make-up gain is where it is.
     *
     * `DynamicsProcessing` runs input gain → pre-EQ → MBC → post-EQ → limiter, and the limiter's
     * own `postGain` is applied *after* it limits — the API documents it as "applied to the
     * signal AFTER the limiter", and AOSP's `DPFrequency.cpp` multiplies it into the output
     * after the limiter's gain has been decided. The boost used to live there, so the limiter
     * held −1 dBFS and then up to 14 dB was stacked on top of it: every dB of boost went
     * straight past the ceiling and into the clipping stage.
     *
     * The MBC bands' `postGain`, by contrast, is applied inside the MBC stage — before the
     * limiter measures anything. So the make-up gain rides there now, the limiter really is the
     * last thing the signal meets, and its own `postGain` carries only the balance trim, which
     * can only ever turn a channel down.
     */
    private fun applyDynamicsProcessing(gains: FloatArray) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return
        val dp = dynamicsProcessing ?: return
        try {
            val headroom = Voicing.eqHeadroomDb(gains)
            dp.setInputGainAllChannelsTo(-headroom)

            // Push the whole stage in one shot — band-by-band updates can transiently
            // break the framework's ascending-cutoff rule and get rejected.
            val eq = dp.getPreEqByChannelIndex(0)
            eq.isEnabled = toneStageActive
            gains.forEachIndexed { i, gain ->
                val band = eq.getBand(i)
                band.isEnabled = true
                band.cutoffFrequency = Voicing.EQ_CUTOFFS[i]
                band.gain = gain
                eq.setBand(i, band)
            }
            dp.setPreEqAllChannelsTo(eq)

            // The requested boost plus half the EQ headroom back — ahead of the limiter.
            applyMbc(dp, makeUpDb = boostGainDb + headroom * 0.5f)

            // Micro-speakers need the extra excursion margin more than the last dB.
            val ceiling = if (onSpeaker) SPEAKER_LIMITER_CEILING_DB
                          else HardwareProfile.LIMITER_CEILING_DB
            val threshold = ceiling - LIMITER_RMS_MARGIN_DB

            if (balance == 0) {
                // Common case: both channels are identical — one call instead of CHANNELS.
                val limiter = dp.getLimiterByChannelIndex(0)
                configureLimiter(limiter, threshold, postGainDb = 0f)
                dp.setLimiterAllChannelsTo(limiter)
            } else {
                for (channel in 0 until CHANNELS) {
                    val limiter = dp.getLimiterByChannelIndex(channel)
                    // A cut after the limiter can only lower the level, so the ceiling holds.
                    configureLimiter(limiter, threshold, Voicing.balanceTrimDb(balance, channel))
                    dp.setLimiterByChannelIndex(channel, limiter)
                }
            }

            dp.enabled = (boostLevel > 0f || toneStageActive || balance != 0) && !effectsSuppressed
        } catch (_: Exception) {}
    }

    @RequiresApi(Build.VERSION_CODES.P)
    private fun configureLimiter(limiter: DynamicsProcessing.Limiter, threshold: Float, postGainDb: Float) {
        limiter.isEnabled = true
        limiter.attackTime = 1f
        limiter.releaseTime = 60f
        limiter.ratio = 10f
        limiter.threshold = threshold
        limiter.postGain = postGainDb
    }

    /**
     * Multiband compression is what makes quiet detail audible without turning peaks into
     * clipping — the "density" half of clarity, and the whole point of the Night and Ultra
     * presets.
     *
     * The stage is switched on whenever the chain is, even with density at zero: it also
     * carries the make-up gain (see [applyDynamicsProcessing]). At ratio 1 the compressor
     * computes no gain change at all, so the band is a plain multiply — gaming mode keeps its
     * compression off without losing its boost.
     */
    @RequiresApi(Build.VERSION_CODES.P)
    private fun applyMbc(dp: DynamicsProcessing, makeUpDb: Float) {
        val density = Voicing.density(enhanceEnabled, gamingModeEnabled, preset)
        val mbc = dp.getMbcByChannelIndex(0)
        mbc.isEnabled = true
        for (i in 0 until MBC_BANDS) {
            val params = Voicing.mbcBand(i, density)
            val band = mbc.getBand(i)
            band.isEnabled = true
            band.cutoffFrequency = Voicing.MBC_CUTOFFS[i]
            band.attackTime = params.attackMs
            band.releaseTime = params.releaseMs
            band.ratio = params.ratio
            band.threshold = params.thresholdDb
            band.kneeWidth = params.kneeDb
            // Held fully open. A threshold expander is the blunt way to chase a noise floor:
            // it cannot tell hiss from a reverb tail or a quiet consonant, so it either does
            // nothing or audibly chews the ends off words — better to leave it out entirely.
            band.noiseGateThreshold = -100f
            band.expanderRatio = 1f
            band.preGain = 0f
            band.postGain = params.postGainDb + makeUpDb
            mbc.setBand(i, band)
        }
        dp.setMbcAllChannelsTo(mbc)
    }

    /** API < 28 path: same intent, coarser tools. */
    private fun applyLegacyChain(gains: FloatArray) {
        equalizer?.let { eq ->
            try {
                val bands = eq.numberOfBands.toInt()
                val range = eq.bandLevelRange           // [min, max] in mB
                for (b in 0 until bands) {
                    val centerHz = eq.getCenterFreq(b.toShort()) / 1000f   // mHz → Hz
                    val gainMb = (gainAtFrequency(gains, centerHz) * 100).roundToInt()
                    eq.setBandLevel(
                        b.toShort(),
                        gainMb.coerceIn(range[0].toInt(), range[1].toInt()).toShort()
                    )
                }
                eq.enabled = toneStageActive && !effectsSuppressed
            } catch (_: Exception) {}
        }

        bassBoost?.let { bb ->
            try {
                if (bb.strengthSupported) {
                    val scale = if (onSpeaker) 0.35f else 1f
                    bb.setStrength((toneLift * 8 * scale).roundToInt().coerceIn(0, 1000).toShort())
                }
                bb.enabled = enhanceEnabled && toneLift > 0 && !effectsSuppressed
            } catch (_: Exception) {}
        }
    }

    /** Nearest-band lookup so the legacy Equalizer follows the same curve. */
    private fun gainAtFrequency(gains: FloatArray, hz: Float): Float {
        val index = Voicing.EQ_CUTOFFS.indexOfFirst { hz <= it }
        return gains[if (index < 0) gains.lastIndex else index]
    }

    /**
     * Stereo depth / soundstage. Binaural mode is the good one and only applies to
     * headphones; on the speaker the transaural fallback stays gentle. How much depth is
     * shared with the software widener — see [Voicing.stereoDepth].
     */
    private fun applyVirtualizer() {
        val v = virtualizer ?: return
        try {
            val depth = Voicing.stereoDepth(
                enhanceEnabled, gamingModeEnabled, preset, toneLift, route,
                hardware.isSpatializerActive
            )
            val strength = (depth * 1000).roundToInt().coerceIn(0, 1000)
            if (strength == 0) {
                v.enabled = false
                return
            }
            if (onHeadphones) {
                try {
                    v.forceVirtualizationMode(Virtualizer.VIRTUALIZATION_MODE_BINAURAL)
                } catch (_: Exception) {}
            }
            if (v.strengthSupported) v.setStrength(strength.toShort())
            v.enabled = !effectsSuppressed
        } catch (_: Exception) {}
    }

    private fun restartAudioPlayback() {
        audioManager.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PAUSE))
        audioManager.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MEDIA_PAUSE))
        handler.postDelayed({
            audioManager.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PLAY))
            audioManager.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MEDIA_PLAY))
        }, 100)
    }

    // ──────────────────────────────────────────────────────────────────────────
    // Output device info — called on a timer from MainActivity
    // ──────────────────────────────────────────────────────────────────────────

    private enum class RouteChange { NONE, LOST, CHANGED }

    /**
     * Re-evaluates which transducer we are driving and re-voices the chain if it moved.
     *
     * Called both from the UI's polling loop and from the framework's own device callback,
     * because the route decides the entire gain budget and the service has to track it
     * whether or not anybody is looking at the app — a boot-started service that never
     * noticed the headphones would sit on the speaker's much smaller ceiling all day.
     */
    private fun refreshRoute(): RouteChange {
        val activeDevice = hardware.activeOutputDevice()

        if (activeDevice == null) {
            lastActiveDevice = null
            if (lastDeviceId == null) return RouteChange.NONE
            lastDeviceId = null
            onDeviceRemoved?.invoke()
            return RouteChange.LOST
        }

        if (activeDevice.id == lastDeviceId) return RouteChange.NONE
        lastDeviceId = activeDevice.id
        lastActiveDevice = activeDevice

        // Re-voice for the new output before the effects are rebuilt. The route decides the
        // entire gain budget and the codec decides the top-band trim, so both have to land
        // before applyAll().
        route = HardwareProfile.routeForDeviceType(activeDevice.type)
        codecTier = hardware.codecTier(activeDevice)

        // No playback kick here. A route change is exactly when the platform pauses players
        // (headphones unplugged → "becoming noisy"), and a PLAY key sent now would resume them
        // out of the new output. See kickPlaybackIfNeeded().
        setupEffects()
        applyAll()
        onHeadroomChanged?.invoke()
        emitCurrentDevice()

        return RouteChange.CHANGED
    }

    fun getOutputDeviceInfo(): String? = when (refreshRoute()) {
        RouteChange.LOST -> context.getString(R.string.no_device_detected)
        RouteChange.CHANGED -> lastActiveDevice?.let { buildDeviceInfoString(it) }
        RouteChange.NONE -> null
    }

    /**
     * Re-announces the current output. The service detects the route at construction, long
     * before any UI binds — without this the activity would sit waiting for a change that
     * already happened, and never show the profile bar for headphones already connected.
     */
    fun emitCurrentDevice() {
        val device = lastActiveDevice ?: return
        val profileKey = DeviceProfileManager(context)
            .profileKey(device.type, device.productName)
        val isBt = route == HardwareProfile.Route.BLUETOOTH ||
            route == HardwareProfile.Route.BLUETOOTH_LE
        onDeviceChanged?.invoke(profileKey, device.productName.toString(), isBt)
    }

    /** Description of the output in use right now, without waiting for it to change. */
    fun describeCurrentDevice(): String? = lastActiveDevice?.let { buildDeviceInfoString(it) }

    private fun buildDeviceInfoString(dev: AudioDeviceInfo): String {
        val codecHint = getCodecHint()
        val linkHint = hardware.linkCapability(dev)
        val samsungHint = if (isSamsungDevice) " [One UI]" else ""
        val latency = hardware.outputBurstLatencyMs

        val rows = mutableListOf<Pair<String, String>>()
        rows += context.getString(R.string.device_name_label) to
            ltr("${dev.productName ?: "—"}$samsungHint")
        rows += context.getString(R.string.device_type_label) to
            "${getDeviceType(dev.type)} ${ltr("(${dev.type})")}"
        rows += context.getString(R.string.device_id_label) to ltr(dev.id.toString())
        rows += context.getString(R.string.channels_label) to
            ltr(dev.channelCounts.joinToString().ifEmpty { "—" })
        rows += context.getString(R.string.encodings_label) to
            getEncodingNames(dev.encodings).ifEmpty { "—" }
        rows += context.getString(R.string.sample_rates_label) to
            ltr(dev.sampleRates.joinToString().let { if (it.isEmpty()) "—" else "$it Hz" })
        if (codecHint.isNotEmpty()) {
            rows += context.getString(R.string.codec_label) to ltr(codecHint)
        }
        if (linkHint.isNotEmpty()) {
            rows += context.getString(R.string.link_label) to ltr(linkHint)
        }
        if (latency > 0f) {
            rows += context.getString(R.string.latency_label) to
                context.getString(R.string.latency_local_format, Format.ms(latency))
        }
        rows += context.getString(R.string.headroom_label) to headroomSummary()

        // One row per line, label then value — no column padding. Arabic has no monospace
        // face, so the glyphs are proportional however the font is declared and any attempt
        // to align columns by counting characters just produces a ragged edge.
        return rows.joinToString("\n") { (label, value) -> "$label $value" }
    }

    private fun getEncodingNames(formats: IntArray): String = formats.joinToString {
        ENCODING_NAMES[it]?.let(::ltr) ?: context.getString(R.string.format_unknown)
    }

    /** Why the ceiling is the number it is — limiter present, thermally cut, or uncapped path. */
    fun headroomQualifier(): String = when {
        !limiterAvailable -> context.getString(R.string.headroom_unlimited_path)
        isThermallyLimited -> context.getString(R.string.headroom_thermal)
        else -> context.getString(R.string.headroom_limited)
    }

    /** "+12.0 dB · peak-limited" — what the current route actually allows, and why. */
    fun headroomSummary(): String =
        context.getString(R.string.headroom_format, Format.db(gainCeilingDb), headroomQualifier())

    /** See [Format] for why every number and every Latin run goes through it. */
    private fun ltr(value: String): String = Format.ltr(value)

    private fun getCodecHint(): String = when (codecTier) {
        HardwareProfile.CodecTier.LDAC_HIRES -> context.getString(R.string.codec_ldac_hires)
        HardwareProfile.CodecTier.LDAC -> context.getString(R.string.codec_ldac)
        HardwareProfile.CodecTier.APTX_ADAPTIVE -> context.getString(R.string.codec_aptx_adaptive)
        HardwareProfile.CodecTier.LE_LC3 -> context.getString(R.string.codec_le_lc3)
        HardwareProfile.CodecTier.HIRES_PCM -> context.getString(R.string.codec_hires_pcm)
        HardwareProfile.CodecTier.A2DP_STANDARD -> context.getString(R.string.codec_a2dp_standard)
        HardwareProfile.CodecTier.UNKNOWN -> ""
    }

    fun getDeviceSummary(): String {
        val parts = hardware.summaryParts().toMutableList()
        parts.add(context.getString(
            R.string.engine_label,
            ltr(if (limiterAvailable) "DynamicsProcessing" else "Equalizer")
        ))
        // Headroom deliberately omitted — the device table below already has its own row
        // for it, and repeating it in the banner just made the card say it twice.
        // Auto-detect each part's own direction — the list mixes Latin chip names with
        // labels that are Arabic in the Arabic translation, and isolating every one keeps them in the order written.
        return parts.joinToString(" · ") { Format.auto(it) }
    }

    private fun getDeviceType(type: Int): String = when (type) {
        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> context.getString(R.string.device_bluetooth)
        AudioDeviceInfo.TYPE_BLE_HEADSET,
        AudioDeviceInfo.TYPE_BLE_SPEAKER,
        AudioDeviceInfo.TYPE_BLE_BROADCAST -> context.getString(R.string.device_ble_audio)
        AudioDeviceInfo.TYPE_HEARING_AID -> context.getString(R.string.device_hearing_aid)
        AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
        AudioDeviceInfo.TYPE_WIRED_HEADSET -> context.getString(R.string.device_wired_headphones)
        AudioDeviceInfo.TYPE_USB_DEVICE,
        AudioDeviceInfo.TYPE_USB_HEADSET,
        AudioDeviceInfo.TYPE_USB_ACCESSORY -> context.getString(R.string.device_usb_audio)
        AudioDeviceInfo.TYPE_HDMI,
        AudioDeviceInfo.TYPE_HDMI_ARC,
        AudioDeviceInfo.TYPE_HDMI_EARC -> context.getString(R.string.device_hdmi)
        AudioDeviceInfo.TYPE_LINE_ANALOG,
        AudioDeviceInfo.TYPE_LINE_DIGITAL,
        AudioDeviceInfo.TYPE_AUX_LINE,
        AudioDeviceInfo.TYPE_DOCK -> context.getString(R.string.device_line_out)
        AudioDeviceInfo.TYPE_BUILTIN_SPEAKER,
        AudioDeviceInfo.TYPE_BUILTIN_SPEAKER_SAFE -> context.getString(R.string.device_speaker)
        AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> context.getString(R.string.device_earpiece)
        else -> context.getString(R.string.device_unknown)
    }

    /**
     * The single most useful thing to tell the user about the current state, or null when
     * nothing needs saying. Ordered by how much it is costing them right now.
     */
    fun advisoryNote(): String? = when {
        isThermallyLimited -> context.getString(R.string.hardware_thermal_warning)
        gamingModeEnabled -> context.getString(R.string.gaming_mode_active)
        codecTier == HardwareProfile.CodecTier.A2DP_STANDARD ->
            context.getString(R.string.codec_standard_note)
        hardware.hasMultipleBluetoothOutputs() ->
            context.getString(R.string.hardware_multipoint_note)
        hardware.isSpatializerActive -> context.getString(R.string.hardware_spatializer_note)
        else -> null
    }

    fun release() {
        handler.removeCallbacksAndMessages(null)
        try {
            audioManager.unregisterAudioDeviceCallback(deviceCallback)
        } catch (_: Exception) {}
        hardware.stopThermalMonitoring()
        releaseEffects()
    }
}
