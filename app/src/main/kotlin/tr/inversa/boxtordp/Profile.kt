// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 Inversa

package tr.inversa.boxtordp

import org.json.JSONObject
import java.util.UUID

/**
 * One saved connection. Everything the session needs, so that starting a profile never has to ask
 * anywhere else. [password] is held in memory only; [ProfileStore] encrypts it on the way to disk.
 *
 * [id] stays the same when the profile is renamed, because "connect on startup" points at it.
 */
class Profile(
    val id: String = UUID.randomUUID().toString(),
    var name: String = "",
    var host: String = "",
    var port: Int = 3389,
    var user: String = "",
    var domain: String = "",
    var password: String = "",
    /**
     * A saved [Credential] this connection logs on as. When set, and the credential still exists,
     * its user, domain and password are used and [user] / [domain] / [password] are ignored
     * ([ProfileStore.resolved]). Empty: the connection's own, typed-in values.
     */
    var userId: String = "",
    /** 0 = follow the display; anything else is the session size asked of the server. */
    var width: Int = 0,
    var height: Int = 0,
    /** progressive | avc420 | avc444 | rfx | plain | off — see DENEME.md */
    var gfx: String = "progressive",
    /** Windows keyboard layout id; the layout is applied by Windows, not by Android. */
    var keyboard: String = DEFAULT_KEYBOARD,
    /** 100 / 150 / 200 percent. */
    var cursorScale: Int = 100,
    /**
     * The DPI Windows renders the session at: 100, 140 or 180 percent (RDP allows only these).
     * Not the same thing as the resolution - the session stays 1920x1080, everything in it is
     * simply drawn larger, which is what a television watched from a sofa needs.
     */
    var scale: Int = 100,
    var sound: Boolean = true,
    var menuAnimations: Boolean = false,
    var windowDrag: Boolean = false,
    /** USB sticks plugged into the box appear in Windows (\\tsclient\USB). Off: none at all. */
    var drives: Boolean = true,
) {

    /** What the user sees in the list. Falls back to the host so a half-filled profile is still findable. */
    fun label(): String = name.ifBlank { host.ifBlank { "(adsız)" } }

    fun isUsable(): Boolean = host.isNotBlank()

    fun toJson(encryptedPassword: String?): JSONObject = JSONObject().apply {
        put("id", id)
        put("name", name)
        put("host", host)
        put("port", port)
        put("user", user)
        put("domain", domain)
        if (encryptedPassword != null) put("password", encryptedPassword)
        put("userId", userId)
        put("width", width)
        put("height", height)
        put("gfx", gfx)
        put("keyboard", keyboard)
        put("cursorScale", cursorScale)
        put("scale", scale)
        put("sound", sound)
        put("menuAnimations", menuAnimations)
        put("windowDrag", windowDrag)
        put("drives", drives)
    }

    fun copy(): Profile = Profile(
        id, name, host, port, user, domain, password, userId, width, height,
        gfx, keyboard, cursorScale, scale, sound, menuAnimations, windowDrag, drives
    )

    companion object {
        /** TR-Q. TR-F is 0x0001041F; the connection screen offers the common layouts. */
        const val DEFAULT_KEYBOARD = "0x0000041F"

        fun fromJson(o: JSONObject): Profile = Profile(
            id = o.optString("id", UUID.randomUUID().toString()),
            name = o.optString("name"),
            host = o.optString("host"),
            port = o.optInt("port", 3389),
            user = o.optString("user"),
            domain = o.optString("domain"),
            // the stored value is ciphertext; ProfileStore decrypts it after construction
            password = "",
            userId = o.optString("userId"),
            width = o.optInt("width", 0),
            height = o.optInt("height", 0),
            gfx = o.optString("gfx", "progressive"),
            keyboard = o.optString("keyboard", DEFAULT_KEYBOARD),
            cursorScale = o.optInt("cursorScale", 100),
            scale = o.optInt("scale", 100),
            sound = o.optBoolean("sound", true),
            menuAnimations = o.optBoolean("menuAnimations", false),
            drives = o.optBoolean("drives", true),
            windowDrag = o.optBoolean("windowDrag", false),
        )

        fun storedPassword(o: JSONObject): String? = o.optString("password").ifEmpty { null }
    }
}
