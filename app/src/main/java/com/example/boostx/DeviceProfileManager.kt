package com.example.boostx

import android.content.Context
import android.media.AudioDeviceInfo
import androidx.core.content.edit

class DeviceProfileManager(context: Context) {

    private val prefs = context.getSharedPreferences("BoostXDeviceProfiles", Context.MODE_PRIVATE)

    /**
     * Every output device gets its own tuning — headphones and speakers want different curves.
     *
     * Volume is deliberately not part of it. Android already remembers the media volume per
     * output device, and a profile that set it as well would fight the system's own memory every
     * time the device connected. Older builds stored a `_volume` key; it is simply ignored.
     */
    data class Profile(
        val boostLevel: Float,
        val preset: AudioController.Preset,
        val enhance: Boolean,
        val features: Set<Feature>
    )

    fun profileKey(deviceType: Int, productName: CharSequence?): String {
        val typeLabel = when (deviceType) {
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "bt"
            AudioDeviceInfo.TYPE_WIRED_HEADPHONES, AudioDeviceInfo.TYPE_WIRED_HEADSET -> "wired"
            AudioDeviceInfo.TYPE_USB_DEVICE, AudioDeviceInfo.TYPE_USB_HEADSET -> "usb"
            AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "speaker"
            else -> "other"
        }
        val name = (productName ?: "unknown").toString().replace(" ", "_").lowercase()
        return "${typeLabel}_${name}"
    }

    fun save(key: String, profile: Profile) {
        prefs.edit {
            putFloat("${key}_boost", profile.boostLevel)
            putString("${key}_preset", profile.preset.key)
            putBoolean("${key}_enhance", profile.enhance)
            for (feature in Feature.entries) putBoolean("${key}_${feature.key}", feature in profile.features)
        }
    }

    fun load(key: String): Profile? {
        if (!has(key)) return null
        return Profile(
            // Profiles saved by the oldest builds stored boost as an Int.
            boostLevel = legacySafeBoost(key),
            preset = AudioController.Preset.fromKey(prefs.getString("${key}_preset", null)),
            enhance = prefs.getBoolean("${key}_enhance", false),
            features = Feature.load(prefs, "${key}_")
        )
    }

    fun has(key: String): Boolean = prefs.contains("${key}_boost")

    private fun legacySafeBoost(key: String): Float = try {
        AudioController.migrateBoost(prefs.getFloat("${key}_boost", 0f))
    } catch (_: ClassCastException) {
        AudioController.migrateBoost(prefs.getInt("${key}_boost", 0).toFloat())
    }
}
