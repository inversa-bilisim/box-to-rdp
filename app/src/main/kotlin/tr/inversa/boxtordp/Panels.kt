// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 Inversa

package tr.inversa.boxtordp

import android.app.Activity
import android.app.AlertDialog
import android.view.LayoutInflater
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast

/**
 * "Kullanıcılar" and "Bağlantı şablonları" on the side panel: a list of what is saved, and an
 * editor for one of them. Both follow the same two pages - list, then edit - so they share
 * [listPage].
 */
object Panels {

    /** One line of text in a dialog; used for naming a template. */
    fun askText(activity: Activity, titleRes: Int, initial: String, done: (String) -> Unit) {
        val field = TextField(activity).apply {
            setText(initial)
            setSingleLine()
            setSelection(text.length)
        }
        UiScale.applyKeyboard(field)
        val box = LinearLayout(activity).apply {
            val pad = (20 * activity.resources.displayMetrics.density).toInt()
            setPadding(pad, pad / 2, pad, 0)
            addView(field, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        }
        AlertDialog.Builder(activity, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle(titleRes)
            .setView(box)
            .setPositiveButton(R.string.save) { _, _ ->
                val text = field.text.toString().trim()
                if (text.isEmpty()) Toast.makeText(activity, R.string.name_required, Toast.LENGTH_SHORT).show()
                else done(text)
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
        field.post { field.requestFocus() }
    }

    private fun <T> listPage(
        activity: Activity,
        flyout: Flyout,
        titleRes: Int,
        emptyRes: Int,
        newRes: Int,
        items: List<T>,
        title: (T) -> String,
        subtitle: (T) -> String,
        open: (T?) -> Unit,
    ): Flyout.Page {
        val v = flyout.inflate(R.layout.page_list)
        val list = v.findViewById<LinearLayout>(R.id.items)
        val empty = v.findViewById<TextView>(R.id.empty)
        empty.setText(emptyRes)
        empty.visibility = if (items.isEmpty()) View.VISIBLE else View.GONE
        val inflater = LayoutInflater.from(activity)
        items.forEach { item ->
            val row = inflater.inflate(R.layout.row_item, list, false)
            row.findViewById<TextView>(R.id.title).text = title(item)
            row.findViewById<TextView>(R.id.subtitle).text = subtitle(item)
            row.setOnClickListener { open(item) }
            list.addView(row)
        }
        return Flyout.Page(
            title = activity.getString(titleRes),
            view = v,
            primary = Flyout.Action(activity.getString(newRes)) { open(null) },
            secondary = Flyout.Action(activity.getString(R.string.bar_close)) { flyout.close() },
            focus = list.getChildAt(0),
        )
    }

    // ------------------------------------------------------------------ users

    fun users(activity: Activity, flyout: Flyout): Flyout.Page = listPage(
        activity, flyout, R.string.menu_users, R.string.users_empty, R.string.user_new,
        ProfileStore.users(activity),
        title = { it.label() },
        subtitle = { usedBy(activity, it.id) },
        open = { flyout.show(userPage(activity, flyout, it)) },
    )

    private fun usedBy(activity: Activity, id: String): String {
        val n = ProfileStore.connectionsUsing(activity, id)
        return if (n == 0) activity.getString(R.string.user_unused) else activity.getString(R.string.user_used_by, n)
    }

    private fun userPage(activity: Activity, flyout: Flyout, existing: Credential?): Flyout.Page {
        val working = existing?.copy() ?: Credential()
        val v = flyout.inflate(R.layout.page_credential)
        val user = v.findViewById<EditText>(R.id.user)
        val domain = v.findViewById<EditText>(R.id.domain)
        val password = v.findViewById<EditText>(R.id.password)
        user.setText(working.user)
        domain.setText(working.domain)
        password.setText(working.password)
        v.findViewById<TextView>(R.id.usedBy).text =
            if (existing == null) activity.getString(R.string.user_explain) else usedBy(activity, working.id)

        val back = { flyout.show(users(activity, flyout)) }
        return Flyout.Page(
            title = activity.getString(if (existing == null) R.string.user_new else R.string.user_edit),
            view = v,
            focus = user,
            primary = Flyout.Action(activity.getString(R.string.save)) {
                working.user = user.text.toString().trim()
                working.domain = domain.text.toString().trim()
                working.password = password.text.toString()
                if (working.user.isEmpty()) {
                    Toast.makeText(activity, R.string.user_required, Toast.LENGTH_SHORT).show()
                    user.requestFocus()
                } else {
                    ProfileStore.putUser(activity, working)
                    back()
                }
            },
            secondary = Flyout.Action(activity.getString(R.string.back)) { back() },
            danger = existing?.let {
                Flyout.Action(activity.getString(R.string.delete)) {
                    val n = ProfileStore.connectionsUsing(activity, it.id)
                    AlertDialog.Builder(activity, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                        .setTitle(it.label())
                        .setMessage(
                            if (n == 0) activity.getString(R.string.user_delete_confirm)
                            else activity.getString(R.string.user_delete_used, n)
                        )
                        .setPositiveButton(R.string.delete) { _, _ ->
                            ProfileStore.removeUser(activity, it.id)
                            back()
                        }
                        .setNegativeButton(R.string.cancel, null)
                        .show()
                }
            },
        )
    }

    // ------------------------------------------------------------------ templates

    fun templates(activity: Activity, flyout: Flyout): Flyout.Page = listPage(
        activity, flyout, R.string.menu_templates, R.string.templates_empty, R.string.template_new,
        ProfileStore.templates(activity),
        title = { it.name },
        subtitle = { Options.summary(activity, it.width, it.height, it.gfx, it.keyboard) },
        open = { flyout.show(templatePage(activity, flyout, it)) },
    )

    private fun templatePage(activity: Activity, flyout: Flyout, existing: Template?): Flyout.Page {
        val original = existing ?: Template.from(Options.freshProfile(activity), "")
        // the form edits a scratch connection; the template is rebuilt from it on save
        val scratch = Options.freshProfile(activity).also { original.applyTo(it) }
        val v = flyout.inflate(R.layout.page_template)
        val name = v.findViewById<EditText>(R.id.name)
        name.setText(original.name)
        val form = OptionsForm(activity, v, scratch)

        val back = { flyout.show(templates(activity, flyout)) }
        return Flyout.Page(
            title = activity.getString(if (existing == null) R.string.template_new else R.string.template_edit),
            view = v,
            focus = name,
            primary = Flyout.Action(activity.getString(R.string.save)) {
                val n = name.text.toString().trim()
                if (n.isEmpty()) {
                    Toast.makeText(activity, R.string.name_required, Toast.LENGTH_SHORT).show()
                    name.requestFocus()
                } else {
                    form.store(scratch)
                    // same id: editing replaces the template instead of adding a second one
                    ProfileStore.putTemplate(activity, Template.from(scratch, n, original.id))
                    back()
                }
            },
            secondary = Flyout.Action(activity.getString(R.string.back)) { back() },
            danger = existing?.let {
                Flyout.Action(activity.getString(R.string.delete)) {
                    AlertDialog.Builder(activity, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                        .setTitle(it.name)
                        .setMessage(R.string.template_delete_confirm)
                        .setPositiveButton(R.string.delete) { _, _ ->
                            ProfileStore.removeTemplate(activity, it.id)
                            back()
                        }
                        .setNegativeButton(R.string.cancel, null)
                        .show()
                }
            },
        )
    }
}
