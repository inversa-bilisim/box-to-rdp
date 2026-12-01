// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 Inversa

package tr.inversa.boxtordp

import android.app.Activity
import android.app.AlertDialog
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView

/**
 * The hidden bar over a running session.
 *
 * Hidden on purpose: during normal work nothing of ours is on screen, which is the whole point of
 * the product. It is a plain view inside the session activity rather than a dialog, so opening it
 * does not cost the window focus - the RDP surface keeps drawing behind it and the key capture
 * service stays as it is.
 *
 * Reached two ways (TASARIM.md 7): right Ctrl + right Shift on a keyboard, and the remote's MENU
 * key for a box used with nothing but a remote and a mouse.
 *
 * "Large cursor" is deliberately not here. The setting is stored and carried, but the session does
 * not scale the software cursor yet, and a button that does nothing is worse than no button.
 */
class SessionBar(
    private val activity: Activity,
    root: ViewGroup,
    private val actions: Actions,
) {

    interface Actions {
        fun onCtrlAltDel()
        fun onKeyboardLayout(layoutId: String)
        fun onSettings()
        fun onDisconnect()
        /** The profile this session belongs to, or null for a session started from adb extras. */
        fun profile(): Profile?
    }

    private val view: View = activity.layoutInflater.inflate(R.layout.view_session_bar, root, false)
    private val title: TextView = view.findViewById(R.id.barTitle)
    private val keyboard: Button = view.findViewById(R.id.barKeyboard)

    /** Called as the bar opens, so the session surface can stop competing for the focus. */
    var onShown: (() -> Unit)? = null

    /** Called after the bar closes, so the session surface can take the keyboard back. */
    var onHidden: (() -> Unit)? = null

    val isVisible: Boolean get() = view.visibility == View.VISIBLE

    init {
        root.addView(view)
        view.findViewById<Button>(R.id.barCad).setOnClickListener {
            hide()
            actions.onCtrlAltDel()
        }
        keyboard.setOnClickListener { pickKeyboard() }
        view.findViewById<Button>(R.id.barSettings).setOnClickListener {
            hide()
            actions.onSettings()
        }
        view.findViewById<Button>(R.id.barDisconnect).setOnClickListener { actions.onDisconnect() }
        view.findViewById<Button>(R.id.barClose).setOnClickListener { hide() }
    }

    fun show() {
        if (isVisible) return
        val profile = actions.profile()
        title.text = profile?.label() ?: activity.getString(R.string.bar_hint)
        // Without a profile there is nothing to save a layout into: the session came from adb
        // extras and lives only as long as it runs.
        keyboard.visibility = if (profile == null) View.GONE else View.VISIBLE

        view.visibility = View.VISIBLE
        KeyForwarder.barVisible = true
        // Right Ctrl and right Shift are still held down on the Windows side at this point, and
        // their release will not be forwarded any more. Let go of everything instead.
        KeyForwarder.releaseAll()
        onShown?.invoke()

        // Asking for the focus in the same breath as the visibility change does not work: the bar
        // has just come back from GONE, so it still measures 0x0 and a view with no size cannot
        // take focus. In 0.21 the bar opened and the remote stayed stuck on the session surface
        // behind it. Posting puts the request after the layout pass that gives it a size.
        view.post { view.findViewById<Button>(R.id.barClose).requestFocus() }
    }

    fun hide() {
        if (!isVisible) return
        view.visibility = View.GONE
        KeyForwarder.barVisible = false
        KeyForwarder.resetCombo()
        onHidden?.invoke()
    }

    fun toggle() {
        if (isVisible) hide() else show()
    }

    /**
     * The layout is applied by Windows and announced when the session starts, so changing it means
     * connecting again. The user is not asked to confirm that: they picked a layout, the session
     * comes back a second later on the same Windows session.
     */
    private fun pickKeyboard() {
        val profile = actions.profile() ?: return
        val labels = LAYOUTS.map { it.first }.toTypedArray()
        val selected = LAYOUTS.indexOfFirst { it.second.equals(profile.keyboard, ignoreCase = true) }

        AlertDialog.Builder(activity, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle(R.string.keyboard)
            .setSingleChoiceItems(labels, selected) { dialog, which ->
                dialog.dismiss()
                hide()
                actions.onKeyboardLayout(LAYOUTS[which].second)
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private companion object {
        /** Same list as the connection screen; kept here so the bar does not depend on that screen. */
        val LAYOUTS = listOf(
            "Türkçe Q" to "0x0000041F",
            "Türkçe F" to "0x0001041F",
            "English (US)" to "0x00000409",
            "English (UK)" to "0x00000809",
            "Français (AZERTY)" to "0x0000040C",
            "Français (Belgique)" to "0x0000080C",
            "Deutsch (QWERTZ)" to "0x00000407",
            "Español" to "0x0000040A",
            "Italiano" to "0x00000410",
        )
    }
}
