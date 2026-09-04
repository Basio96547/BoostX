package com.example.boostx.capture

import android.Manifest
import android.app.AppOpsManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Process
import androidx.core.content.ContextCompat

/**
 * The one-time host-side setup that system-wide capture depends on, and how to tell whether it
 * has been done.
 *
 * None of these can be granted by the app itself, and that is the honest cost of processing
 * other apps' audio without root. All three survive a reboot, so this is once per device.
 *
 *  - **`android.permission.DUMP`** — needed to read the audio service dump and learn each
 *    playing app's session id. Its protection level carries the `development` flag, which is
 *    the specific reason `pm grant` can hand it to a normal app over ADB.
 *  - **`PROJECT_MEDIA` app-op** — pre-approves MediaProjection. Without it Android 14+ puts a
 *    consent dialog in front of *every* start, which for a background audio service is not a
 *    prompt so much as a wall.
 *
 * `SYSTEM_ALERT_WINDOW` used to be asked for here as well, copied from the upstream project
 * that inspired this. It is not needed: that project uses it to restart capture from the
 * background, whereas here the session is always started from the activity, in the foreground.
 * It was also refused — One UI leaves the op at `default` no matter what `appops set` says — so
 * it was asking the user to run a command that did nothing for a capability nothing used.
 */
internal object ShellSetup {

    /** App-op name for MediaProjection consent. Not in the public constants. */
    private const val OP_PROJECT_MEDIA = "android:project_media"

    data class State(
        val hasDump: Boolean,
        val hasProjectMedia: Boolean
    ) {
        val isComplete: Boolean get() = hasDump && hasProjectMedia
    }

    fun state(context: Context): State = State(
        hasDump = ContextCompat.checkSelfPermission(context, Manifest.permission.DUMP) ==
            PackageManager.PERMISSION_GRANTED,
        hasProjectMedia = isAppOpAllowed(context, OP_PROJECT_MEDIA)
    )

    /**
     * The exact commands to run, ready to be copied to a clipboard.
     *
     * Written as bare `pm`/`appops` calls rather than `adb shell ...` so the same block works
     * both from a computer and from an on-device shell such as Shizuku, where the `adb shell`
     * prefix would be wrong.
     */
    fun setupCommands(context: Context): String {
        val pkg = context.packageName
        return buildString {
            appendLine("pm grant $pkg android.permission.DUMP")
            append("appops set $pkg PROJECT_MEDIA allow")
        }
    }

    private fun isAppOpAllowed(context: Context, op: String): Boolean {
        val manager = context.getSystemService(Context.APP_OPS_SERVICE) as? AppOpsManager
            ?: return false
        return try {
            val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                manager.unsafeCheckOpNoThrow(op, Process.myUid(), context.packageName)
            } else {
                @Suppress("DEPRECATION")
                manager.checkOpNoThrow(op, Process.myUid(), context.packageName)
            }
            mode == AppOpsManager.MODE_ALLOWED
        } catch (_: Exception) {
            // An unknown op name throws on some ROMs. Treat that as "not set up" rather than
            // letting the whole settings screen fall over.
            false
        }
    }
}
