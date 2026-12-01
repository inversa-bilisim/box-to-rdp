// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 Inversa

package tr.inversa.boxtordp

import android.content.Context
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * What happened the last time the box was switched on.
 *
 * Starting with the box is the one feature nobody can check for themselves: it happens before
 * anybody is looking, and if it does not happen there is nothing on screen to say so. The settings
 * screen used to report whether the overlay permission was granted, which is a guess about the
 * cause, not the result. [BootReceiver] writes the actual outcome here and the settings screen
 * shows it back, so "did it start by itself?" has an answer on the device.
 *
 * One short line in its own file: it is written from a broadcast receiver at boot, and the profile
 * store is not something to be rewriting at that moment.
 */
object BootLog {

    private const val FILE = "boot.txt"
    private const val TAG = "BoxToRDP"

    /**
     * [ATTEMPTED] and [STARTED] are two different things on purpose.
     *
     * Android does not refuse a background activity start by throwing: from Android 10 on it drops
     * it and writes a line to a log we cannot read on this box. A receiver that only caught
     * exceptions would happily report success while nothing appeared on the television.
     *
     * So the receiver records [ATTEMPTED] and the screen it asked for upgrades that to [STARTED]
     * when it actually opens. An entry that is still [ATTEMPTED] the next time anybody looks means
     * the start was dropped silently - which is the answer we could not get any other way.
     */
    enum class Outcome { ATTEMPTED, STARTED, NO_PROFILE, REFUSED }

    class Entry(val outcome: Outcome, val whenText: String, val detail: String)

    fun record(context: Context, outcome: Outcome, detail: String = "") {
        val stamp = SimpleDateFormat("dd.MM.yyyy HH:mm", Locale.US).format(Date())
        val line = "${outcome.name}\n$stamp\n$detail"
        runCatching { File(context.filesDir, FILE).writeText(line) }
            .onFailure { Native.nativeLog(TAG, "could not record the boot result: ${it.message}") }
    }

    /** Null when the box has not been switched on since this edition was installed. */
    fun last(context: Context): Entry? {
        val f = File(context.filesDir, FILE)
        if (!f.exists()) return null
        return runCatching {
            val parts = f.readText().split('\n')
            Entry(
                Outcome.valueOf(parts[0]),
                parts.getOrElse(1) { "" },
                parts.getOrElse(2) { "" },
            )
        }.getOrNull()
    }
}
