// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 Inversa

package tr.inversa.boxtordp

import android.app.AlertDialog
import android.content.Context
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.TextView

/**
 * One choice out of a list, as a focusable row that opens a dialog.
 *
 * Not a Spinner: a Spinner's dropdown is a popup window and on Google TV the remote cannot reach
 * into it (0.23, cihazda görüldü). A row plus a dialog works the same with a mouse, a keyboard
 * and a remote.
 *
 * With [descriptions] (one per option) the dialog gets a second column explaining the option under
 * the pointer or the focus - for choices like the picture mode, where some options only work after
 * something is set on the server.
 */
class ChoiceRow(
    private val context: Context,
    private val row: Button,
    private var options: List<Pair<String, String>>,
    selected: String,
    private val onChange: ((String) -> Unit)? = null,
    private val descriptions: List<String>? = null,
) {
    private var index = indexOf(selected)

    init {
        row.text = options[index].first
        row.setOnClickListener { pick() }
    }

    private fun indexOf(value: String) =
        options.indexOfFirst { it.second.equals(value, ignoreCase = true) }.coerceAtLeast(0)

    private fun pick() {
        if (descriptions != null) {
            pickDescribed(descriptions)
            return
        }
        AlertDialog.Builder(context, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setSingleChoiceItems(options.map { it.first }.toTypedArray(), index) { dialog, which ->
                index = which
                row.text = options[index].first
                dialog.dismiss()
                onChange?.invoke(value())
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    /**
     * Options on the left, the explanation on the right. Clicking an option only marks it and
     * explains it - the dialog stays, so the text can be read - and Apply takes it (sahibinin
     * isteği). Cancel leaves everything as it was.
     */
    private fun pickDescribed(texts: List<String>) {
        val v = LayoutInflater.from(context).inflate(R.layout.dialog_choice_described, null)
        val items = v.findViewById<LinearLayout>(R.id.items)
        val title = v.findViewById<TextView>(R.id.descriptionTitle)
        val body = v.findViewById<TextView>(R.id.description)
        var marked = index
        fun explain(i: Int) {
            title.text = options[i].first
            body.text = texts.getOrElse(i) { "" }
        }
        explain(marked)

        val radios = mutableListOf<RadioButton>()
        var markedRow: View? = null
        options.forEachIndexed { i, option ->
            val item = LayoutInflater.from(context).inflate(R.layout.row_choice, items, false)
            item.findViewById<TextView>(R.id.label).text = option.first
            val radio = item.findViewById<RadioButton>(R.id.radio)
            radio.isChecked = i == marked
            radios.add(radio)
            item.setOnFocusChangeListener { _, focused -> if (focused) explain(i) }
            item.setOnHoverListener { _, e ->
                if (e.action == MotionEvent.ACTION_HOVER_ENTER) explain(i)
                false
            }
            item.setOnClickListener {
                marked = i
                radios.forEachIndexed { j, r -> r.isChecked = j == i }
                explain(i)
            }
            items.addView(item)
            if (i == marked) markedRow = item
        }
        // moving the pointer off the options shows the marked one again
        items.setOnHoverListener { _, e ->
            if (e.action == MotionEvent.ACTION_HOVER_EXIT) explain(marked)
            false
        }

        val dialog = AlertDialog.Builder(context, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setView(v)
            .setPositiveButton(R.string.apply) { _, _ ->
                val changed = marked != index
                index = marked
                row.text = options[index].first
                if (changed) onChange?.invoke(value())
            }
            .setNegativeButton(R.string.cancel, null)
            .create()
        dialog.setOnShowListener { markedRow?.let { r -> r.post { r.requestFocus() } } }
        dialog.show()
        // the alert dialog's own width leaves no room for a second column
        val metrics = context.resources.displayMetrics
        dialog.window?.setLayout((metrics.widthPixels * 0.72f).toInt(), android.view.ViewGroup.LayoutParams.WRAP_CONTENT)
    }

    fun value(): String = options[index].second

    fun set(value: String) {
        index = indexOf(value)
        row.text = options[index].first
    }

    /** A new list to pick from (a resolution was added); [selected] is marked. */
    fun setOptions(newOptions: List<Pair<String, String>>, selected: String) {
        options = newOptions
        set(selected)
    }
}
