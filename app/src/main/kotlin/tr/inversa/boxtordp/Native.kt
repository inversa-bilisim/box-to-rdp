// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 Inversa

package tr.inversa.boxtordp

import android.view.Surface

/** JNI bridge to boxtordp.c. Callbacks arrive on the FreeRDP thread. */
object Native {
    interface Listener {
        fun onConnected(width: Int, height: Int)
        fun onDisconnected(error: Int, info: Int, message: String)
        fun onPointerSet(id: Long, pixels: IntArray, width: Int, height: Int, hotX: Int, hotY: Int)
        fun onPointerSelect(id: Long): Boolean
        fun onPointerFree(id: Long)
        fun onPointerHidden()
        fun onPointerDefault()
    }

    @Volatile
    var listener: Listener? = null

    init {
        // dependency order matters on older Android versions
        for (lib in arrayOf("crypto", "ssl", "winpr3", "freerdp3", "freerdp-client3", "boxtordp")) {
            System.loadLibrary(lib)
        }
    }

    @JvmStatic external fun nativeStart(filesDir: String, args: Array<String>, menuAnims: Boolean, windowDrag: Boolean, nativeCursor: Boolean, drives: Boolean): Long
    @JvmStatic external fun nativeStop(handle: Long)

    /** Redirect a folder as \\tsclient\<name>. Works before and during a session. */
    @JvmStatic external fun nativeAddDrive(handle: Long, name: String, path: String): Boolean
    @JvmStatic external fun nativeRemoveDrive(handle: Long, path: String): Boolean
    @JvmStatic external fun nativeSetSurface(handle: Long, surface: Surface?)
    @JvmStatic external fun nativeMouse(handle: Long, flags: Int, x: Int, y: Int)
    @JvmStatic external fun nativeKey(handle: Long, down: Boolean, repeat: Boolean, evdevCode: Int): Boolean
    @JvmStatic external fun nativeVersion(): String
    @JvmStatic external fun nativeLog(tag: String, message: String)

    @JvmStatic
    fun onConnected(width: Int, height: Int) {
        listener?.onConnected(width, height)
    }

    @JvmStatic
    fun onDisconnected(error: Int, info: Int, message: String) {
        listener?.onDisconnected(error, info, message)
    }

    /**
     * Called from the FreeRDP thread, which blocks until this returns.
     *
     * @param oldFingerprint null on a first connection, the previously trusted fingerprint when
     *        the server's certificate has changed since.
     * @return 1 = trust and remember, 2 = accept for this session only, 0 = refuse.
     */
    @JvmStatic
    fun onVerifyCertificate(
        host: String,
        port: Int,
        commonName: String,
        subject: String,
        issuer: String,
        fingerprint: String,
        oldFingerprint: String?,
        flags: Int,
    ): Int = CertificateGate.ask(
        CertificateGate.Request(host, port, commonName, subject, issuer, fingerprint, oldFingerprint, flags)
    )

    @JvmStatic
    fun onPointerSet(id: Long, pixels: IntArray, width: Int, height: Int, hotX: Int, hotY: Int) {
        listener?.onPointerSet(id, pixels, width, height, hotX, hotY)
    }

    @JvmStatic
    fun onPointerSelect(id: Long): Boolean = listener?.onPointerSelect(id) ?: false

    @JvmStatic
    fun onPointerFree(id: Long) {
        listener?.onPointerFree(id)
    }

    @JvmStatic
    fun onPointerHidden() {
        listener?.onPointerHidden()
    }

    @JvmStatic
    fun onPointerDefault() {
        listener?.onPointerDefault()
    }
}
