// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 Inversa

package tr.inversa.boxtordp

import org.json.JSONObject
import java.util.UUID

/**
 * A named set of connection options ("Bağlantı şablonları"): everything in a [Profile] except
 * where to connect and as whom.
 *
 * Copied, never linked: picking a template fills the options of a connection and that is the end
 * of it. Changing a template later does not touch connections made from it - a connection that
 * suddenly behaves differently because somebody edited something elsewhere is worse than having
 * to change two connections by hand.
 */
class Template(
    val id: String = UUID.randomUUID().toString(),
    var name: String = "",
    var width: Int = 0,
    var height: Int = 0,
    var gfx: String = "progressive",
    var keyboard: String = Profile.DEFAULT_KEYBOARD,
    var cursorScale: Int = 100,
    var scale: Int = 100,
    var sound: Boolean = true,
    var menuAnimations: Boolean = false,
    var windowDrag: Boolean = false,
    var drives: Boolean = true,
) {
    fun applyTo(p: Profile) {
        p.width = width
        p.height = height
        p.gfx = gfx
        p.keyboard = keyboard
        p.cursorScale = cursorScale
        p.scale = scale
        p.sound = sound
        p.menuAnimations = menuAnimations
        p.windowDrag = windowDrag
        p.drives = drives
    }

    fun copy() = Template(
        id, name, width, height, gfx, keyboard, cursorScale, scale, sound, menuAnimations, windowDrag, drives
    )

    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("name", name)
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

    companion object {
        /** The options of [p] under [name]; pass [id] to replace an existing template. */
        fun from(p: Profile, name: String, id: String = UUID.randomUUID().toString()) = Template(
            id = id, name = name, width = p.width, height = p.height, gfx = p.gfx, keyboard = p.keyboard,
            cursorScale = p.cursorScale, scale = p.scale, sound = p.sound,
            menuAnimations = p.menuAnimations, windowDrag = p.windowDrag, drives = p.drives,
        )

        fun fromJson(o: JSONObject) = Template(
            id = o.optString("id", UUID.randomUUID().toString()),
            name = o.optString("name"),
            width = o.optInt("width", 0),
            height = o.optInt("height", 0),
            gfx = o.optString("gfx", "progressive"),
            keyboard = o.optString("keyboard", Profile.DEFAULT_KEYBOARD),
            cursorScale = o.optInt("cursorScale", 100),
            scale = o.optInt("scale", 100),
            sound = o.optBoolean("sound", true),
            menuAnimations = o.optBoolean("menuAnimations", false),
            windowDrag = o.optBoolean("windowDrag", false),
            drives = o.optBoolean("drives", true),
        )
    }
}
