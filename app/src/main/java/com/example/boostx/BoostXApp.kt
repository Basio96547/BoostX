package com.example.boostx

import android.app.Application

/** Runs before the activity, the services, the tile and the boot receiver read any setting. */
class BoostXApp : Application() {
    override fun onCreate() {
        super.onCreate()
        LegacyPrefs.migrate(getSharedPreferences(AudioBoostService.PREFS, MODE_PRIVATE))
    }
}
