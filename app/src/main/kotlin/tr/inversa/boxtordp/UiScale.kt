// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 Inversa

package tr.inversa.boxtordp

import android.app.Activity
import android.content.Context
import android.content.res.Configuration
import android.os.Build
import android.view.InputDevice
import android.view.View
import android.view.ViewGroup
import android.widget.EditText

/**
 * Size of our own screens: the connection list, the editor, settings and the session bar.
 * Never the Windows desktop, which is drawn pixel for pixel.
 *
 * A TV box reports itself as a TV and Android sizes everything to be read from three metres
 * (on a 1080p box typically twice the size of a desktop). That is right with a remote on the
 * sofa and far too big on a monitor at arm's length, which is how this app is mostly used.
 *
 * The layouts stay the same in both modes. Instead, each of our activities runs with a lower
 * density than the box's own, so every dp and sp shrinks together. The D-pad keeps working in
 * both modes, so a wrong choice never leaves anyone stuck.
 *
 * The scale is a percentage of whatever density the box reports, not an absolute dpi, because
 * that is the one number that differs between boxes.
 */
object UiScale {

    const val DESK = "desk"
    const val TV = "tv"

    /** Offered in Settings. 100 is the box's own size. */
    val CHOICES = listOf(50, 60, 70, 80, 90, 100)

    /** Desk 60% was picked by eye on the 0.34 trial (TASARIM.md 6n) and approved by the owner. */
    fun defaultFor(mode: String): Int = if (mode == DESK) 60 else 100

    /** The percentage in force. Until the first-run question is answered: the box's own size. */
    fun percent(context: Context): Int {
        ProfileStore.profiles(context)
        val stored = ProfileStore.uiScale
        return if (stored in CHOICES) stored else defaultFor(ProfileStore.uiMode)
    }

    /**
     * Call from each of our activities' attachBaseContext, after super. Overrides only the
     * density (and the screen size in dp that follows from it); everything else, font scale
     * included, stays as the system has it.
     *
     * [UiModeActivity] does not call this: the question is asked at the box's own size, which is
     * readable from the sofa and from the desk alike.
     */
    fun attach(activity: Activity, base: Context) {
        val pct = percent(base)
        if (pct == 100) return
        val sys = base.resources.configuration
        val override = Configuration().apply {
            densityDpi = sys.densityDpi * pct / 100
            if (sys.screenWidthDp > 0) screenWidthDp = sys.screenWidthDp * 100 / pct
            if (sys.screenHeightDp > 0) screenHeightDp = sys.screenHeightDp * 100 / pct
            if (sys.smallestScreenWidthDp > 0) smallestScreenWidthDp = sys.smallestScreenWidthDp * 100 / pct
        }
        activity.applyOverrideConfiguration(override)
    }

    /** One log line per process start, so a trial log says what the screens looked like. */
    fun describe(context: Context): String {
        val sys = context.applicationContext.resources.configuration
        val pct = percent(context)
        return "ui mode='${ProfileStore.uiMode.ifEmpty { "unset" }}' scale=$pct% " +
            "density ${sys.densityDpi} -> ${sys.densityDpi * pct / 100} dpi, " +
            "screen ${sys.screenWidthDp}x${sys.screenHeightDp} dp, " +
            "mouse=${mouseConnected()} keyboard=${keyboardConnected()}, devices: " +
            externalDevices().joinToString { d ->
                val kinds = buildList {
                    if (d.supportsSource(InputDevice.SOURCE_MOUSE)) add("mouse")
                    if (d.keyboardType == InputDevice.KEYBOARD_TYPE_ALPHABETIC) add("typing")
                    else if (d.supportsSource(InputDevice.SOURCE_KEYBOARD)) add("keys")
                }
                "'${d.name}' (${kinds.joinToString("+").ifEmpty { "other" }})"
            }.ifEmpty { "none" }
    }

    /**
     * At a desk the text is typed on a real keyboard, and Android's on-screen keyboard only covers
     * half the panel (0.35, sahibi scrcpy ile gördü: scrcpy's keys do not count as a hardware
     * keyboard, and some Google TV builds show it next to a USB keyboard as well). So in desk mode
     * our text fields never open it. Typing still works: hardware keys go to the focused field
     * whether or not the on-screen keyboard is up. Not answered yet counts as TV.
     */
    fun softKeyboard(context: Context): Boolean {
        ProfileStore.profiles(context)
        return when (ProfileStore.softKeyboard) {
            KEYBOARD_SHOW -> true
            KEYBOARD_HIDE -> false
            else -> ProfileStore.uiMode != DESK
        }
    }

    /**
     * The on-screen keyboard setting (0.44, sahibinin isteği): by use ([softKeyboard]'s default),
     * always or never. Only our own screens; Windows is typed into with a real keyboard. Changed in
     * Settings and with the keyboard button in the menu bar.
     */
    const val KEYBOARD_AUTO = ""
    const val KEYBOARD_SHOW = "show"
    const val KEYBOARD_HIDE = "hide"

    /** TV mode (or not answered yet): the remote is what the screens are used with. */
    fun tvMode(context: Context): Boolean {
        ProfileStore.profiles(context)
        return ProfileStore.uiMode != DESK
    }

    /** Applies [softKeyboard] to every text field under [root]. */
    fun applyKeyboard(root: View) {
        val show = softKeyboard(root.context)
        fun walk(v: View) {
            if (v is EditText) v.showSoftInputOnFocus = show
            if (v is ViewGroup) for (i in 0 until v.childCount) walk(v.getChildAt(i))
        }
        walk(root)
    }

    /**
     * What to pre-select on the first-run question. Only a hint: the remote is always there
     * as well, so the question is asked anyway.
     */
    fun guessMode(): String = if (mouseConnected() || keyboardConnected()) DESK else TV

    private fun mouseConnected(): Boolean = externalDevices().any {
        it.supportsSource(InputDevice.SOURCE_MOUSE)
    }

    /** A real typing keyboard. A remote is a keyboard to Android too, but not an alphabetic one. */
    private fun keyboardConnected(): Boolean = externalDevices().any {
        it.supportsSource(InputDevice.SOURCE_KEYBOARD) &&
            it.keyboardType == InputDevice.KEYBOARD_TYPE_ALPHABETIC
    }

    private fun externalDevices(): List<InputDevice> =
        InputDevice.getDeviceIds().toList().mapNotNull { InputDevice.getDevice(it) }.filter {
            !it.isVirtual && (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q || it.isExternal)
        }
}
