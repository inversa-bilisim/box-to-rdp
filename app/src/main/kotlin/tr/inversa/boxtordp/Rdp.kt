// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 Inversa

package tr.inversa.boxtordp

/**
 * How a session ended, and what the client should do about it.
 *
 * Two numbers come back from FreeRDP when the session thread stops: its own connection error
 * (`freerdp_get_last_error`, 0 when nothing went wrong) and the RDP-level reason the server gave
 * (`freerdp_error_info`, ERRINFO_*). Everything the reconnect logic decides comes from those.
 */
object Rdp {

    /**
     * FreeRDP packs the reason into the top half of its last-error value:
     *
     *   0x0001xxxx  the server said why it ended the session (ERRINFO_*, MS-RDPBCGR 2.2.5.1.1)
     *   0x0002xxxx  the connection itself failed (ERRCONNECT_*)
     *   0x00000000  nothing went wrong; the server simply closed the connection
     *
     * Two earlier guesses at this were wrong because they only looked at the second return value,
     * `freerdp_error_info`. Logging out of Windows produces **both**: last error 0x0001000C and
     * error info 0x0000000C (cihazda ölçüldü, 6i). The class is the signal, not the info field.
     */
    private const val ERRINFO_CLASS = 0x00010000
    private const val CONNECT_CLASS = 0x00020000

    private fun errorClass(error: Int): Int = error and 0xFFFF0000.toInt()

    private fun code(error: Int): Int = error and 0xFFFF

    private fun connectCode(error: Int): Int =
        if (errorClass(error) == CONNECT_CLASS) code(error) else -1

    /**
     * ERRINFO codes that mean somebody ended the session on purpose. These go back to the
     * connection screen without a word: after logging out of Windows, a message would be noise.
     */
    private val EXPECTED_END = setOf(
        0x01, // disconnect started by the server
        0x02, // logoff started by the server
        0x03, // idle timeout reached
        0x04, // logon timeout reached
        0x05, // somebody else took over this session
        0x0B, // disconnect started by the user
        0x0C, // the user logged off  <- what Windows sends when you sign out
    )

    /**
     * Errors where trying again with the same profile can only produce the same error: the
     * credentials, the account or the user's own answer are the problem, not the network.
     * Everything else - DNS not up yet, server still booting, Wi-Fi gone, transport dropped - is
     * worth retrying, so the list below is the exception and the default is "retry".
     */
    private val FATAL = setOf(
        0x09, // authentication failed
        0x0A, // insufficient privileges
        0x0B, // cancelled (this is also what a refused certificate turns into)
        0x0E, // password expired
        0x0F, // password certainly expired
        0x10, // client revoked
        0x12, // account disabled
        0x13, // password must change
        0x14, // logon failure
        0x15, // wrong password
        0x16, // access denied
        0x17, // account restriction
        0x18, // account locked out
        0x19, // account expired
        0x1A, // logon type not granted
        0x1B, // no or missing credentials
    )

    /**
     * Windows turned the user or password down, or got none (Network Level Authentication wants
     * them before anything is shown). Not retried; the connection screen asks for them instead.
     */
    fun credentialsRejected(error: Int): Boolean =
        connectCode(error) in setOf(
            0x09, // authentication failed
            0x14, // logon failure
            0x15, // wrong password
            0x1B, // no or missing credentials
        )

    /** Ended on purpose: go quietly back to the connection screen, say nothing, reconnect nothing. */
    fun endedCleanly(error: Int, @Suppress("UNUSED_PARAMETER") info: Int): Boolean =
        error == 0 || (errorClass(error) == ERRINFO_CLASS && code(error) in EXPECTED_END)

    /**
     * Anything the server explained is not retried, even when it was not an expected end: a denied
     * connection or a protocol fault repeats itself, and a client that reconnects into it loops
     * where it should be telling somebody. Those land on the failure panel with the reason on it.
     */
    fun worthRetrying(error: Int, info: Int): Boolean =
        !endedCleanly(error, info) &&
            errorClass(error) != ERRINFO_CLASS &&
            connectCode(error) !in FATAL

    /** For the log and for the message the user sees when reconnecting has been given up on. */
    fun describe(error: Int, info: Int, message: String): String {
        val text = message.ifBlank {
            when (connectCode(error)) {
                0x04, 0x05 -> "server address not found"
                0x06 -> "could not reach the server"
                0x08 -> "TLS handshake failed"
                0x0B -> "connection cancelled"
                0x0D -> "connection lost"
                else -> if (error == 0) "connection lost" else "error 0x%08x".format(error)
            }
        }
        return if (info != 0) "$text (0x%08x / 0x%08x)".format(error, info) else "$text (0x%08x)".format(error)
    }
}
