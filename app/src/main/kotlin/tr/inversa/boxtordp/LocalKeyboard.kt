// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 Inversa

package tr.inversa.boxtordp

import android.content.Context
import android.view.KeyEvent
import java.util.Locale

/**
 * The layout of a physical keyboard when typing into *our* text fields - connection names,
 * addresses, passwords. Never the Windows session: there the key's position goes to Windows as a
 * scan code and Windows applies the connection's own layout (CLAUDE.md, klavye).
 *
 * Android decides the physical layout itself, from a setting only the system can change. On the
 * box a plugged-in keyboard came up as English (0.37, sahibi gördü), so "ş" typed a ";". Ordinary
 * apps cannot set that layout, so we turn the key's position (the evdev scan code) into the
 * character ourselves, the same way the session does for Windows.
 *
 * Only character keys are translated. Everything else - Enter, Backspace, arrows, Tab, the
 * numeric keypad, Ctrl shortcuts - is left to Android.
 */
object LocalKeyboard {

    const val AUTO = "auto"
    const val TR_Q = "trq"
    const val US = "us"
    /** Whatever Android has set for the keyboard; no translation. */
    const val SYSTEM = "system"

    private val TR: Locale = Locale.forLanguageTag("tr-TR")

    /** scan code -> normal, shift, AltGr. Letters get their shifted form from the locale. */
    private class Key(val normal: Char, val shift: Char? = null, val altGr: Char? = null)

    private val TR_Q_KEYS: Map<Int, Key> = mapOf(
        41 to Key('"', 'é', '<'),
        2 to Key('1', '!', '>'), 3 to Key('2', '\'', '£'), 4 to Key('3', '^', '#'),
        5 to Key('4', '+', '$'), 6 to Key('5', '%', '½'), 7 to Key('6', '&'),
        8 to Key('7', '/', '{'), 9 to Key('8', '(', '['), 10 to Key('9', ')', ']'),
        11 to Key('0', '=', '}'), 12 to Key('*', '?', '\\'), 13 to Key('-', '_', '|'),
        16 to Key('q', altGr = '@'), 17 to Key('w'), 18 to Key('e', altGr = '€'), 19 to Key('r'),
        20 to Key('t', altGr = '₺'), 21 to Key('y'), 22 to Key('u'), 23 to Key('ı'), 24 to Key('o'),
        25 to Key('p'), 26 to Key('ğ', altGr = '¨'), 27 to Key('ü', altGr = '~'),
        30 to Key('a', altGr = 'æ'), 31 to Key('s', altGr = 'ß'), 32 to Key('d'), 33 to Key('f'),
        34 to Key('g'), 35 to Key('h'), 36 to Key('j'), 37 to Key('k'), 38 to Key('l'),
        39 to Key('ş', altGr = '´'), 40 to Key('i'), 43 to Key(',', ';', '`'),
        86 to Key('<', '>', '|'),
        44 to Key('z'), 45 to Key('x'), 46 to Key('c'), 47 to Key('v'), 48 to Key('b'),
        49 to Key('n'), 50 to Key('m'), 51 to Key('ö'), 52 to Key('ç'), 53 to Key('.', ':'),
        57 to Key(' ', ' '),
    )

    private val US_KEYS: Map<Int, Key> = mapOf(
        41 to Key('`', '~'),
        2 to Key('1', '!'), 3 to Key('2', '@'), 4 to Key('3', '#'), 5 to Key('4', '$'),
        6 to Key('5', '%'), 7 to Key('6', '^'), 8 to Key('7', '&'), 9 to Key('8', '*'),
        10 to Key('9', '('), 11 to Key('0', ')'), 12 to Key('-', '_'), 13 to Key('=', '+'),
        16 to Key('q'), 17 to Key('w'), 18 to Key('e'), 19 to Key('r'), 20 to Key('t'),
        21 to Key('y'), 22 to Key('u'), 23 to Key('i'), 24 to Key('o'), 25 to Key('p'),
        26 to Key('[', '{'), 27 to Key(']', '}'),
        30 to Key('a'), 31 to Key('s'), 32 to Key('d'), 33 to Key('f'), 34 to Key('g'),
        35 to Key('h'), 36 to Key('j'), 37 to Key('k'), 38 to Key('l'),
        39 to Key(';', ':'), 40 to Key('\'', '"'), 43 to Key('\\', '|'), 86 to Key('\\', '|'),
        44 to Key('z'), 45 to Key('x'), 46 to Key('c'), 47 to Key('v'), 48 to Key('b'),
        49 to Key('n'), 50 to Key('m'), 51 to Key(',', '<'), 52 to Key('.', '>'), 53 to Key('/', '?'),
        57 to Key(' ', ' '),
    )

    /** The stored choice: [AUTO], [TR_Q], [US] or [SYSTEM]. */
    fun setting(context: Context): String {
        ProfileStore.profiles(context)
        return ProfileStore.localKeyboard.ifEmpty { AUTO }
    }

    /**
     * What [AUTO] means here: Turkish Q for a Turkish system, US for an English one, and
     * Android's own setting for everything else - better than imposing a layout we did not ask.
     */
    fun automatic(): String = when (Locale.getDefault().language) {
        "tr" -> TR_Q
        "en" -> US
        else -> SYSTEM
    }

    fun effective(context: Context): String = setting(context).let { if (it == AUTO) automatic() else it }

    /** The Windows layout a new connection starts with, when this one says something about it. */
    fun windowsLayout(context: Context): String? = when (effective(context)) {
        TR_Q -> "0x0000041F"
        US -> "0x00000409"
        else -> null
    }

    /**
     * The character [event] types under the chosen layout, or null to leave the key to Android.
     * Only physical keyboards are translated; scrcpy's uhid keyboard counts as one.
     */
    fun charFor(context: Context, event: KeyEvent): Char? {
        val device = event.device ?: return null
        if (device.isVirtual) return null
        val keys = when (effective(context)) {
            TR_Q -> TR_Q_KEYS
            US -> US_KEYS
            else -> return null
        }
        val key = keys[event.scanCode] ?: return null
        val altGr = event.metaState and KeyEvent.META_ALT_RIGHT_ON != 0 ||
            (event.isCtrlPressed && event.isAltPressed)
        // Ctrl+A, Ctrl+C... and left-Alt combinations stay Android's
        if (!altGr && (event.isCtrlPressed || event.isAltPressed || event.isMetaPressed)) return null
        if (altGr) return key.altGr

        val shifted = event.isShiftPressed
        if (key.shift == null && key.normal.isLetter()) {
            // Caps Lock only affects letters, and Shift undoes it
            val upper = shifted != event.isCapsLockOn
            val locale = if (keys === TR_Q_KEYS) TR else Locale.US
            return if (upper) key.normal.toString().uppercase(locale)[0] else key.normal
        }
        return if (shifted) key.shift ?: key.normal else key.normal
    }
}
