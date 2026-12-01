// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 Inversa

package tr.inversa.boxtordp

import android.content.Context
import android.graphics.Point
import android.hardware.display.DisplayManager
import android.view.Display
import kotlin.math.abs
import java.util.Locale

/**
 * The choices a connection's options are picked from. Shared by the connection wizard and the
 * template editor, which edit the same fields ([OptionsForm]).
 */
object Options {

    /** The layout is applied by Windows; we only tell it which one. */
    val KEYBOARDS = listOf(
        "Türkçe Q" to "0x0000041F",
        "Türkçe F" to "0x0001041F",
        "English (US)" to "0x00000409",
        "English (UK)" to "0x00000809",
        "Français (AZERTY)" to "0x0000040C",
        "Français (Belgique)" to "0x0000080C",
        "Deutsch (QWERTZ)" to "0x00000407",
        "Español" to "0x0000040A",
        "Italiano" to "0x00000410",
    )

    private val REGION_KEYBOARDS = mapOf(
        "TR" to "0x0000041F", "FR" to "0x0000040C", "BE" to "0x0000080C",
        "DE" to "0x00000407", "AT" to "0x00000407", "US" to "0x00000409",
        "GB" to "0x00000809", "ES" to "0x0000040A", "IT" to "0x00000410",
    )

    /** Picture modes, in the order shown. See DENEME.md for what each passes to FreeRDP. */
    private val GRAPHICS = listOf(
        Triple(R.string.gfx_progressive, "progressive", R.string.gfx_progressive_desc),
        Triple(R.string.gfx_avc420, "avc420", R.string.gfx_avc420_desc),
        Triple(R.string.gfx_plain, "plain", R.string.gfx_plain_desc),
        Triple(R.string.gfx_rfx, "rfx", R.string.gfx_rfx_desc),
        Triple(R.string.gfx_off, "off", R.string.gfx_off_desc),
    )

    fun graphics(c: Context) = GRAPHICS.map { c.getString(it.first) to it.second }

    fun graphicsDescriptions(c: Context) = GRAPHICS.map { c.getString(it.third) }

    /** Value of the "add a resolution" entry at the end of the list; never stored. */
    const val ADD_DISPLAY = "add"

    /**
     * Common desktop sizes. Only those that fit the box's screen and have its shape are offered:
     * the picture is stretched to fill the screen, so a 4:3 desktop on a 16:9 screen would come out
     * wide. A size added by hand is offered as it is.
     */
    private val STANDARD_SIZES = listOf(
        3840 to 2160, 3440 to 1440, 3200 to 1800, 2560 to 1600, 2560 to 1440, 2560 to 1080,
        2048 to 1152, 1920 to 1200, 1920 to 1080, 1680 to 1050, 1600 to 1200, 1600 to 900,
        1440 to 900, 1400 to 1050, 1360 to 768, 1280 to 1024, 1280 to 960, 1280 to 800,
        1280 to 720, 1024 to 768, 1024 to 576, 800 to 600,
    )

    /** The screen the session is drawn on, landscape, in pixels (what "same as screen" asks for). */
    fun screenSize(c: Context): Pair<Int, Int> {
        val p = Point()
        @Suppress("DEPRECATION")
        c.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY).getRealSize(p)
        return maxOf(p.x, p.y) to minOf(p.x, p.y)
    }

    /**
     * Same as screen, then the standard sizes up to the screen's (largest first), then the ones
     * added by hand, then "add". [current] is always in the list, so opening an older connection
     * never quietly changes its size.
     */
    fun displays(c: Context, current: String? = null): List<Pair<String, String>> {
        val (sw, sh) = screenSize(c)
        val shape = sw.toFloat() / sh
        val sizes = STANDARD_SIZES
            // the screen's own size is the first entry already
            .filter { (w, h) -> w <= sw && h <= sh && !(w == sw && h == sh) && abs(w.toFloat() / h - shape) / shape < 0.01f }
            .map { (w, h) -> "${w}x$h" }
            .toMutableList()
        for (s in ProfileStore.customSizes(c)) if (s !in sizes) sizes.add(s)
        if (current != null && current != "0x0" && current != ADD_DISPLAY && current !in sizes) sizes.add(current)
        val ordered = sizes.distinct().sortedByDescending { s ->
            s.split('x').let { (it[0].toIntOrNull() ?: 0).toLong() * (it.getOrNull(1)?.toIntOrNull() ?: 0) }
        }
        return buildList {
            add(c.getString(R.string.display_screen_size, sw, sh) to "0x0")
            ordered.forEach { add(it to it) }
            add(c.getString(R.string.display_add) to ADD_DISPLAY)
        }
    }

    /** "1600x900" from what was typed, or null with the reason shown on the field. */
    fun parseSize(width: String, height: String): Pair<Int, Int>? {
        val w = width.trim().toIntOrNull() ?: return null
        val h = height.trim().toIntOrNull() ?: return null
        return if (w in MIN_SIDE..MAX_SIDE && h in MIN_SIDE..MAX_SIDE && w % 2 == 0) w to h else null
    }

    /** What RDP accepts for a desktop; the width must be even. */
    const val MIN_SIDE = 200
    const val MAX_SIDE = 8192

    /**
     * RDP allows exactly these three; anything else is refused by the protocol, so they are not
     * free-form.
     */
    fun scales(c: Context) = listOf(
        c.getString(R.string.dpi_100) to "100",
        c.getString(R.string.dpi_140) to "140",
        c.getString(R.string.dpi_180) to "180",
    )

    /**
     * A new connection guesses the layout from the device's region, not its language: plenty of
     * people run the interface in English on a box that sits in Turkey. Only ever a starting value.
     */
    fun keyboardForRegion(): String =
        REGION_KEYBOARDS[Locale.getDefault().country.uppercase(Locale.US)] ?: Profile.DEFAULT_KEYBOARD

    /**
     * A new, empty connection with the defaults a template-less start gets. Its Windows layout
     * follows the keyboard chosen for this app (Settings) when that says Turkish Q or US, else
     * the region guess.
     */
    fun freshProfile(context: Context) =
        Profile(keyboard = LocalKeyboard.windowsLayout(context) ?: keyboardForRegion())

    /** "Türkçe Q · 1920x1080 · GFX (progressive)", for template lists. */
    fun summary(c: Context, width: Int, height: Int, gfx: String, keyboard: String): String {
        val kbd = KEYBOARDS.firstOrNull { it.second.equals(keyboard, true) }?.first ?: keyboard
        val size = if (width <= 0 || height <= 0) c.getString(R.string.display_screen) else "${width}x$height"
        val pic = graphics(c).firstOrNull { it.second == gfx }?.first ?: gfx
        return "$kbd · $size · $pic"
    }
}
