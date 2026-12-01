// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 Inversa

package tr.inversa.boxtordp

import android.net.TrafficStats
import android.os.SystemClock
import java.net.NetworkInterface

/**
 * How much is actually coming down the wire, and over which wire.
 *
 * Added for one question: motion is not as smooth as it should be, and it is not yet known whether
 * the limit is the box's decoding or the Wi-Fi it hangs off. Comparing the same movement over
 * Wi-Fi and over Ethernet only settles that if there is a number to compare, so the session logs
 * one every few seconds.
 *
 * [TrafficStats] counts the whole device, which is fine here: a box in a session is not doing
 * anything else. No permission is needed for it; the interface names come from java.net.
 */
object Net {

    private const val TAG = "RdpNet"

    /** Which interfaces are up, so a Wi-Fi run and an Ethernet run cannot be mixed up later. */
    fun interfaces(): String = runCatching {
        NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.isUp && !it.isLoopback && it.inetAddresses.hasMoreElements() }
            .joinToString(", ") { nic ->
                val address = nic.inetAddresses.toList().firstOrNull { !it.isLinkLocalAddress }
                "${nic.name} ${address?.hostAddress ?: "?"}"
            }
            .ifBlank { "none" }
    }.getOrElse { "unknown (${it.javaClass.simpleName})" }

    /** Samples the counters and reports the rate since the previous sample. */
    class Meter {
        private var lastRx = TrafficStats.getTotalRxBytes()
        private var lastTx = TrafficStats.getTotalTxBytes()
        private var lastAt = SystemClock.elapsedRealtime()

        /** Null until the counters give something usable (an emulator can report UNSUPPORTED). */
        fun sample(): String? {
            val rx = TrafficStats.getTotalRxBytes()
            val tx = TrafficStats.getTotalTxBytes()
            val now = SystemClock.elapsedRealtime()
            if (rx == TrafficStats.UNSUPPORTED.toLong()) return null

            val seconds = (now - lastAt) / 1000.0
            if (seconds <= 0.0) return null
            val rxRate = (rx - lastRx) / seconds
            val txRate = (tx - lastTx) / seconds
            lastRx = rx
            lastTx = tx
            lastAt = now
            return "down %.2f MB/s  up %.0f kB/s".format(rxRate / 1_000_000.0, txRate / 1_000.0)
        }
    }

    fun log(message: String) = Native.nativeLog(TAG, message)
}
