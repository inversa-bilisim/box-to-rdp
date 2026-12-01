// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 Inversa

package tr.inversa.boxtordp

import android.app.Activity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView

/**
 * The only thing the client puts on screen by itself during a session: what is happening while it
 * is getting the connection back, and what went wrong when it stops trying.
 *
 * Deliberately not a dialog. A dialog takes the window focus, which switches the key capture
 * service off and back on again on every reconnect attempt; a view over the surface does not.
 */
class SessionStatus(activity: Activity, root: ViewGroup) {

    private val view: View = activity.layoutInflater.inflate(R.layout.view_session_status, root, false)
    private val title: TextView = view.findViewById(R.id.statusTitle)
    private val detail: TextView = view.findViewById(R.id.statusDetail)
    private val buttons: View = view.findViewById(R.id.statusButtons)
    private val primary: Button = view.findViewById(R.id.statusPrimary)
    private val secondary: Button = view.findViewById(R.id.statusSecondary)

    /** Called as the panel appears and disappears; the session surface must not hold the focus. */
    var onShown: (() -> Unit)? = null
    var onHidden: (() -> Unit)? = null

    val isVisible: Boolean get() = view.visibility == View.VISIBLE

    init {
        root.addView(view)
    }

    /** While a reconnect is pending. One way out, and it is not the one with the focus by accident. */
    fun working(titleText: String, detailText: String, cancelLabel: String, onCancel: () -> Unit) {
        title.text = titleText
        detail.text = detailText
        primary.text = cancelLabel
        primary.setOnClickListener { onCancel() }
        secondary.visibility = View.GONE
        show()
    }

    /** After giving up: say what happened and offer both ways forward. */
    fun failed(
        titleText: String,
        detailText: String,
        retryLabel: String,
        onRetry: () -> Unit,
        backLabel: String,
        onBack: () -> Unit,
    ) {
        title.text = titleText
        detail.text = detailText
        primary.text = retryLabel
        primary.setOnClickListener { onRetry() }
        secondary.visibility = View.VISIBLE
        secondary.text = backLabel
        secondary.setOnClickListener { onBack() }
        show()
    }

    private fun show() {
        val wasVisible = isVisible
        buttons.visibility = View.VISIBLE
        view.visibility = View.VISIBLE
        view.bringToFront()
        if (!wasVisible) onShown?.invoke()
        // see SessionBar.show(): a view that has just stopped being GONE has no size yet, and a
        // view with no size cannot take the focus
        view.post { primary.requestFocus() }
    }

    fun hide() {
        if (!isVisible) return
        view.visibility = View.GONE
        onHidden?.invoke()
    }
}
