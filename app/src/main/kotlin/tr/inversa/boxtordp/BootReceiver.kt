// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 Inversa

package tr.inversa.boxtordp

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Settings

/**
 * Starts the box into its session (TASARIM.md 7, Aşama 1).
 *
 * Does nothing unless a connection is marked "connect on startup", so on a phone or tablet, where
 * nobody sets that, it stays out of the way.
 *
 * The receiver goes through [MainActivity] rather than straight to the session, so there is one
 * place that decides what "connect on startup" means, and so a box with no startup profile set
 * simply lands on the connection list.
 *
 * Android does not let an app in the background put an activity on screen. Receiving
 * BOOT_COMPLETED normally comes with a short exemption that covers exactly this, but that is not
 * something to rely on silently: if the start is refused, the settings screen says so and gives
 * the adb line that grants the overlay permission, which lifts the restriction for good. Nothing
 * here retries or works around it - a box that cannot start itself is a box whose owner needs to
 * be told, not one that should keep trying.
 */
class BootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action !in BOOT_ACTIONS) return

        val profile = ProfileStore.startupProfile(context)
        if (profile == null || !profile.isUsable()) {
            Native.nativeLog(TAG, "boot: no startup connection set, staying out of the way")
            BootLog.record(context, BootLog.Outcome.NO_PROFILE)
            return
        }

        val start = Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            .putExtra(MainActivity.EXTRA_FROM_BOOT, true)

        try {
            context.startActivity(start)
            Native.nativeLog(TAG, "boot: starting into '${profile.label()}'")
            // not STARTED: Android drops a refused background start without saying so, and
            // MainActivity is the only thing that can prove it really came up
            BootLog.record(context, BootLog.Outcome.ATTEMPTED, profile.label())
        } catch (e: Exception) {
            Native.nativeLog(
                TAG,
                "boot: Android refused the start (${e.javaClass.simpleName}: ${e.message}). " +
                        "Grant it once with: adb shell appops set ${context.packageName} SYSTEM_ALERT_WINDOW allow"
            )
            BootLog.record(context, BootLog.Outcome.REFUSED, e.javaClass.simpleName)
        }
    }

    companion object {
        private const val TAG = "BoxToRDP"

        private val BOOT_ACTIONS = setOf(
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_LOCKED_BOOT_COMPLETED,
            "android.intent.action.QUICKBOOT_POWERON",
        )

        /**
         * Whether Android will certainly let the app show a screen from the background. False only
         * means "not guaranteed": the boot exemption often works without this, which is why the
         * settings screen words it as something to try rather than something to fix first.
         */
        fun canStartFromBackground(context: Context): Boolean =
            Build.VERSION.SDK_INT < Build.VERSION_CODES.Q || Settings.canDrawOverlays(context)
    }
}
