// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 Inversa

package tr.inversa.boxtordp

import android.text.method.PasswordTransformationMethod
import android.view.View
import android.widget.EditText
import android.widget.ImageButton

/**
 * The eye next to a password field: shows what was typed, so it can be checked, and hides it
 * again. Every page starts with the password hidden.
 */
object PasswordToggle {

    /** Wires up R.id.password and R.id.showPassword under [root], if the page has them. */
    fun attach(root: View) {
        val field = root.findViewById<EditText>(R.id.password) ?: return
        val button = root.findViewById<ImageButton>(R.id.showPassword) ?: return
        var shown = false
        button.setOnClickListener {
            shown = !shown
            val cursor = field.selectionEnd
            field.transformationMethod = if (shown) null else PasswordTransformationMethod.getInstance()
            field.setSelection(cursor.coerceIn(0, field.text.length))
            button.setImageResource(if (shown) R.drawable.ic_eye_off else R.drawable.ic_eye)
            button.contentDescription = root.context.getString(
                if (shown) R.string.hide_password else R.string.show_password
            )
        }
    }
}
