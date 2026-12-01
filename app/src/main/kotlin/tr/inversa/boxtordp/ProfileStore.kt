// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 Inversa

package tr.inversa.boxtordp

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream

/**
 * Saved profiles, as one JSON document in the app's private files directory.
 *
 * No storage library is pulled in for this: the data is a handful of profiles, org.json ships with
 * the framework, and the project deliberately carries no third-party dependencies. Writes go to a
 * temporary file and are renamed over the real one, so a box that loses power mid-write keeps the
 * previous version instead of a truncated one.
 *
 * The same file holds the saved users ([Credential]) and the connection templates ([Template]),
 * so one write keeps all of it consistent - a connection never points at a user that a separate,
 * half-written file forgot.
 *
 * Passwords are stored as ciphertext produced by [Secrets]; the plain text exists only in memory.
 */
object ProfileStore {

    private const val FILE = "profiles.json"
    private const val MAX_RECENT_HOSTS = 15
    private const val TAG = "ProfileStore"

    /** Which profile the app connects to by itself on start. Empty means "just show the list". */
    var startupProfileId: String = ""
        private set

    /**
     * How long a session may stay connected while the app is in the background, in minutes.
     * 0 means "as long as it likes", which is the default.
     *
     * This is not about keeping our process alive - Android decides that, and the session survives
     * being killed because the Windows session stays open on the server and we reconnect into it.
     * It is about when the server should be allowed to put the session away.
     */
    var backgroundMinutes: Int = 0
        private set

    /**
     * How the box is used, chosen once on first start ([UiModeActivity]) and changeable in
     * Settings: [UiScale.DESK] (monitor, keyboard and mouse) or [UiScale.TV] (remote control).
     * Empty until the question has been answered.
     */
    var uiMode: String = ""
        private set

    /** Size of our own screens in percent of the box's density; 0 means the mode's default. */
    var uiScale: Int = 0
        private set

    /** On-screen keyboard on our own screens ([UiScale.softKeyboard]); empty = by use. */
    var softKeyboard: String = ""
        private set

    /** Layout for typing into our own text fields ([LocalKeyboard]); empty = automatic. */
    var localKeyboard: String = ""
        private set

    /** An address typed before, for the list under the address field. */
    class RecentHost(val host: String, val port: Int) {
        fun label() = if (port == 3389) host else "$host:$port"
    }

    private var recentHosts: MutableList<RecentHost> = mutableListOf()

    /** Resolutions added by hand ("1600x900"), offered next to the standard ones. */
    private var customSizes: MutableList<String> = mutableListOf()

    private var cache: MutableList<Profile>? = null
    private var users: MutableList<Credential> = mutableListOf()
    private var templates: MutableList<Template> = mutableListOf()

    fun profiles(context: Context): MutableList<Profile> {
        cache?.let { return it }
        val loaded = read(context)
        cache = loaded
        return loaded
    }

    fun byId(context: Context, id: String?): Profile? =
        if (id.isNullOrEmpty()) null else profiles(context).firstOrNull { it.id == id }

    /**
     * The profile to connect to on startup, or null if there is none.
     *
     * Always go through this rather than reading [startupProfileId] directly: that field is only
     * filled in when the file is read, and [byId] short-circuits on an empty id without reading
     * anything. In a fresh process - which is exactly what BootReceiver runs in - the pair
     * "byId(context, startupProfileId)" therefore always answered null, and the box never started
     * itself (0.21, cihazda görüldü). Reading the store first removes the ordering trap for good.
     */
    fun startupProfile(context: Context): Profile? {
        profiles(context)
        return byId(context, startupProfileId)
    }

    /** Same reason as [startupProfile]: the id is worthless until the file has been read. */
    fun isStartupProfile(context: Context, id: String): Boolean {
        profiles(context)
        return startupProfileId == id
    }

    fun put(context: Context, profile: Profile) {
        val list = profiles(context)
        val index = list.indexOfFirst { it.id == profile.id }
        if (index >= 0) list[index] = profile else list.add(profile)
        write(context, list)
    }

    /**
     * "Çoğalt": a new connection with everything of [id] (password and linked user included) under
     * [name], placed right after it. The picture is not copied - two identical tiles would be
     * impossible to tell apart.
     */
    fun duplicate(context: Context, id: String, name: String): Profile? {
        val list = profiles(context)
        val index = list.indexOfFirst { it.id == id }
        if (index < 0) return null
        val o = list[index]
        val copy = Profile(
            name = name, host = o.host, port = o.port, user = o.user, domain = o.domain,
            password = o.password, userId = o.userId, width = o.width, height = o.height,
            gfx = o.gfx, keyboard = o.keyboard, cursorScale = o.cursorScale, scale = o.scale,
            sound = o.sound, menuAnimations = o.menuAnimations, windowDrag = o.windowDrag,
            drives = o.drives,
        )
        list.add(index + 1, copy)
        write(context, list)
        return copy
    }

    // ------------------------------------------------------------------ users

    fun users(context: Context): List<Credential> {
        profiles(context)
        return users
    }

    fun userById(context: Context, id: String?): Credential? =
        if (id.isNullOrEmpty()) null else users(context).firstOrNull { it.id == id }

    /** How many connections log on as this user. Shown in the list and before a delete. */
    fun connectionsUsing(context: Context, userId: String): Int =
        profiles(context).count { it.userId == userId }

    fun putUser(context: Context, user: Credential) {
        val list = profiles(context)
        val index = users.indexOfFirst { it.id == user.id }
        if (index >= 0) users[index] = user else users.add(user)
        write(context, list)
    }

    /**
     * Connections that used it fall back to their own (usually empty) user and password, so the
     * Windows logon screen asks. Nothing is copied over: a deleted account should stop working.
     */
    fun removeUser(context: Context, id: String) {
        val list = profiles(context)
        if (!users.removeAll { it.id == id }) return
        list.filter { it.userId == id }.forEach { it.userId = "" }
        write(context, list)
    }

    /**
     * The connection as the session needs it: with the linked user's name, domain and password
     * when it has one. Always start a session from this, never from the stored profile directly.
     */
    fun resolved(context: Context, profile: Profile): Profile {
        val user = userById(context, profile.userId) ?: return profile
        return profile.copy().apply {
            this.user = user.user
            domain = user.domain
            password = user.password
        }
    }

    // ------------------------------------------------------------------ recent addresses

    /** Most recent first. */
    fun recentHosts(context: Context): List<RecentHost> {
        profiles(context)
        return recentHosts
    }

    /** Called when a connection is saved and when one is started. */
    fun rememberHost(context: Context, host: String, port: Int) {
        if (host.isBlank()) return
        val list = profiles(context)
        recentHosts.removeAll { it.host.equals(host, ignoreCase = true) && it.port == port }
        recentHosts.add(0, RecentHost(host, port))
        while (recentHosts.size > MAX_RECENT_HOSTS) recentHosts.removeAt(recentHosts.size - 1)
        write(context, list)
    }

    /** "Unut" next to an address. Connections using it are not touched. */
    fun forgetHost(context: Context, host: String, port: Int) {
        val list = profiles(context)
        if (recentHosts.removeAll { it.host.equals(host, ignoreCase = true) && it.port == port }) write(context, list)
    }

    // ------------------------------------------------------------------ resolutions

    fun customSizes(context: Context): List<String> {
        profiles(context)
        return customSizes
    }

    /** "Yeni çözünürlük ekle": kept for every connection and template from then on. */
    fun addCustomSize(context: Context, size: String) {
        val list = profiles(context)
        if (customSizes.contains(size)) return
        customSizes.add(size)
        write(context, list)
    }

    // ------------------------------------------------------------------ templates

    fun templates(context: Context): List<Template> {
        profiles(context)
        return templates
    }

    fun putTemplate(context: Context, template: Template) {
        val list = profiles(context)
        val index = templates.indexOfFirst { it.id == template.id }
        if (index >= 0) templates[index] = template else templates.add(template)
        write(context, list)
    }

    fun removeTemplate(context: Context, id: String) {
        val list = profiles(context)
        if (templates.removeAll { it.id == id }) write(context, list)
    }

    // ------------------------------------------------------------------ connections

    /**
     * Puts connection [id] where [targetId] is, the others shifting along - what dropping one tile
     * on another does. The list order is the order of the tiles.
     */
    fun move(context: Context, id: String, targetId: String) {
        val list = profiles(context)
        val from = list.indexOfFirst { it.id == id }
        val to = list.indexOfFirst { it.id == targetId }
        if (from < 0 || to < 0 || from == to) return
        list.add(to, list.removeAt(from))
        write(context, list)
    }

    /** One place left (-1) or right (+1); the keyboard's way of doing [move]. */
    fun shift(context: Context, id: String, by: Int) {
        val list = profiles(context)
        val from = list.indexOfFirst { it.id == id }
        val to = from + by
        if (from < 0 || to !in list.indices) return
        list.add(to, list.removeAt(from))
        write(context, list)
    }

    fun remove(context: Context, id: String) {
        val list = profiles(context)
        if (!list.removeAll { it.id == id }) return
        if (startupProfileId == id) startupProfileId = ""
        write(context, list)
    }

    // The setters below read the store before touching the field. The other way round, a store
    // that had not been read yet (fresh process, or right after invalidate()) loaded the file
    // inside profiles() and put the old value back over the new one before it was written.

    fun setStartupProfile(context: Context, id: String) {
        val list = profiles(context)
        startupProfileId = id
        write(context, list)
    }

    fun setBackgroundMinutes(context: Context, minutes: Int) {
        val list = profiles(context)
        backgroundMinutes = minutes
        write(context, list)
    }

    fun setLocalKeyboard(context: Context, layout: String) {
        val list = profiles(context)
        localKeyboard = layout
        write(context, list)
    }

    fun setSoftKeyboard(context: Context, value: String) {
        val list = profiles(context)
        softKeyboard = value
        write(context, list)
    }

    fun setUi(context: Context, mode: String, scale: Int) {
        val list = profiles(context)
        uiMode = mode
        uiScale = scale
        write(context, list)
    }

    /**
     * Forgets every server certificate accepted so far, by removing FreeRDP's own trust store.
     * The next connection asks again. The way out of a box that was told to trust the wrong
     * certificate once.
     */
    fun forgetTrustedCertificates(context: Context): Boolean {
        // FreeRDP keeps these under $HOME/.config/freerdp, and HOME is filesDir - but where exactly
        // is its business, not ours, so the whole private directory is searched by name instead of
        // a path being assumed. A wrong guess here would leave the button doing nothing quietly.
        var removed = false
        context.filesDir.walkTopDown().forEach { f ->
            if (f.isFile && f.name.startsWith("known_hosts") && f.delete()) removed = true
        }
        return removed
    }

    // ------------------------------------------------------------------ disk

    private fun file(context: Context) = File(context.filesDir, FILE)

    private fun read(context: Context): MutableList<Profile> {
        val f = file(context)
        if (!f.exists()) {
            // Says the difference between "nothing was ever saved" and "what was saved is gone",
            // which is the whole question after a box has had its power pulled.
            Native.nativeLog(TAG, "no profiles.json yet, starting empty")
            users = mutableListOf()
            templates = mutableListOf()
            recentHosts = mutableListOf()
            customSizes = mutableListOf()
            return mutableListOf()
        }
        return try {
            val root = JSONObject(f.readText())
            startupProfileId = root.optString("startupProfileId")
            backgroundMinutes = root.optInt("backgroundMinutes", 0)
            uiMode = root.optString("uiMode")
            uiScale = root.optInt("uiScale", 0)
            localKeyboard = root.optString("localKeyboard")
            softKeyboard = root.optString("softKeyboard")
            users = mutableListOf()
            root.optJSONArray("users")?.let { a ->
                for (i in 0 until a.length()) {
                    val o = a.getJSONObject(i)
                    users.add(Credential.fromJson(o).apply {
                        password = Secrets.decrypt(Profile.storedPassword(o)).orEmpty()
                    })
                }
            }
            templates = mutableListOf()
            root.optJSONArray("templates")?.let { a ->
                for (i in 0 until a.length()) templates.add(Template.fromJson(a.getJSONObject(i)))
            }
            customSizes = mutableListOf()
            root.optJSONArray("customSizes")?.let { a ->
                for (i in 0 until a.length()) customSizes.add(a.optString(i))
            }
            recentHosts = mutableListOf()
            root.optJSONArray("recentHosts")?.let { a ->
                for (i in 0 until a.length()) {
                    val o = a.getJSONObject(i)
                    recentHosts.add(RecentHost(o.optString("host"), o.optInt("port", 3389)))
                }
            }
            val array = root.optJSONArray("profiles") ?: JSONArray()
            val list = mutableListOf<Profile>()
            for (i in 0 until array.length()) {
                val o = array.getJSONObject(i)
                val profile = Profile.fromJson(o)
                profile.password = Secrets.decrypt(Profile.storedPassword(o)).orEmpty()
                list.add(profile)
            }
            if (!root.has("recentHosts")) {
                // first read after 0.39: start the list with the addresses already in use
                list.filter { it.host.isNotBlank() }
                    .distinctBy { "${it.host.lowercase()}:${it.port}" }
                    .forEach { recentHosts.add(RecentHost(it.host, it.port)) }
            }
            Native.nativeLog(
                TAG,
                "read ${list.size} connection(s), ${users.size} user(s), ${templates.size} template(s), startup='" +
                    (list.firstOrNull { it.id == startupProfileId }?.label() ?: "none") + "'"
            )
            list
        } catch (e: Exception) {
            // a corrupted file must not brick the app; the user still gets an empty list and a
            // working "add profile" button, and the bad file is kept for diagnosis
            Native.nativeLog(TAG, "profiles.json unreadable (${e.javaClass.simpleName}: ${e.message}), starting empty")
            runCatching { f.renameTo(File(context.filesDir, "$FILE.broken")) }
            recentHosts = mutableListOf()
            customSizes = mutableListOf()
            users = mutableListOf()
            templates = mutableListOf()
            mutableListOf()
        }
    }

    private fun write(context: Context, list: List<Profile>) {
        val array = JSONArray()
        list.forEach { array.put(it.toJson(Secrets.encrypt(it.password))) }
        val root = JSONObject().apply {
            put("startupProfileId", startupProfileId)
            put("backgroundMinutes", backgroundMinutes)
            put("uiMode", uiMode)
            put("uiScale", uiScale)
            put("localKeyboard", localKeyboard)
            put("softKeyboard", softKeyboard)
            put("profiles", array)
            put("users", JSONArray().apply { users.forEach { put(it.toJson(Secrets.encrypt(it.password))) } })
            put("templates", JSONArray().apply { templates.forEach { put(it.toJson()) } })
            put("customSizes", JSONArray().apply { customSizes.forEach { put(it) } })
            put("recentHosts", JSONArray().apply {
                recentHosts.forEach { put(JSONObject().put("host", it.host).put("port", it.port)) }
            })
        }
        val target = file(context)
        val temp = File(context.filesDir, "$FILE.tmp")
        try {
            // Written, forced to the flash, and only then renamed over the real file.
            //
            // writeText alone hands the bytes to the page cache and returns. That is fine for an
            // app that gets closed, and not fine for a TV box somebody switches off at the wall:
            // the rename can reach the disk while the contents have not, and what comes back after
            // the next boot is an empty or half-written file. Which is what a box that forgot its
            // connection after a power cut looks like.
            FileOutputStream(temp).use { out ->
                out.write(root.toString().toByteArray(Charsets.UTF_8))
                out.flush()
                out.fd.sync()
            }
            if (!temp.renameTo(target)) {
                // rename fails if the target exists on some filesystems
                target.delete()
                if (!temp.renameTo(target)) throw java.io.IOException("rename failed")
            }
        } catch (e: Exception) {
            Native.nativeLog(TAG, "could not save profiles: ${e.javaClass.simpleName}: ${e.message}")
            temp.delete()
        }
    }

    /** Only for tests and for the connection screen to re-read after an external change. */
    fun invalidate() {
        cache = null
    }
}
