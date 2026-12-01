// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 Inversa

package tr.inversa.boxtordp

import org.json.JSONObject
import java.util.UUID

/**
 * A saved Windows account ("Kullanıcılar"). Connections point at it by [id] rather than holding a
 * copy, so when the Windows password changes it is typed once here and every connection that uses
 * this account has it. [password] lives in memory only; [ProfileStore] encrypts it on disk.
 */
class Credential(
    val id: String = UUID.randomUUID().toString(),
    var user: String = "",
    var domain: String = "",
    var password: String = "",
) {
    /** DOMAIN\user, the way Windows writes it; just the user when there is no domain. */
    fun label(): String = if (domain.isBlank()) user else "$domain\\$user"

    fun copy() = Credential(id, user, domain, password)

    fun toJson(encryptedPassword: String?): JSONObject = JSONObject().apply {
        put("id", id)
        put("user", user)
        put("domain", domain)
        if (encryptedPassword != null) put("password", encryptedPassword)
    }

    companion object {
        fun fromJson(o: JSONObject) = Credential(
            id = o.optString("id", UUID.randomUUID().toString()),
            user = o.optString("user"),
            domain = o.optString("domain"),
            // ciphertext on disk; ProfileStore decrypts it after construction
            password = "",
        )
    }
}
