// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 Inversa

package tr.inversa.boxtordp

import android.os.Handler
import android.os.Looper
import android.view.KeyEvent

/**
 * Shared by the activity (normal key dispatch) and [KeyCaptureService] (keys Android would swallow).
 * Keys travel as Linux evdev scan codes; Windows applies the keyboard layout.
 */
object KeyForwarder {
    /** Native session handle, 0 when there is no session. */
    @Volatile
    var handle = 0L

    /** True while the session activity is resumed and has window focus. Set on the main thread. */
    @Volatile
    var sessionInFront = false
        set(value) {
            field = value
            KeyCaptureService.setFiltering(value)
        }

    @Volatile
    var logKeys = false

    /**
     * True while the session bar is on screen. Keys then belong to Android again, so that the bar
     * can be walked with the D-pad; nothing is sent to Windows until it closes.
     */
    @Volatile
    var barVisible = false

    /** Called on the main thread when the session bar combination is completed. */
    @Volatile
    var onSessionBarRequested: (() -> Unit)? = null

    /** evdev codes currently held down on the Windows side */
    private val pressed = HashSet<Int>()

    // Typematic repeat is the client's job in RDP. Keys taken by the accessibility filter never get
    // Android's own repeats, so repeats are always generated here (and Android's are dropped) to keep
    // both paths identical. Values match the Windows defaults closely.
    private const val REPEAT_DELAY_MS = 450L
    private const val REPEAT_INTERVAL_MS = 33L
    private val handler = Handler(Looper.getMainLooper())
    private var repeatingCode = 0
    private val repeater = object : Runnable {
        override fun run() {
            val h = handle
            val code = repeatingCode
            if (h == 0L || code == 0 || !sessionInFront) {
                repeatingCode = 0
                return
            }
            Native.nativeKey(h, true, true, code)
            handler.postDelayed(this, REPEAT_INTERVAL_MS)
        }
    }

    /** evdev codes of modifier and lock keys, which do not repeat */
    private val noRepeat = setOf(29, 97, 42, 54, 56, 100, 125, 126, 58, 69, 70)

    private fun startRepeat(code: Int) {
        handler.removeCallbacks(repeater)
        repeatingCode = 0
        if (code in noRepeat) return
        repeatingCode = code
        handler.postDelayed(repeater, REPEAT_DELAY_MS)
    }

    private fun stopRepeat(code: Int) {
        if (code == 0 || repeatingCode == code) {
            handler.removeCallbacks(repeater)
            repeatingCode = 0
        }
    }

    private const val SCAN_ESC = 1

    /** Keys that stay with Android even during a session. */
    private fun staysLocal(event: KeyEvent): Boolean = when (event.keyCode) {
        KeyEvent.KEYCODE_BACK -> event.scanCode != SCAN_ESC // remote control BACK; a keyboard's Esc goes to Windows
        KeyEvent.KEYCODE_HOME,
        KeyEvent.KEYCODE_POWER,
        KeyEvent.KEYCODE_SLEEP,
        KeyEvent.KEYCODE_WAKEUP,
        KeyEvent.KEYCODE_VOLUME_UP,
        KeyEvent.KEYCODE_VOLUME_DOWN,
        KeyEvent.KEYCODE_VOLUME_MUTE,
        KeyEvent.KEYCODE_TV_POWER,
        // The session bar's way in without a keyboard. It has to be caught here as well as in the
        // activity: with the accessibility filter on, this path sees the key first and would send
        // it to Windows - which has no use for it - before the activity ever heard of it.
        KeyEvent.KEYCODE_MENU,
        KeyEvent.KEYCODE_TV_INPUT -> true
        else -> false
    }

    /** @return true if the key went to Windows and must not be processed by Android. */
    fun forward(event: KeyEvent, source: String): Boolean {
        val h = handle
        // never look at keys typed into other apps, not even for the debug log
        if (h == 0L || !sessionInFront) return false

        // While the bar is up, returning false hands the key back to normal dispatch - which is
        // exactly what the accessibility filter does with a key it does not consume - so the bar
        // gets its D-pad events without the service having to be switched off and on again.
        if (barVisible) return false

        if (logKeys) {
            Native.nativeLog(
                "RdpKey",
                "$source action=${event.action} keyCode=${KeyEvent.keyCodeToString(event.keyCode)} " +
                        "scanCode=${event.scanCode} meta=0x${Integer.toHexString(event.metaState)} " +
                        "flags=0x${Integer.toHexString(event.flags)} repeat=${event.repeatCount} " +
                        "device=${event.device?.name}"
            )
        }

        if (staysLocal(event)) return false
        if (event.scanCode <= 0 || event.action == KeyEvent.ACTION_MULTIPLE) return false

        val down = event.action == KeyEvent.ACTION_DOWN

        // Android sends a synthetic "canceled" UP for modifiers it wants for itself (seen for Alt on
        // Google TV ~140 ms after the DOWN, while the key is still held). Passing it on would release
        // Alt in Windows and turn Alt+Tab into a plain Tab. The real UP follows when the key is let go.
        if (!down && (event.flags and KeyEvent.FLAG_CANCELED) != 0) return true

        // Android's own repeats (normal dispatch path only): ours are already running
        if (down && event.repeatCount > 0) return true

        // The bar's combination is watched here, where both key paths meet. Both keys still go to
        // Windows: right Ctrl and right Shift are ordinary modifiers and stealing them would break
        // every shortcut made with the right hand.
        trackSessionBarCombo(down, event.scanCode)

        val sent = Native.nativeKey(h, down, false, event.scanCode)
        if (sent) {
            synchronized(pressed) { if (down) pressed.add(event.scanCode) else pressed.remove(event.scanCode) }
            handler.post { if (down) startRepeat(event.scanCode) else stopRepeat(event.scanCode) }
        }
        return sent
    }

    // ------------------------------------------------------------------ session bar combination

    // Right Ctrl + Right Shift, released without anything having been pressed in between. The
    // "nothing in between" part is what keeps right-handed Ctrl+Shift+arrow, Ctrl+Shift+Esc and
    // friends working: those spoil the combination and only travel to Windows.
    private const val SCAN_RIGHT_CTRL = 97
    private const val SCAN_RIGHT_SHIFT = 54
    private const val BOTH = 3

    private var comboHeld = 0
    private var comboSpoiled = false

    private fun trackSessionBarCombo(down: Boolean, code: Int) {
        val bit = when (code) {
            SCAN_RIGHT_CTRL -> 1
            SCAN_RIGHT_SHIFT -> 2
            else -> 0
        }

        if (bit == 0) {
            if (down && comboHeld != 0) comboSpoiled = true
            return
        }

        if (down) {
            comboHeld = comboHeld or bit
            return
        }

        val complete = comboHeld == BOTH && !comboSpoiled
        comboHeld = comboHeld and bit.inv()
        if (comboHeld == 0) comboSpoiled = false
        if (complete) {
            comboSpoiled = true // the key still held must not fire the bar a second time
            handler.post { onSessionBarRequested?.invoke() }
        }
    }

    /** The bar closed, or the session went away: start watching for the combination from scratch. */
    fun resetCombo() {
        comboHeld = 0
        comboSpoiled = false
    }

    /** Presses and releases Ctrl+Alt+Del in Windows. Used by the session bar. */
    fun sendCtrlAltDel() {
        val h = handle
        if (h == 0L) return
        val sequence = intArrayOf(29, 56, 111) // left Ctrl, left Alt, Delete
        for (code in sequence) Native.nativeKey(h, true, false, code)
        for (code in sequence.reversedArray()) Native.nativeKey(h, false, false, code)
    }

    /** Releases everything still held in Windows, e.g. when the session loses focus mid-shortcut. */
    fun releaseAll() {
        val h = handle
        handler.post { stopRepeat(0) }
        resetCombo()
        val keys = synchronized(pressed) { pressed.toList().also { pressed.clear() } }
        if (h == 0L) return
        for (code in keys) Native.nativeKey(h, false, false, code)
    }
}
