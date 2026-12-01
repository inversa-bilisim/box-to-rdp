// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 Inversa

package tr.inversa.boxtordp

import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.widget.Button
import android.widget.TextView
import android.widget.Toast

/**
 * Settings that are not part of a connection: how the box is used and how big the menus are, how
 * long a backgrounded session may stay open, and a way out of a certificate that was trusted by
 * mistake.
 *
 * Reachable from the connection screen and from the session bar, so a box with no keyboard can get
 * here with the remote alone.
 */
class SettingsActivity : Activity() {

    private lateinit var background: Button
    private var backgroundIndex = 0

    override fun attachBaseContext(base: Context) {
        super.attachBaseContext(base)
        UiScale.attach(this, base)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_settings)
        findViewById<TextView>(R.id.about).text = getString(R.string.about, appVersion())
        setUpUi()
        setUpLocalKeyboard()
        setUpSoftKeyboard()

        // A row that opens a dialog, not a Spinner: see ChoiceRow - a Spinner's dropdown
        // is a popup window the Google TV remote cannot reach into.
        val labels = BACKGROUND_CHOICES.map { (minutes, label) ->
            if (minutes == 0) getString(R.string.background_forever)
            else getString(R.string.background_minutes_value, getString(label))
        }
        backgroundIndex = BACKGROUND_CHOICES
            .indexOfFirst { it.first == ProfileStore.backgroundMinutes }
            .coerceAtLeast(0)
        background = findViewById(R.id.background)
        background.text = labels[backgroundIndex]
        background.setOnClickListener {
            AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle(R.string.background_minutes)
                .setSingleChoiceItems(labels.toTypedArray(), backgroundIndex) { dialog, which ->
                    backgroundIndex = which
                    background.text = labels[which]
                    dialog.dismiss()
                }
                .setNegativeButton(R.string.cancel, null)
                .show()
        }

        findViewById<Button>(R.id.forgetCertificates).setOnClickListener {
            val removed = ProfileStore.forgetTrustedCertificates(this)
            Toast.makeText(
                this,
                if (removed) R.string.forget_certificates_done else R.string.forget_certificates_none,
                Toast.LENGTH_LONG
            ).show()
        }

        findViewById<Button>(R.id.close).setOnClickListener { finish() }

        showAutostartState()

        // after a menu size change the screen is rebuilt; keep the remote where it was
        if (savedInstanceState?.getBoolean(STATE_UI_FOCUS) == true) findViewById<View>(R.id.uiSize).requestFocus()
        else background.requestFocus()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(STATE_UI_FOCUS, uiChanged)
    }

    private var uiChanged = false

    /**
     * Use and menu size. Picking a use resets the size to that use's default; the size row is for
     * anyone whose monitor or eyes want something else than the default.
     *
     * Both apply at once: the change is written, then this screen is rebuilt at the new size.
     * The connection list follows when it comes back to the front (MainActivity.onResume).
     */
    private fun setUpUi() {
        val modes = listOf(
            UiScale.DESK to getString(R.string.ui_mode_desk),
            UiScale.TV to getString(R.string.ui_mode_tv),
        )
        val mode = ProfileStore.uiMode.ifEmpty { UiScale.TV }
        val current = UiScale.percent(this)
        val modeRow = findViewById<Button>(R.id.uiMode)
        modeRow.text = modes.firstOrNull { it.first == mode }?.second ?: modes[1].second
        modeRow.setOnClickListener {
            val selected = modes.indexOfFirst { it.first == mode }.coerceAtLeast(0)
            pick(R.string.ui_mode, modes.map { it.second }, selected) { which ->
                val chosen = modes[which].first
                applyUi(chosen, UiScale.defaultFor(chosen))
            }
        }

        val recommended = UiScale.defaultFor(mode)
        val sizes = UiScale.CHOICES.map { pct ->
            val label = getString(R.string.ui_size_value, pct)
            if (pct == recommended) getString(R.string.ui_size_recommended, label) else label
        }
        val sizeRow = findViewById<Button>(R.id.uiSize)
        val sizeIndex = UiScale.CHOICES.indexOf(current).coerceAtLeast(0)
        sizeRow.text = sizes[sizeIndex]
        sizeRow.setOnClickListener {
            pick(R.string.ui_size, sizes, sizeIndex) { which ->
                // a size picked here also answers the first-run question, with the current use
                applyUi(mode, UiScale.CHOICES[which])
            }
        }
    }

    /** Layout for typing into this app's own fields (LocalKeyboard); saved as soon as it is picked. */
    private fun setUpLocalKeyboard() {
        val autoName = when (LocalKeyboard.automatic()) {
            LocalKeyboard.TR_Q -> getString(R.string.kbd_trq)
            LocalKeyboard.US -> getString(R.string.kbd_us)
            else -> getString(R.string.kbd_system)
        }
        val options = listOf(
            getString(R.string.kbd_auto, autoName) to LocalKeyboard.AUTO,
            getString(R.string.kbd_trq) to LocalKeyboard.TR_Q,
            getString(R.string.kbd_us) to LocalKeyboard.US,
            getString(R.string.kbd_system) to LocalKeyboard.SYSTEM,
        )
        ChoiceRow(this, findViewById(R.id.localKeyboard), options, LocalKeyboard.setting(this), onChange = { chosen ->
            ProfileStore.setLocalKeyboard(this, chosen)
            Native.nativeLog(TAG, "local keyboard: $chosen -> ${LocalKeyboard.effective(this)}")
        })
    }

    /** On-screen keyboard on this app's screens; the menu bar button changes the same setting. */
    private fun setUpSoftKeyboard() {
        val byUse = getString(if (UiScale.tvMode(this)) R.string.soft_keyboard_on else R.string.soft_keyboard_off)
        val options = listOf(
            getString(R.string.soft_keyboard_auto, byUse) to UiScale.KEYBOARD_AUTO,
            getString(R.string.soft_keyboard_show) to UiScale.KEYBOARD_SHOW,
            getString(R.string.soft_keyboard_hide) to UiScale.KEYBOARD_HIDE,
        )
        ChoiceRow(this, findViewById(R.id.softKeyboard), options, ProfileStore.softKeyboard, onChange = { chosen ->
            ProfileStore.setSoftKeyboard(this, chosen)
            Native.nativeLog(TAG, "on-screen keyboard: '${chosen.ifEmpty { "auto" }}' (Settings)")
        })
    }

    private fun applyUi(mode: String, scale: Int) {
        if (mode == ProfileStore.uiMode && scale == UiScale.percent(this)) return
        ProfileStore.setUi(this, mode, scale)
        Native.nativeLog(TAG, "menus: used '$mode', size $scale%")
        uiChanged = true
        recreate()
    }

    private fun pick(title: Int, labels: List<String>, selected: Int, onPick: (Int) -> Unit) {
        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle(title)
            .setSingleChoiceItems(labels.toTypedArray(), selected) { dialog, which ->
                dialog.dismiss()
                onPick(which)
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    /**
     * Reports what actually happened the last time the box was switched on, not what we think
     * might happen. Android blocks an app in the background from putting an activity on screen,
     * and it does so silently, so the only honest source is [BootLog] - written by the receiver
     * and confirmed by the screen it asked for.
     *
     * When the start was blocked, the overlay permission lifts the restriction, so the screen
     * offers the Android settings page for it as well as the adb line. Not every box has that
     * page; if it is missing, the adb line is still there.
     */
    private fun showAutostartState() {
        val note = findViewById<TextView>(R.id.autostartNote)
        val button = findViewById<Button>(R.id.autostartSettings)
        findViewById<TextView>(R.id.autostartTitle).visibility = View.VISIBLE
        note.visibility = View.VISIBLE

        val last = BootLog.last(this)
        var blocked = false
        note.text = when (last?.outcome) {
            BootLog.Outcome.STARTED -> getString(R.string.autostart_started, last.whenText)
            BootLog.Outcome.ATTEMPTED -> {
                blocked = true
                getString(R.string.autostart_attempted, last.whenText)
            }
            BootLog.Outcome.REFUSED -> {
                blocked = true
                getString(R.string.autostart_refused, last.whenText, last.detail)
            }
            BootLog.Outcome.NO_PROFILE -> getString(R.string.autostart_no_profile)
            null -> getString(R.string.autostart_untested)
        }

        if (blocked && !BootReceiver.canStartFromBackground(this)) {
            note.append("\n\n" + getString(R.string.autostart_permission_hint, packageName))
            button.visibility = View.VISIBLE
            button.setOnClickListener { openOverlaySettings() }
        } else {
            button.visibility = View.GONE
        }
    }

    /** The "display over other apps" page, falling back to this app's own settings page. */
    private fun openOverlaySettings() {
        val targets = listOf(
            Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")),
            Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION),
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")),
        )
        for (intent in targets) {
            try {
                startActivity(intent)
                return
            } catch (e: ActivityNotFoundException) {
                Native.nativeLog(TAG, "no ${intent.action} on this box")
            }
        }
        Toast.makeText(this, R.string.settings_not_available, Toast.LENGTH_LONG).show()
    }

    private companion object {
        const val TAG = "BoxToRDP"
        const val STATE_UI_FOCUS = "uiFocus"

        /** Minutes, and the label for them. 0 is "leave it open", the default. */
        val BACKGROUND_CHOICES = listOf(
            0 to R.string.background_forever,
            15 to R.string.minutes_15,
            30 to R.string.minutes_30,
            60 to R.string.hours_1,
            120 to R.string.hours_2,
            240 to R.string.hours_4,
        )
    }

    override fun onPause() {
        super.onPause()
        val chosen = BACKGROUND_CHOICES.getOrNull(backgroundIndex)?.first ?: 0
        if (chosen != ProfileStore.backgroundMinutes) ProfileStore.setBackgroundMinutes(this, chosen)
    }

    private fun appVersion(): String = try {
        packageManager.getPackageInfo(packageName, 0).versionName ?: ""
    } catch (e: Exception) {
        ""
    }
}
