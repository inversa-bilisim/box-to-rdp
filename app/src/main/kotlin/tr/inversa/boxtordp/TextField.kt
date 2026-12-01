// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 Inversa

package tr.inversa.boxtordp

import android.content.Context
import android.text.InputType
import android.util.AttributeSet
import android.view.KeyEvent
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.widget.EditText

/**
 * Every text field of ours. At a desk it never connects to the on-screen keyboard at all.
 *
 * 0.36 only set showSoftInputOnFocus=false, which stops *us* asking for the keyboard. On the
 * Google TV box the keyboard still came up - with scrcpy and with a real USB keyboard alike - so
 * it shows itself as soon as a field connects to it. A field with no input connection gives it
 * nothing to connect to.
 *
 * Typing does not need the connection: keys from a physical keyboard reach the field directly and
 * TextView's key listener inserts the characters (using the box's physical keyboard layout). The
 * caret stays, because the field still counts as a text editor.
 */
class TextField @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = android.R.attr.editTextStyle,
) : EditText(context, attrs, defStyleAttr) {

    /**
     * The keyboard setting can change while a screen is open (the menu bar button), so whether
     * focusing opens the keyboard is decided at each focus, not when the field was built.
     */
    override fun onFocusChanged(focused: Boolean, direction: Int, previouslyFocusedRect: android.graphics.Rect?) {
        if (focused) showSoftInputOnFocus = UiScale.softKeyboard(context)
        super.onFocusChanged(focused, direction, previouslyFocusedRect)
    }

    override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection? {
        if (!UiScale.softKeyboard(context)) {
            if (!logged) {
                logged = true
                Native.nativeLog("TextField", "desk mode: text fields do not connect to the on-screen keyboard")
            }
            return null
        }
        return super.onCreateInputConnection(outAttrs)
    }

    /**
     * A physical key types the character of the layout chosen in Settings ([LocalKeyboard]), not
     * the one Android guessed for the keyboard. Number fields (the port) are left alone: digits
     * sit in the same place everywhere and their key listener filters the rest.
     */
    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (inputType and InputType.TYPE_MASK_CLASS != InputType.TYPE_CLASS_NUMBER) {
            val ch = LocalKeyboard.charFor(context, event)
            if (ch != null) {
                val text = editableText
                val a = selectionStart.coerceAtLeast(0)
                val b = selectionEnd.coerceAtLeast(0)
                text.replace(minOf(a, b), maxOf(a, b), ch.toString())
                return true
            }
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean {
        // the down was ours; Android's listener must not see half a key
        if (inputType and InputType.TYPE_MASK_CLASS != InputType.TYPE_CLASS_NUMBER &&
            LocalKeyboard.charFor(context, event) != null
        ) return true
        return super.onKeyUp(keyCode, event)
    }

    private companion object {
        /** One line per process is enough to tell from a trial log which path was taken. */
        var logged = false
    }
}
