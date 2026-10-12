package com.example.boostx

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

/**
 * Starts the engine at boot when the user asked for it.
 *
 * Listens for `BOOT_COMPLETED` alone. It is a protected broadcast only the system can send, which
 * is what lets the receiver stay unexported; the HTC-era `QUICKBOOT_POWERON` it used to accept as
 * well is not protected, so any installed app could fire it and start the engine at will.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return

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
            context.startForegroundService(Intent(context, AudioBoostService::class.java))
        } catch (e: Exception) {
            // ForegroundServiceStartNotAllowedException and friends: a refused start must not
            // crash the app at boot.
            Log.w("BoostX/Boot", "could not start the engine at boot", e)
        }
    }
}
