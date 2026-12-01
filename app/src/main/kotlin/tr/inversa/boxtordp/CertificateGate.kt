// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 Inversa

package tr.inversa.boxtordp

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * The hand-off between the FreeRDP thread, which has to be told whether to trust a server
 * certificate, and the session screen, which is the only place able to ask.
 *
 * The experiment connected with `/cert:ignore`; FreeRDP warned on every connection that this
 * prevents man-in-the-middle attacks from being detected, and for a product that is not something
 * to keep. Trust on first use is FreeRDP's own: accepted fingerprints go into
 * `$HOME/.config/freerdp/known_hosts2` (HOME is the app's private files directory), and a
 * fingerprint that changes later comes back through a separate callback. All this class adds is a
 * question the user can answer with a remote control.
 *
 * [ask] runs on the FreeRDP thread and blocks it. That is what FreeRDP expects, and it is also why
 * every path out of here has to end in an answer: if the screen goes away mid-question, or nobody
 * touches the remote for [TIMEOUT_MINUTES] minutes, the answer is "refuse".
 */
object CertificateGate {

    class Request(
        val host: String,
        val port: Int,
        val commonName: String,
        val subject: String,
        val issuer: String,
        val fingerprint: String,
        /** Non-null when this server was trusted before with a different certificate. */
        val oldFingerprint: String?,
        val flags: Int,
    ) {
        val changed: Boolean get() = !oldFingerprint.isNullOrBlank()
    }

    const val TRUST = 1
    const val ONCE = 2
    const val REFUSE = 0

    private const val TIMEOUT_MINUTES = 3L
    private const val TAG = "BoxToRDP"

    /** Set by the session screen while it is able to show the question. */
    @Volatile
    var prompt: ((Request, (Int) -> Unit) -> Unit)? = null

    private val lock = Any()
    private var pending: CountDownLatch? = null
    private var answer = REFUSE

    /** FreeRDP thread. Blocks until the user answers, the screen gives up, or the timeout runs out. */
    fun ask(request: Request): Int {
        val show = prompt
        if (show == null) {
            Native.nativeLog(TAG, "certificate of ${request.host}: nothing on screen to ask, refusing")
            return REFUSE
        }

        val latch = CountDownLatch(1)
        synchronized(lock) {
            // One question at a time. A second connection attempt while one is open answers itself.
            if (pending != null) {
                Native.nativeLog(TAG, "certificate of ${request.host}: another question is already open, refusing")
                return REFUSE
            }
            pending = latch
            answer = REFUSE
        }

        try {
            show(request) { given -> settle(given) }
            if (!latch.await(TIMEOUT_MINUTES, TimeUnit.MINUTES)) {
                Native.nativeLog(TAG, "certificate of ${request.host}: unanswered for $TIMEOUT_MINUTES minutes, refusing")
            }
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        } finally {
            synchronized(lock) { pending = null }
        }
        return synchronized(lock) { answer }
    }

    /** Any thread. The first answer wins; later ones are ignored. */
    fun settle(value: Int) {
        val latch = synchronized(lock) {
            val l = pending ?: return
            answer = value
            l
        }
        latch.countDown()
    }

    /** The session screen is going away: release the FreeRDP thread instead of leaving it waiting. */
    fun abandon() {
        synchronized(lock) { pending } ?: return
        Native.nativeLog(TAG, "certificate question dropped with the screen, refusing")
        settle(REFUSE)
    }
}
