// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 Inversa

package tr.inversa.boxtordp

import android.app.Activity
import android.app.AlertDialog
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.widget.CheckBox
import android.widget.TextView

/**
 * Asks for the password before connecting, the way mstsc does.
 *
 * A server with Network Level Authentication (the Windows default) wants the user and password
 * before it shows anything, so "leave it empty and Windows asks" does not hold there: the
 * connection simply failed (0.38, sahibi gördü). This is asked when no password is saved, and
 * again when Windows turned the user or password down ([MainActivity.credentialsRejected]).
 *
 * For a connection linked to a saved user the user name is that user's and cannot be changed
 * here, and "save" stores the password on the user - every connection using it gets it.
 */
object CredentialPrompt {

    fun show(
        activity: Activity,
        stored: Profile,
        message: String,
        /** False for a quick connection: there is nothing to save the password into. */
        canSave: Boolean = true,
        connect: (user: String, domain: String, password: String) -> Unit,
    ) {
        val linked = ProfileStore.userById(activity, stored.userId)
        val v = LayoutInflater.from(activity).inflate(R.layout.dialog_credentials, null)
        val user = v.findViewById<TextField>(R.id.user)
        val password = v.findViewById<TextField>(R.id.password)
        val save = v.findViewById<CheckBox>(R.id.save)
        UiScale.applyKeyboard(v)
        PasswordToggle.attach(v)
        v.findViewById<TextView>(R.id.message).text = message
        if (!canSave) {
            save.isChecked = false
            save.visibility = View.GONE
        }

        if (linked != null) {
            user.setText(linked.label())
            user.isEnabled = false
            save.text = activity.getString(R.string.cred_save_linked, linked.label())
        } else {
            user.setText(if (stored.domain.isBlank()) stored.user else "${stored.domain}\\${stored.user}")
        }

        val dialog = AlertDialog.Builder(activity, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle(stored.label())
            .setView(v)
            .setPositiveButton(R.string.connect, null)
            .setNegativeButton(R.string.cancel, null)
            .create()

        fun submit() {
            val pass = password.text.toString()
            val typedUser = if (linked != null) linked.user else userOnly(user.text.toString())
            val typedDomain = if (linked != null) linked.domain else domainOf(user.text.toString(), stored.domain)
            if (canSave && save.isChecked) {
                if (linked != null) {
                    ProfileStore.putUser(activity, linked.copy().also { it.password = pass })
                } else {
                    ProfileStore.put(activity, stored.copy().also {
                        it.user = typedUser
                        it.domain = typedDomain
                        it.password = pass
                    })
                }
            }
            dialog.dismiss()
            connect(typedUser, typedDomain, pass)
        }

        // Enter in the password field connects, as everywhere else on a desktop
        password.setOnKeyListener { _, keyCode, event ->
            val enter = keyCode == KeyEvent.KEYCODE_ENTER || keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER
            if (enter && event.action == KeyEvent.ACTION_UP) submit()
            enter
        }
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener { submit() }
            val first: View = if (linked == null && user.text.isEmpty()) user else password
            first.post { first.requestFocus() }
        }
        dialog.show()
    }

    /** "DOMAIN\user" -> "user"; anything else as it is. */
    private fun userOnly(text: String): String = text.trim().substringAfter('\\')

    private fun domainOf(text: String, fallback: String): String {
        val t = text.trim()
        return if ('\\' in t) t.substringBefore('\\') else fallback
    }
}
