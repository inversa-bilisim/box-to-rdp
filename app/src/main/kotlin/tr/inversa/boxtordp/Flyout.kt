// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 Inversa

package tr.inversa.boxtordp

import android.app.Activity
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ScrollView
import android.widget.TextView

/**
 * The panel that slides in from the right over the connection screen (view_flyout.xml).
 *
 * It shows one [Page] at a time; whoever opened it (the connection wizard, users, templates)
 * moves between pages by calling [show] again. The panel has no back stack of its own - each page
 * says what its secondary button (and Esc) does, which keeps "back" meaning exactly one thing.
 *
 * While it is open the screen behind it takes no focus and no clicks, so Tab and the arrow keys
 * stay inside the panel and a stray click beside it does not throw away what was typed.
 */
class Flyout(private val activity: Activity, private val behind: ViewGroup) {

    class Action(val label: String, val run: () -> Unit)

    class Page(
        val title: String,
        val view: View,
        val primary: Action,
        val secondary: Action,
        val step: String? = null,
        val extra: Action? = null,
        val danger: Action? = null,
        /** What gets the focus when the page appears; the first field, usually. */
        val focus: View? = null,
    )

    private val root: View = activity.findViewById(R.id.flyout)
    private val panel: View = activity.findViewById(R.id.flyoutPanel)
    private val scrim: View = activity.findViewById(R.id.flyoutScrim)
    private val pageHost: FrameLayout = activity.findViewById(R.id.flyoutPage)
    private val scroll: ScrollView = activity.findViewById(R.id.flyoutScroll)
    private val title: TextView = activity.findViewById(R.id.flyoutTitle)
    private val step: TextView = activity.findViewById(R.id.flyoutStep)
    private val primary: Button = activity.findViewById(R.id.flyoutPrimary)
    private val secondary: Button = activity.findViewById(R.id.flyoutSecondary)
    private val extra: Button = activity.findViewById(R.id.flyoutExtra)
    private val danger: Button = activity.findViewById(R.id.flyoutDanger)

    private var page: Page? = null
    private var onClosed: (() -> Unit)? = null

    init {
        // At the box's own size (TV mode) four Action buttons did not fit the panel: they touched
        // and the last one was cut off at the edge (0.48, sahibi). Desk mode keeps the style as is.
        if (UiScale.tvMode(activity)) {
            for (b in listOf(danger, secondary, extra, primary)) {
                b.minWidth = 0
                b.minimumWidth = 0
                b.minHeight = dp(36)
                b.minimumHeight = dp(36)
                b.setPadding(dp(16), dp(4), dp(16), dp(4))
                b.textSize = 14f
            }
        }
    }

    val isOpen: Boolean get() = root.visibility == View.VISIBLE

    fun inflate(layout: Int): View = LayoutInflater.from(activity).inflate(layout, pageHost, false)

    /** Opens the panel with [first], sliding in; [closed] runs once it is gone again. */
    fun open(first: Page, closed: () -> Unit) {
        onClosed = closed
        behind.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
        root.visibility = View.VISIBLE
        show(first)
        // Wide enough for two fields side by side, never more than about half a monitor.
        val width = (activity.resources.displayMetrics.widthPixels * 0.46f).toInt()
            .coerceAtLeast(dp(460))
        panel.layoutParams = panel.layoutParams.apply { this.width = width }
        panel.translationX = width.toFloat()
        scrim.alpha = 0f
        panel.animate().translationX(0f).setDuration(ANIMATION_MS).start()
        scrim.animate().alpha(1f).setDuration(ANIMATION_MS).start()
    }

    fun show(next: Page) {
        page = next
        title.text = next.title
        step.text = next.step.orEmpty()
        step.visibility = if (next.step == null) View.GONE else View.VISIBLE
        pageHost.removeAllViews()
        UiScale.applyKeyboard(next.view)
        PasswordToggle.attach(next.view)
        pageHost.addView(next.view)
        if (!UiScale.softKeyboard(activity)) {
            // one already up from somewhere else goes away too
            activity.getSystemService(InputMethodManager::class.java)
                ?.hideSoftInputFromWindow(panel.windowToken, 0)
        }
        scroll.scrollTo(0, 0)
        bind(primary, next.primary)
        bind(secondary, next.secondary)
        bind(extra, next.extra)
        bind(danger, next.danger)
        // a view that has just been added has no size yet and cannot take focus (CLAUDE.md, TV'de odak)
        val target = next.focus ?: primary
        target.post { target.requestFocus() }
    }

    fun close() {
        if (!isOpen) return
        val width = panel.width.toFloat()
        scrim.animate().alpha(0f).setDuration(ANIMATION_MS).start()
        panel.animate().translationX(width).setDuration(ANIMATION_MS).withEndAction {
            root.visibility = View.GONE
            pageHost.removeAllViews()
            page = null
            behind.descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
            val done = onClosed
            onClosed = null
            done?.invoke()
        }.start()
    }

    /**
     * Keys a desktop user expects: Esc goes back (the page's secondary button), Enter in a text
     * field confirms (its primary button). Enter on a button stays a click on that button.
     * Returns true when the key was used.
     */
    fun handleKey(event: KeyEvent): Boolean {
        val current = page ?: return false
        when (event.keyCode) {
            KeyEvent.KEYCODE_ESCAPE, KeyEvent.KEYCODE_BACK -> {
                if (event.action == KeyEvent.ACTION_UP) current.secondary.run()
                return true
            }
            KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                if (activity.currentFocus !is EditText) return false
                if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) current.primary.run()
                return true
            }
        }
        return false
    }

    private fun bind(button: Button, action: Action?) {
        if (action == null) {
            button.visibility = View.GONE
            button.setOnClickListener(null)
            return
        }
        button.visibility = View.VISIBLE
        button.text = action.label
        button.setOnClickListener { action.run() }
    }

    private fun dp(value: Int) = (value * activity.resources.displayMetrics.density).toInt()

    private companion object {
        const val ANIMATION_MS = 180L
    }
}
