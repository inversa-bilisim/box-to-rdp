// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 Inversa

package tr.inversa.boxtordp

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.text.SpannableString
import android.text.Spanned
import android.text.TextUtils
import android.text.style.ForegroundColorSpan
import android.view.DragEvent
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.view.inputmethod.InputMethodManager
import android.widget.ImageButton
import android.widget.EditText
import android.widget.Toast
import kotlin.math.abs
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView

/**
 * The screen the launcher opens. Monitor first (0.35): a menu bar along the top - New connection,
 * Connection templates, Users and Settings side by side, the logo at the right end - a quick
 * connection row under it, and the saved connections as
 * tiles, each with the last picture of its remote desktop. Everything that is filled in happens on
 * a panel sliding in from the right ([Flyout]).
 *
 * Three ways into a session, in this order of precedence:
 *  - intent extras ("--es host ..." from adb, the test loop in DENEME.md). They override whatever
 *    is stored, for that session only, and are never written to disk.
 *  - the connection marked "connect on startup".
 *  - the user clicking a tile.
 *
 * While nobody has said how the box is used, the first visit to the list asks ([UiModeActivity]).
 */
class MainActivity : Activity() {

    private lateinit var grid: LinearLayout
    private lateinit var flyout: Flyout

    // Both survive recreate() (a menu size change rebuilds this screen). Losing autoConnected
    // there would connect again as soon as a session ends - the loop autoConnect() exists to avoid.
    private var autoConnected = false
    private var askedUiMode = false

    /** The menu size this instance was built with; a different one in onResume rebuilds it. */
    private var builtScale = 100

    override fun attachBaseContext(base: Context) {
        super.attachBaseContext(base)
        UiScale.attach(this, base)
        builtScale = UiScale.percent(base)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        autoConnected = savedInstanceState?.getBoolean(STATE_AUTO_CONNECTED) ?: false
        askedUiMode = savedInstanceState?.getBoolean(STATE_ASKED_UI_MODE) ?: false
        if (!uiLogged) {
            uiLogged = true
            Native.nativeLog(TAG, UiScale.describe(this))
        }

        // an adb-driven session must not be interrupted by this screen at all
        if (intent.hasExtra("host")) {
            startSession(Intent(this, SessionActivity::class.java).putExtras(intent))
            finish()
            return
        }

        if (intent.getBooleanExtra(EXTRA_FROM_BOOT, false)) {
            // Proof that the boot start was not dropped. BootReceiver can only say it asked.
            Native.nativeLog(TAG, "started by the box")
            BootLog.record(this, BootLog.Outcome.STARTED)
        }

        setContentView(R.layout.activity_main)
        findViewById<TextView>(R.id.wordmark).text = wordmark()
        setUpQuickConnect()
        grid = findViewById(R.id.grid)
        flyout = Flyout(this, findViewById(R.id.content))

        findViewById<Button>(R.id.menuNew).setOnClickListener { edit(null) }
        findViewById<Button>(R.id.menuTemplates).setOnClickListener {
            flyout.open(Panels.templates(this, flyout)) { render() }
        }
        findViewById<Button>(R.id.menuUsers).setOnClickListener {
            // a user's name or password feeds the tiles' second line, so redraw on the way out
            flyout.open(Panels.users(this, flyout)) { render() }
        }
        findViewById<Button>(R.id.menuSettings).setOnClickListener {
            startActivity(Intent(this, SettingsActivity::class.java))
        }
        findViewById<ImageButton>(R.id.menuKeyboard).setOnClickListener { toggleKeyboard() }
        findViewById<ImageButton>(R.id.menuMode).apply {
            val tv = UiScale.tvMode(this@MainActivity)
            setImageResource(if (tv) R.drawable.ic_mode_tv else R.drawable.ic_mode_desk)
            contentDescription = getString(if (tv) R.string.mode_to_desk else R.string.mode_to_tv)
            tooltipText = contentDescription
            setOnClickListener { toggleUiMode() }
        }
        showKeyboardButton()

        // the column count follows the width, which is only known after layout and changes with it
        grid.addOnLayoutChangeListener { _, l, _, r, _, ol, _, or, _ ->
            if (r - l != or - ol) grid.post { render() }
        }
    }

    override fun onResume() {
        super.onResume()
        ProfileStore.invalidate()
        if (UiScale.percent(this) != builtScale) {
            // changed in Settings or answered in UiModeActivity
            recreate()
            return
        }
        // the keyboard may have been set in Settings
        showKeyboardButton()
        // a session that just ended has left a new picture behind
        render()
        credentialsRejected?.let { id ->
            credentialsRejected = null
            if (id == SessionActivity.QUICK_PROFILE_ID) {
                quickProfile?.let { askAndConnect(it, getString(R.string.cred_rejected)) }
                return
            }
            ProfileStore.byId(this, id)?.let { profile ->
                CredentialPrompt.show(this, profile, getString(R.string.cred_rejected)) { u, d, p ->
                    startSession(SessionActivity.intentFor(this, profile, user = u, domain = d, password = p))
                }
                return
            }
        }
        if (autoConnect()) return
        askUiMode()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(STATE_AUTO_CONNECTED, autoConnected)
        outState.putBoolean(STATE_ASKED_UI_MODE, askedUiMode)
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (::flyout.isInitialized && flyout.isOpen && flyout.handleKey(event)) return true
        return super.dispatchKeyEvent(event)
    }

    /**
     * Once per launch, and only when the list is actually on screen: a box that connects by
     * itself is asked when its session ends and the list comes up, not before.
     */
    private fun askUiMode() {
        if (askedUiMode || ProfileStore.uiMode.isNotEmpty()) return
        askedUiMode = true
        startActivity(Intent(this, UiModeActivity::class.java))
    }

    /**
     * Once per launch: starting a box straight into its session is the whole point.
     *
     * Once per launch and not once per visit, because the session comes back here when it ends.
     * Connecting again at that moment would trap the user in a loop they cannot leave with a
     * remote control.
     *
     * True if it started the session just now.
     */
    private fun autoConnect(): Boolean {
        if (autoConnected) return false
        val profile = ProfileStore.startupProfile(this)
        if (profile == null) {
            // logged rather than silent: "it did not connect by itself" is otherwise impossible to
            // tell apart from "nothing was set" without opening the editor
            Native.nativeLog(TAG, "no startup connection set, showing the list")
            return false
        }
        if (!profile.isUsable()) {
            Native.nativeLog(TAG, "startup connection '${profile.label()}' has no server address")
            return false
        }
        autoConnected = true
        Native.nativeLog(TAG, "connecting to '${profile.label()}' on startup")
        connect(profile, auto = true)
        return true
    }

    // ------------------------------------------------------------------ quick connection

    /**
     * Address, port, user and Connect along the top: a connection with the default options that is
     * not saved anywhere - for the one-off server. Enter in any of the fields connects.
     */
    private fun setUpQuickConnect() {
        val host = findViewById<EditText>(R.id.quickHost)
        val port = findViewById<EditText>(R.id.quickPort)
        val user = findViewById<EditText>(R.id.quickUser)
        UiScale.applyKeyboard(host.rootView)
        val connect = {
            val address = host.text.toString().trim()
            if (address.isEmpty()) {
                Toast.makeText(this, R.string.host_required, Toast.LENGTH_SHORT).show()
                host.requestFocus()
            } else {
                val typedUser = user.text.toString().trim()
                val defaults = Options.freshProfile(this)
                val quick = Profile(
                    id = SessionActivity.QUICK_PROFILE_ID,
                    name = address,
                    host = address,
                    port = port.text.toString().trim().toIntOrNull()?.takeIf { it in 1..65535 } ?: 3389,
                    user = typedUser.substringAfter('\\'),
                    domain = if ('\\' in typedUser) typedUser.substringBefore('\\') else "",
                    keyboard = defaults.keyboard,
                )
                quickProfile = quick
                Native.nativeLog(TAG, "quick connection to ${quick.host}:${quick.port}")
                askAndConnect(quick, getString(R.string.cred_quick))
            }
        }
        findViewById<Button>(R.id.quickConnect).setOnClickListener { connect() }
        listOf(host, port, user).forEach { field ->
            field.setOnKeyListener { _, keyCode, event ->
                val enter = keyCode == KeyEvent.KEYCODE_ENTER || keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER
                if (enter && event.action == KeyEvent.ACTION_UP) connect()
                enter
            }
        }
    }

    /** A quick connection always asks for the password: there is none stored for it. */
    private fun askAndConnect(quick: Profile, message: String) {
        CredentialPrompt.show(this, quick, message, canSave = false) { u, d, p ->
            startSession(SessionActivity.intentFor(this, quick, user = u, domain = d, password = p))
        }
    }

    // ------------------------------------------------------------------ desk / TV

    /**
     * The mode button in the menu bar: the same as changing "Kullanım" in Settings - the other
     * mode at its default size, and this screen rebuilt at that size (sahibinin isteği, 0.47).
     * The keyboard follows when it is set to "by use".
     */
    private fun toggleUiMode() {
        val mode = if (UiScale.tvMode(this)) UiScale.DESK else UiScale.TV
        ProfileStore.setUi(this, mode, UiScale.defaultFor(mode))
        Native.nativeLog(TAG, "menus: used '$mode', size ${UiScale.defaultFor(mode)}% (menu bar)")
        Toast.makeText(this, if (mode == UiScale.TV) R.string.mode_now_tv else R.string.mode_now_desk, Toast.LENGTH_SHORT).show()
        recreate()
    }

    // ------------------------------------------------------------------ on-screen keyboard

    /**
     * The keyboard button in the menu bar: on-screen keyboard on or off for our screens, saved
     * (the same setting as in Settings). Off also closes one that is up.
     */
    private fun toggleKeyboard() {
        val show = !UiScale.softKeyboard(this)
        ProfileStore.setSoftKeyboard(this, if (show) UiScale.KEYBOARD_SHOW else UiScale.KEYBOARD_HIDE)
        Native.nativeLog(TAG, "on-screen keyboard: ${if (show) "shown" else "hidden"} (menu bar)")
        val imm = getSystemService(InputMethodManager::class.java)
        if (!show) imm?.hideSoftInputFromWindow(window.decorView.windowToken, 0)
        // a field that already has the focus takes the new setting at once
        (currentFocus as? TextField)?.let { imm?.restartInput(it) }
        showKeyboardButton()
        Toast.makeText(this, if (show) R.string.keyboard_on else R.string.keyboard_off, Toast.LENGTH_SHORT).show()
    }

    private fun showKeyboardButton() {
        val on = UiScale.softKeyboard(this)
        findViewById<ImageButton>(R.id.menuKeyboard).apply {
            setImageResource(if (on) R.drawable.ic_keyboard else R.drawable.ic_keyboard_off)
            contentDescription = getString(if (on) R.string.keyboard_hide else R.string.keyboard_show)
            tooltipText = contentDescription
        }
    }

    // ------------------------------------------------------------------ tiles

    private fun render() {
        val profiles = ProfileStore.profiles(this)
        findViewById<TextView>(R.id.empty).visibility =
            if (profiles.isEmpty()) View.VISIBLE else View.GONE
        grid.removeAllViews()
        val width = grid.width
        if (width == 0 || profiles.isEmpty()) return

        val gap = dp(14)
        val minWidth = if (UiScale.tvMode(this)) TILE_MIN_DP_TV else TILE_MIN_DP
        val columns = ((width + gap) / (dp(minWidth) + gap)).coerceAtLeast(1)
        val tileWidth = (width - gap * (columns - 1)) / columns
        val startupId = ProfileStore.startupProfile(this)?.id
        val inflater = LayoutInflater.from(this)

        profiles.chunked(columns).forEachIndexed { rowIndex, chunk ->
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            for (column in 0 until columns) {
                val profile = chunk.getOrNull(column)
                val cell: View = if (profile != null) {
                    tile(inflater, row, profile, tileWidth, profile.id == startupId)
                } else {
                    View(this) // keeps the last row's tiles the same size as the others
                }
                row.addView(cell, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (column < columns - 1) marginEnd = gap
                })
            }
            grid.addView(row, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { if (rowIndex > 0) topMargin = gap })
        }
    }

    private fun tile(inflater: LayoutInflater, parent: ViewGroup, profile: Profile, width: Int, startup: Boolean): View {
        val v = inflater.inflate(R.layout.view_tile, parent, false)
        v.findViewById<TextView>(R.id.title).text = profile.label()
        v.findViewById<TextView>(R.id.address).text =
            if (profile.port == 3389) profile.host else "${profile.host}:${profile.port}"
        v.findViewById<TextView>(R.id.user).text = userLine(profile)
        v.findViewById<View>(R.id.startup).visibility = if (startup) View.VISIBLE else View.GONE

        val picture = Thumbnails.load(this, profile.id)
        if (picture != null) {
            val thumb = v.findViewById<ImageView>(R.id.thumb)
            thumb.setImageBitmap(picture)
            thumb.layoutParams = thumb.layoutParams.apply { height = width * 9 / 16 }
            thumb.visibility = View.VISIBLE
            v.findViewById<View>(R.id.icon).visibility = View.GONE
            // the picture's square corners would stick out of the tile's rounded ones
            v.findViewById<View>(R.id.top).clipToOutline = true
        }

        v.setOnClickListener { connect(profile) }
        // The remote's OK connects, as a click does. Held for 1 second (3 until 0.48, 2 in 0.49) it opens the list of what
        // can be done with the connection instead, the same as ⋮ (sahibinin isteği, 0.46). Enter
        // counts too: some remotes send it for OK.
        var menuShown = false
        val openMenu = Runnable { menuShown = true; more(profile, startup) }
        v.setOnKeyListener { view, keyCode, event ->
            val ok = keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_ENTER ||
                keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER
            if (!ok) return@setOnKeyListener false
            when (event.action) {
                KeyEvent.ACTION_DOWN -> if (event.repeatCount == 0) {
                    menuShown = false
                    view.postDelayed(openMenu, OK_HOLD_MS)
                }
                KeyEvent.ACTION_UP -> {
                    view.removeCallbacks(openMenu)
                    if (!menuShown && !event.isCanceled) connect(profile)
                    menuShown = false
                }
            }
            true
        }
        // focus moved away mid-press (the key-up then goes elsewhere): no menu later out of nowhere
        v.setOnFocusChangeListener { view, focused -> if (!focused) view.removeCallbacks(openMenu) }
        v.setOnTouchListener(DragStarter(profile.id))
        v.setOnDragListener { target, e -> onTileDrag(target, profile.id, e) }
        v.findViewById<Button>(R.id.more).setOnClickListener { more(profile, startup) }
        return v
    }

    // ------------------------------------------------------------------ moving tiles

    /** The connection being dragged, while a drag is on. */
    private var draggingId: String? = null

    /**
     * Pressing a tile and moving starts dragging it at once, the way a desktop does - not after a
     * long press. A press that does not move stays a click and connects.
     */
    private inner class DragStarter(private val id: String) : View.OnTouchListener {
        private var downX = 0f
        private var downY = 0f
        private val slop = ViewConfiguration.get(this@MainActivity).scaledTouchSlop * 2

        override fun onTouch(v: View, e: MotionEvent): Boolean {
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = e.x
                    downY = e.y
                }
                MotionEvent.ACTION_MOVE -> {
                    val moved = abs(e.x - downX) > slop || abs(e.y - downY) > slop
                    if (draggingId == null && moved && !flyout.isOpen) {
                        draggingId = id
                        v.isPressed = false
                        v.cancelLongPress()
                        v.startDragAndDrop(ClipData.newPlainText("connection", id), View.DragShadowBuilder(v), id, 0)
                        v.alpha = 0.35f
                        return true
                    }
                }
            }
            return false
        }
    }

    /** Every tile is a drop target: dropping one tile on another puts it in that one's place. */
    private fun onTileDrag(target: View, targetId: String, e: DragEvent): Boolean {
        val dragged = e.localState as? String ?: return false
        when (e.action) {
            DragEvent.ACTION_DRAG_STARTED -> return true
            DragEvent.ACTION_DRAG_ENTERED -> if (dragged != targetId) {
                target.scaleX = 1.05f
                target.scaleY = 1.05f
            }
            DragEvent.ACTION_DRAG_EXITED -> {
                target.scaleX = 1f
                target.scaleY = 1f
            }
            DragEvent.ACTION_DROP -> {
                if (dragged != targetId) {
                    ProfileStore.move(this, dragged, targetId)
                    Native.nativeLog(TAG, "connection moved")
                }
                return true
            }
            DragEvent.ACTION_DRAG_ENDED -> {
                target.scaleX = 1f
                target.scaleY = 1f
                target.alpha = 1f
                // every tile hears this; the first one redraws, in the new order if there is one
                if (draggingId != null) {
                    draggingId = null
                    grid.post { render() }
                }
            }
        }
        return true
    }

    /** DOMAIN\user of the linked or typed-in user; says so when Windows will have to ask. */
    private fun userLine(profile: Profile): String {
        ProfileStore.userById(this, profile.userId)?.let { return it.label() }
        if (profile.user.isBlank()) return getString(R.string.tile_no_user)
        return if (profile.domain.isBlank()) profile.user else "${profile.domain}\\${profile.user}"
    }

    /** The ⋮ on a tile. A dialog, not a popup menu: see ChoiceRow. */
    private fun more(profile: Profile, startup: Boolean) {
        val all = ProfileStore.profiles(this)
        val at = all.indexOfFirst { it.id == profile.id }
        val actions = listOfNotNull<Pair<Int, () -> Unit>>(
            R.string.connect to { connect(profile) },
            R.string.edit to { edit(profile) },
            R.string.duplicate to { duplicate(profile) },
            // dragging needs a mouse; these do the same from the keyboard (and later the remote)
            if (at > 0) R.string.move_left to { ProfileStore.shift(this, profile.id, -1); render() } else null,
            if (at in 0 until all.size - 1) R.string.move_right to { ProfileStore.shift(this, profile.id, 1); render() } else null,
            (if (startup) R.string.startup_off else R.string.startup_on) to {
                ProfileStore.setStartupProfile(this, if (startup) "" else profile.id)
                render()
            },
            R.string.delete to { confirmDelete(profile) },
        )
        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle(profile.label())
            .setItems(actions.map { getString(it.first) }.toTypedArray()) { _, which -> actions[which].second() }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    /** The copy opens in the editor at once: it is made to be changed. */
    private fun duplicate(profile: Profile) {
        val copy = ProfileStore.duplicate(this, profile.id, getString(R.string.duplicate_name, profile.label())) ?: return
        Native.nativeLog(TAG, "duplicated '${profile.label()}'")
        render()
        edit(copy)
    }

    private fun confirmDelete(profile: Profile) {
        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle(profile.label())
            .setMessage(R.string.connection_delete_confirm)
            .setPositiveButton(R.string.delete) { _, _ ->
                ProfileStore.remove(this, profile.id)
                Thumbnails.delete(this, profile.id)
                render()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    // ------------------------------------------------------------------ actions

    /**
     * Without a saved password the password is asked first, as mstsc does: with Network Level
     * Authentication (the Windows default) the server will not even show its sign-in screen.
     */
    private fun connect(profile: Profile, auto: Boolean = false) {
        if (!profile.isUsable()) {
            edit(profile)
            return
        }
        if (ProfileStore.resolved(this, profile).password.isEmpty()) {
            Native.nativeLog(TAG, "no password saved for '${profile.label()}', asking")
            CredentialPrompt.show(this, profile, getString(R.string.cred_missing)) { u, d, p ->
                startSession(SessionActivity.intentFor(this, profile, auto, user = u, domain = d, password = p))
            }
            return
        }
        startSession(SessionActivity.intentFor(this, profile, auto))
    }

    private fun startSession(intent: Intent) {
        intent.getStringExtra("host")?.let { host ->
            // the address field's list of earlier addresses (ConnectionWizard)
            if (intent.hasExtra(SessionActivity.EXTRA_PROFILE_ID)) {
                ProfileStore.rememberHost(this, host, intent.getIntExtra("port", 3389))
            }
        }
        try {
            startActivity(intent)
        } catch (e: Exception) {
            Native.nativeLog(TAG, "could not start the session: ${e.javaClass.simpleName}: ${e.message}")
        }
    }

    private fun edit(profile: Profile?) {
        if (flyout.isOpen) return
        ConnectionWizard(this, flyout, profile).start { render() }
    }

    /** "Box" green, "to" white, "RDP" blue: the colours of the logo (brand/README.md). */
    private fun wordmark(): CharSequence {
        fun part(text: String, color: Int) = SpannableString(text).apply {
            setSpan(ForegroundColorSpan(getColor(color)), 0, text.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        return TextUtils.concat(
            part("Box ", R.color.accent_green), part("to ", R.color.text_primary), part("RDP", R.color.accent_blue)
        )
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()

    companion object {
        private const val TAG = "BoxToRDP"

        /**
         * Set by SessionActivity when Windows turned the user or password down; the connection
         * screen asks for them as soon as it is back in front.
         */
        @Volatile var credentialsRejected: String? = null

        /** The last quick connection, so a rejected password can be asked again. Memory only. */
        private var quickProfile: Profile? = null

        /** Set by [BootReceiver]; only there so the log says why the app came up by itself. */
        const val EXTRA_FROM_BOOT = "fromBoot"

        private const val STATE_AUTO_CONNECTED = "autoConnected"
        private const val STATE_ASKED_UI_MODE = "askedUiMode"

        /** How long OK is held on a tile before its list opens instead of connecting. */
        private const val OK_HOLD_MS = 1000L

        /** Tiles are at least this wide; the rest of the width goes to more columns. */
        private const val TILE_MIN_DP = 230

        /**
         * In TV mode the screens run at the box's own size (100%), so 230 dp gave three tiles a row
         * that the owner found far too big (0.41). 160 dp gives five on a 1080p box: still larger
         * on the panel than the desk tiles at 60%, as a sofa needs.
         */
        private const val TILE_MIN_DP_TV = 160

        /** The menu size line goes to the log once per process, not once per screen. */
        private var uiLogged = false
    }
}
