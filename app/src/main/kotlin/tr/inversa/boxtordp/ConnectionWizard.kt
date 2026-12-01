// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 Inversa

package tr.inversa.boxtordp

import android.app.Activity
import android.app.AlertDialog
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast

/**
 * New connection / edit connection, in three steps on the side panel:
 *  1. a name, the address and the port;
 *  2. the options - filled from a template (copied, not linked) or set one by one;
 *  3. the user - typed in, or picked from the saved users (linked: the password comes from Users).
 *
 * Every step works on one scratch copy of the connection, so going back and forth loses nothing
 * and nothing is written until Save. An existing connection can be saved from any step: changing
 * a password should not take three pages.
 */
class ConnectionWizard(
    private val activity: Activity,
    private val flyout: Flyout,
    existing: Profile?,
) {
    private val isNew = existing == null
    private val working: Profile = existing?.copy() ?: Options.freshProfile(activity)
    private var onStart = !isNew && ProfileStore.isStartupProfile(activity, working.id)
    private var saveUserToList = false
    private var filledFrom: String? = null

    /** Reads the fields of the page on screen into [working]; replaced by every page. */
    private var collect: () -> Unit = {}

    fun start(closed: () -> Unit) = flyout.open(stepConnection(), closed)

    // ------------------------------------------------------------------ step 1

    private fun stepConnection(): Flyout.Page {
        val v = flyout.inflate(R.layout.page_connection)
        val name = v.findViewById<EditText>(R.id.name)
        val host = v.findViewById<EditText>(R.id.host)
        val port = v.findViewById<EditText>(R.id.port)
        name.setText(working.name)
        host.setText(working.host)
        port.setText(working.port.toString())
        recentHosts(v, host, port)

        collect = {
            working.name = name.text.toString().trim()
            working.host = host.text.toString().trim()
            working.port = port.text.toString().trim().toIntOrNull()?.takeIf { it in 1..65535 } ?: 3389
        }
        return page(
            step = 1, titleRes = R.string.wiz_connection, view = v, focus = name,
            primary = Flyout.Action(s(R.string.next)) {
                collect()
                if (working.host.isBlank()) {
                    toast(R.string.host_required)
                    host.requestFocus()
                } else {
                    go(::stepOptions)
                }
            },
            secondary = Flyout.Action(s(R.string.cancel)) { flyout.close() },
        )
    }

    /**
     * The addresses typed before, under the address field while it (or the list) has the focus,
     * filtered by what is typed. Picking one fills address and port; "Unut" takes it off the list.
     */
    private fun recentHosts(v: View, host: EditText, port: EditText) {
        val box = v.findViewById<View>(R.id.hostSuggestions)
        val items = v.findViewById<LinearLayout>(R.id.hostSuggestionItems)
        var filling = false

        fun inside(): Boolean = host.hasFocus() || items.findFocus() != null
        lateinit var refresh: () -> Unit
        refresh = {
            items.removeAllViews()
            val typed = host.text.toString().trim()
            val matches = ProfileStore.recentHosts(activity)
                .filter { typed.isEmpty() || it.label().contains(typed, ignoreCase = true) }
                .filterNot { it.host.equals(typed, ignoreCase = true) }
                .take(MAX_SUGGESTIONS)
            matches.forEach { recent ->
                val row = LayoutInflater.from(activity).inflate(R.layout.row_suggestion, items, false)
                val address = row.findViewById<TextView>(R.id.address)
                address.text = recent.label()
                address.setOnClickListener {
                    filling = true
                    host.setText(recent.host)
                    host.setSelection(host.text.length)
                    port.setText(recent.port.toString())
                    filling = false
                    box.visibility = View.GONE
                    host.requestFocus()
                }
                row.findViewById<Button>(R.id.forget).setOnClickListener {
                    ProfileStore.forgetHost(activity, recent.host, recent.port)
                    refresh()
                    if (items.childCount > 0) items.getChildAt(0).findViewById<View>(R.id.address).requestFocus()
                    else host.requestFocus()
                }
                // leaving the list for anything but the address field closes it
                val watch = View.OnFocusChangeListener { _, _ -> box.post { if (!inside()) box.visibility = View.GONE } }
                address.onFocusChangeListener = watch
                row.findViewById<View>(R.id.forget).onFocusChangeListener = watch
                items.addView(row)
            }
            box.visibility = if (matches.isNotEmpty() && inside()) View.VISIBLE else View.GONE
        }

        host.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: Editable?) {
                if (!filling) refresh()
            }
        })
        host.setOnFocusChangeListener { _, focused ->
            if (focused) refresh() else box.post { if (!inside()) box.visibility = View.GONE }
        }
    }

    // ------------------------------------------------------------------ step 2

    private fun stepOptions(): Flyout.Page {
        val v = flyout.inflate(R.layout.page_options)
        val form = OptionsForm(activity, v, working)
        val templateRow = v.findViewById<Button>(R.id.template)
        filledFrom?.let { templateRow.text = activity.getString(R.string.template_filled, it) }
        templateRow.setOnClickListener { pickTemplate(form, templateRow) }

        val startBox = v.findViewById<CheckBox>(R.id.onStart)
        startBox.isChecked = onStart

        v.findViewById<Button>(R.id.saveAsTemplate).setOnClickListener {
            form.store(working)
            askName(R.string.template_name, "") { name ->
                ProfileStore.putTemplate(activity, Template.from(working, name))
                Toast.makeText(activity, activity.getString(R.string.template_saved, name), Toast.LENGTH_SHORT).show()
            }
        }

        collect = {
            form.store(working)
            onStart = startBox.isChecked
        }
        return page(
            step = 2, titleRes = R.string.wiz_options, view = v, focus = templateRow,
            primary = Flyout.Action(s(R.string.next)) { go(::stepUser) },
            secondary = Flyout.Action(s(R.string.back)) { go(::stepConnection) },
        )
    }

    private fun pickTemplate(form: OptionsForm, row: Button) {
        val templates = ProfileStore.templates(activity)
        val labels = listOf(s(R.string.template_none)) + templates.map { it.name }
        AlertDialog.Builder(activity, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle(R.string.template)
            .setItems(labels.toTypedArray()) { _, which ->
                val source = if (which == 0) Template.from(Options.freshProfile(activity), "") else templates[which - 1]
                source.applyTo(working)
                form.load(working)
                filledFrom = labels[which]
                row.text = activity.getString(R.string.template_filled, labels[which])
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    // ------------------------------------------------------------------ step 3

    private fun stepUser(): Flyout.Page {
        val v = flyout.inflate(R.layout.page_user)
        val user = v.findViewById<EditText>(R.id.user)
        val domain = v.findViewById<EditText>(R.id.domain)
        val password = v.findViewById<EditText>(R.id.password)
        val saveUser = v.findViewById<CheckBox>(R.id.saveUser)
        val linkedNote = v.findViewById<View>(R.id.linkedNote)
        val ownFields = v.findViewById<View>(R.id.ownFields)

        var linked = ProfileStore.userById(activity, working.userId)
        var settingText = false
        fun showLink() {
            linkedNote.visibility = if (linked != null) View.VISIBLE else View.GONE
            ownFields.visibility = if (linked != null) View.GONE else View.VISIBLE
        }
        fun setUserText(text: String) {
            settingText = true
            user.setText(text)
            user.setSelection(user.text.length)
            settingText = false
        }

        if (linked != null) {
            setUserText(linked!!.label())
        } else {
            setUserText(working.user)
            domain.setText(working.domain)
            password.setText(working.password)
            saveUser.isChecked = saveUserToList
        }
        showLink()

        // typing over a picked user means "not that one": the link goes, the fields come back empty
        user.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: Editable?) {
                if (settingText || linked == null) return
                linked = null
                domain.setText("")
                password.setText("")
                showLink()
            }
        })

        v.findViewById<Button>(R.id.pickUser).setOnClickListener {
            val users = ProfileStore.users(activity)
            if (users.isEmpty()) {
                toast(R.string.user_none_saved)
                return@setOnClickListener
            }
            AlertDialog.Builder(activity, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle(R.string.user_pick_title)
                .setItems(users.map { it.label() }.toTypedArray()) { _, which ->
                    linked = users[which]
                    setUserText(users[which].label())
                    showLink()
                }
                .setNegativeButton(R.string.cancel, null)
                .show()
        }

        collect = {
            val l = linked
            if (l != null) {
                working.userId = l.id
                working.user = ""
                working.domain = ""
                working.password = ""
                saveUserToList = false
            } else {
                working.userId = ""
                working.user = user.text.toString().trim()
                working.domain = domain.text.toString().trim()
                working.password = password.text.toString()
                saveUserToList = saveUser.isChecked
            }
        }
        return page(
            step = 3, titleRes = R.string.wiz_user, view = v, focus = user,
            primary = Flyout.Action(s(R.string.save)) { save() },
            secondary = Flyout.Action(s(R.string.back)) { go(::stepOptions) },
            lastStep = true,
        )
    }

    // ------------------------------------------------------------------ shared

    private fun page(
        step: Int,
        titleRes: Int,
        view: View,
        focus: View,
        primary: Flyout.Action,
        secondary: Flyout.Action,
        lastStep: Boolean = false,
    ) = Flyout.Page(
        title = s(titleRes),
        step = activity.getString(
            R.string.step_of,
            s(if (isNew) R.string.menu_new else R.string.edit_connection), step, 3
        ),
        view = view,
        primary = primary,
        secondary = secondary,
        extra = if (!isNew && !lastStep) Flyout.Action(s(R.string.save)) { save() } else null,
        danger = if (!isNew) Flyout.Action(s(R.string.delete)) { confirmDelete() } else null,
        focus = focus,
    )

    private fun go(next: () -> Flyout.Page) {
        collect()
        flyout.show(next())
    }

    private fun save() {
        collect()
        if (working.host.isBlank()) {
            toast(R.string.host_required)
            flyout.show(stepConnection())
            return
        }
        if (working.userId.isEmpty() && saveUserToList && working.user.isNotBlank()) {
            val credential = Credential(user = working.user, domain = working.domain, password = working.password)
            ProfileStore.putUser(activity, credential)
            working.userId = credential.id
            working.user = ""
            working.domain = ""
            working.password = ""
        }
        ProfileStore.put(activity, working)
        ProfileStore.rememberHost(activity, working.host, working.port)
        if (onStart) ProfileStore.setStartupProfile(activity, working.id)
        else if (ProfileStore.isStartupProfile(activity, working.id)) ProfileStore.setStartupProfile(activity, "")
        flyout.close()
    }

    private fun confirmDelete() {
        AlertDialog.Builder(activity, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle(working.label())
            .setMessage(R.string.connection_delete_confirm)
            .setPositiveButton(R.string.delete) { _, _ ->
                ProfileStore.remove(activity, working.id)
                Thumbnails.delete(activity, working.id)
                flyout.close()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun askName(titleRes: Int, initial: String, done: (String) -> Unit) =
        Panels.askText(activity, titleRes, initial, done)

    private fun s(id: Int) = activity.getString(id)

    private companion object {
        const val MAX_SUGGESTIONS = 6
    }
    private fun toast(id: Int) = Toast.makeText(activity, id, Toast.LENGTH_SHORT).show()
}
