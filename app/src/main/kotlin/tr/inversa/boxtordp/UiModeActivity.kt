// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 Inversa

package tr.inversa.boxtordp

import android.app.Activity
import android.os.Bundle
import android.view.View

/**
 * First-run question: at a desk (monitor, keyboard, mouse) or on a TV (remote)?
 *
 * Asked by [MainActivity] while [ProfileStore.uiMode] is empty, never in the way of a box that
 * connects by itself on startup. The answer sets the size of our own screens ([UiScale]); it can
 * be changed in Settings at any time.
 *
 * Leaving with Back answers nothing: the screens stay at the box's own size and the question
 * comes back on the next start, not on the next visit to the list.
 */
class UiModeActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_ui_mode)

        val desk = findViewById<View>(R.id.desk)
        val tv = findViewById<View>(R.id.tv)
        desk.setOnClickListener { choose(UiScale.DESK) }
        tv.setOnClickListener { choose(UiScale.TV) }

        // a keyboard or mouse plugged in is a good hint, nothing more: the remote is there too
        val guess = UiScale.guessMode()
        Native.nativeLog(TAG, "first-run question, guessing '$guess'")
        (if (guess == UiScale.DESK) desk else tv).requestFocus()
    }

    private fun choose(mode: String) {
        ProfileStore.setUi(this, mode, UiScale.defaultFor(mode))
        Native.nativeLog(TAG, "used '$mode', menus at ${UiScale.defaultFor(mode)}%")
        finish()
    }

    private companion object {
        const val TAG = "BoxToRDP"
    }
}
