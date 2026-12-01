// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 Inversa

package tr.inversa.boxtordp

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Passwords never reach the disk in the clear.
 *
 * The AES key lives in the Android Keystore: hardware backed where the device offers it, never
 * handed to the app, only bytes are passed through it. If the key ever disappears (factory reset,
 * the app being reinstalled, a firmware that rotates it) the stored ciphertext stops decrypting
 * and [decrypt] returns null. That is the right failure: the user retypes the password, rather
 * than us keeping a readable copy somewhere as a fallback.
 */
object Secrets {

    private const val KEYSTORE = "AndroidKeyStore"
    private const val ALIAS = "boxtordp.profile.v1"
    private const val TRANSFORM = "AES/GCM/NoPadding"
    private const val TAG_BITS = 128

    private fun key(): SecretKey {
        val store = KeyStore.getInstance(KEYSTORE).apply { load(null) }
        (store.getEntry(ALIAS, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }

        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE)
        generator.init(
            KeyGenParameterSpec.Builder(
                ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                // no setUserAuthenticationRequired: a box that boots straight into a session has
                // nobody to authenticate, and the screen lock is not part of this product
                .build()
        )
        return generator.generateKey()
    }

    /** Encrypted form is "<base64 iv>:<base64 ciphertext>". Empty input stores nothing. */
    fun encrypt(plain: String): String? {
        if (plain.isEmpty()) return null
        return try {
            val cipher = Cipher.getInstance(TRANSFORM).apply { init(Cipher.ENCRYPT_MODE, key()) }
            val bytes = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
            b64(cipher.iv) + ":" + b64(bytes)
        } catch (e: Exception) {
            Native.nativeLog(TAG, "password encryption failed: ${e.javaClass.simpleName}: ${e.message}")
            null
        }
    }

    /** Null when there was nothing stored, or when the key no longer decrypts it. */
    fun decrypt(stored: String?): String? {
        if (stored.isNullOrEmpty()) return null
        val parts = stored.split(':')
        if (parts.size != 2) return null
        return try {
            val cipher = Cipher.getInstance(TRANSFORM).apply {
                init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(TAG_BITS, unB64(parts[0])))
            }
            String(cipher.doFinal(unB64(parts[1])), Charsets.UTF_8)
        } catch (e: Exception) {
            Native.nativeLog(TAG, "stored password could not be decrypted, it has to be entered again")
            null
        }
    }

    private fun b64(bytes: ByteArray) = Base64.encodeToString(bytes, Base64.NO_WRAP)
    private fun unB64(text: String) = Base64.decode(text, Base64.NO_WRAP)

    private const val TAG = "Secrets"
}
