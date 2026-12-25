package com.example.boostx

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.content.ContextCompat

/**
 * Starts the engine at boot when the user asked for it.
 *
 * Listens for `BOOT_COMPLETED` and for the `QUICKBOOT_POWERON` some vendors (HTC and others) send
 * instead after a fast boot. The latter is not a protected broadcast, so the receiver must stay
 * unexported: the system can still reach it, another installed app cannot fire it.
 */
class BootReceiver : BroadcastReceiver() {
    private companion object {
        const val ACTION_QUICKBOOT_POWERON = "android.intent.action.QUICKBOOT_POWERON"
    }

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED &&
            intent.action != ACTION_QUICKBOOT_POWERON
        ) return

        val prefs = context.getSharedPreferences(AudioBoostService.PREFS, Context.MODE_PRIVATE)
        val bootStart = prefs.getBoolean(AudioBoostService.KEY_BOOT_START, false)
        val boostLevel = prefs.getFloat(AudioBoostService.KEY_BOOST, 0f)
        val enhance = prefs.getBoolean(AudioBoostService.KEY_ENHANCE, false)
        val callBoost = prefs.getBoolean(AudioBoostService.KEY_CALL_BOOST, false)

        // Enhancement or call-boost alone are worth starting for — both work at zero media boost.
        if (!bootStart || (boostLevel <= 0f && !enhance && !callBoost)) return

        // No extras: the service restores every saved setting itself on its first start, and
        // never touches the system volume.
        try {
            ContextCompat.startForegroundService(context, Intent(context, AudioBoostService::class.java))
        } catch (e: Exception) {
            // ForegroundServiceStartNotAllowedException and friends: a refused start must not
            // crash the app at boot.
            Log.w("BoostX/Boot", "could not start the engine at boot", e)
        }
    }
}
