package org.zooway.control.credentials

import org.zooway.common.credentials.CredentialKeyring
import org.zooway.common.credentials.SealedCredential
import org.zooway.control.http.badInput
import org.springframework.http.HttpStatus
import org.springframework.web.server.ResponseStatusException

/** The key check is registered by the configuration transaction before any envelope is published. */
internal class ManagedCredentials(
    private val keys: CredentialKeyring,
    private val register: (String, String) -> String,
) {
    fun seal(kind: String, id: String, plaintext: String): StoredCredential {
        if (plaintext.isBlank() || plaintext.length > 8192 || plaintext.any(Char::isISOControl))
            badInput("凭据应为 1 至 8192 个字符，不能包含控制字符。")
        val sealed = try {
            keys.seal(kind, id, plaintext)
        } catch (_: IllegalArgumentException) {
            badInput("请先配置 ZOOWAY_CREDENTIAL_KEY，再保存托管凭据。")
        }
        val expected = register(sealed.version(), keys.keyCheck(sealed.version()))
        try {
            keys.verify(sealed.version(), expected)
        } catch (_: IllegalArgumentException) {
            badInput("本机主密钥与已登记的版本指纹不符，请核对各副本的 ZOOWAY_CREDENTIAL_KEY。")
        }
        return StoredCredential(sealed.version(), sealed.ciphertext(), CredentialKeyring.mask(plaintext), expected)
    }

    fun open(kind: String, id: String, stored: StoredCredential): String = try {
        keys.verify(stored.version, stored.keyCheck).open(kind, id, SealedCredential(stored.version, stored.ciphertext))
    } catch (_: IllegalArgumentException) {
        throw ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
            "托管凭据无法解密，请核对 ZOOWAY_CREDENTIAL_KEY 的版本与指纹。")
    }
}

internal class StoredCredential(val version: String, val ciphertext: String, val mask: String, val keyCheck: String)
