package com.example.boostx

import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.core.content.edit

class QuickBoostTileService : TileService() {

    override fun onTileAdded() = refreshTile()
    override fun onStartListening() = refreshTile()

    override fun onClick() {
        val prefs = getSharedPreferences(AudioBoostService.PREFS, MODE_PRIVATE)
        val currentBoost = prefs.getFloat(AudioBoostService.KEY_BOOST, 0f)

        val nextBoost = if (currentBoost > 0f) 0f else AudioController.BOOST_ON

        // Written first, so a service started fresh by this click restores the new value too.
        prefs.edit { putFloat(AudioBoostService.KEY_BOOST, nextBoost) }
        try {
            ContextCompat.startForegroundService(
                this,
                Intent(this, AudioBoostService::class.java)
                    .putExtra(AudioBoostService.EXTRA_BOOST, nextBoost)
            )
        } catch (e: Exception) {
            Log.w("BoostX/Tile", "could not start the engine from the tile", e)
        }

        refreshTile()
    }

    private fun refreshTile() {
        val prefs = getSharedPreferences(AudioBoostService.PREFS, MODE_PRIVATE)
        val boost = prefs.getFloat(AudioBoostService.KEY_BOOST, 0f)
        val enhance = prefs.getBoolean(AudioBoostService.KEY_ENHANCE, false)
        qsTile?.apply {
            state = if (boost > 0f || enhance) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
            label = getString(R.string.app_name)
            // Tile subtitles arrived in Android 10; before it the label is all there is.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                subtitle = when {
                    boost > 0f -> getString(R.string.boost_label)
                    enhance -> getString(R.string.tile_enhance_only)
                    else -> getString(R.string.tile_off)
                }
            }
            updateTile()
        }
    }
}
