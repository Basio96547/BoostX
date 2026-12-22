package com.example.boostx

import android.content.SharedPreferences
import androidx.core.content.edit

/**
 * One-time upgrade of settings saved by the 1.0 app, which kept boost on a 0–100 scale in the
 * same preferences file. [AudioController.migrateBoost] cannot tell a saved 10 (10 %) from
 * today's 10 (full boost), so the whole file is recognised and rescaled once instead.
 */
object LegacyPrefs {
    private const val KEY_VOLUME = "volume_value"

    /** Everything 1.0 ever wrote. Any other key means a newer build has saved since. */
    private val KEYS_1_0 = setOf(AudioBoostService.KEY_BOOST, KEY_VOLUME, "gradual_boost", "boot_start")

    /** True when the file holds 1.0 data only. */
    fun isFrom10(keys: Set<String>): Boolean = KEY_VOLUME in keys && KEYS_1_0.containsAll(keys)

    fun migrate(prefs: SharedPreferences) {
        if (!isFrom10(prefs.all.keys)) return
        val boost = prefs.getFloat(AudioBoostService.KEY_BOOST, 0f)
        prefs.edit {
            putFloat(AudioBoostService.KEY_BOOST, boost / 10f)
            // Removing the marker is what makes this run once.
            remove(KEY_VOLUME)
        }
    }
}
