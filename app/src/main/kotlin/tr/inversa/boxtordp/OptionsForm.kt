// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 Inversa

package tr.inversa.boxtordp

import android.app.AlertDialog
import android.content.Context
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.widget.CheckBox
import android.widget.EditText
import android.widget.TextView

/**
 * view_options_form.xml bound to a [Profile]: wizard step 2 edits the connection itself, the
 * template editor edits a scratch profile and turns it back into a [Template].
 */
class OptionsForm(private val context: Context, view: View, initial: Profile) {

    private val keyboard = ChoiceRow(context, view.findViewById(R.id.keyboard), Options.KEYBOARDS, initial.keyboard)
    /** The resolution before the last pick, to go back to when "add" is cancelled. */
    private var lastDisplay = sizeOf(initial)
    private val display: ChoiceRow = ChoiceRow(
        context, view.findViewById(R.id.display), Options.displays(context, lastDisplay), lastDisplay,
        onChange = { value -> if (value == Options.ADD_DISPLAY) addDisplay() else lastDisplay = value },
    )
    private val graphics = ChoiceRow(
        context, view.findViewById(R.id.graphics), Options.graphics(context), initial.gfx,
        descriptions = Options.graphicsDescriptions(context),
    )
    private val scale = ChoiceRow(context, view.findViewById(R.id.scale), Options.scales(context), initial.scale.toString())
    private val sound: CheckBox = view.findViewById<CheckBox>(R.id.sound).also { it.isChecked = initial.sound }
    private val drives: CheckBox = view.findViewById<CheckBox>(R.id.drives).also { it.isChecked = initial.drives }

    /** Puts every field back to [p]'s values; used when a template is picked. */
    fun load(p: Profile) {
        keyboard.set(p.keyboard)
        lastDisplay = sizeOf(p)
        display.setOptions(Options.displays(context, lastDisplay), lastDisplay)
        graphics.set(p.gfx)
        scale.set(p.scale.toString())
        sound.isChecked = p.sound
        drives.isChecked = p.drives
    }

    private fun sizeOf(p: Profile) = if (p.width > 0 && p.height > 0) "${p.width}x${p.height}" else "0x0"

    /**
     * "Yeni çözünürlük ekle": two number fields. The size is kept for every connection from then
     * on and picked here. Cancel goes back to what was picked before.
     */
    private fun addDisplay() {
        val v = LayoutInflater.from(context).inflate(R.layout.dialog_resolution, null)
        val (sw, sh) = Options.screenSize(context)
        v.findViewById<TextView>(R.id.message).text = context.getString(R.string.display_add_message, sw, sh)
        val width = v.findViewById<EditText>(R.id.width)
        val height = v.findViewById<EditText>(R.id.height)
        UiScale.applyKeyboard(v)
        val dialog = AlertDialog.Builder(context, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle(R.string.display_add)
            .setView(v)
            .setPositiveButton(R.string.display_add_button, null)
            .setNegativeButton(R.string.cancel, null)
            .create()
        fun submit() {
            val size = Options.parseSize(width.text.toString(), height.text.toString())
            if (size == null) {
                width.error = context.getString(R.string.display_add_invalid, Options.MIN_SIDE, Options.MAX_SIDE)
                width.requestFocus()
                return
            }
            val value = "${size.first}x${size.second}"
            ProfileStore.addCustomSize(context, value)
            lastDisplay = value
            display.setOptions(Options.displays(context, value), value)
            dialog.dismiss()
        }
        // Enter in the second field adds, as in the other dialogs
        height.setOnKeyListener { _, keyCode, event ->
            val enter = keyCode == KeyEvent.KEYCODE_ENTER || keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER
            if (enter && event.action == KeyEvent.ACTION_UP) submit()
            enter
        }
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener { submit() }
            width.post { width.requestFocus() }
        }
        // cancelled or closed without a valid size: the row shows what it showed before
        dialog.setOnDismissListener { if (display.value() == Options.ADD_DISPLAY) display.set(lastDisplay) }
        dialog.show()
    }

    fun store(p: Profile) {
        p.keyboard = keyboard.value()
        display.value().takeIf { it != Options.ADD_DISPLAY }.orEmpty().split('x').let {
            p.width = it.getOrNull(0)?.toIntOrNull() ?: 0
            p.height = it.getOrNull(1)?.toIntOrNull() ?: 0
        }
        p.gfx = graphics.value()
        p.scale = scale.value().toIntOrNull() ?: 100
        p.sound = sound.isChecked
        p.drives = drives.isChecked
    }
}
