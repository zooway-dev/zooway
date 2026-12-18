package org.zooway.common.access

import java.security.MessageDigest
import java.util.HexFormat
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** Also authenticates the Gateway's address on public login and bootstrap, where Authorization belongs to the caller. */
class AuditOrigin private constructor(val address: String, val header: String) {
    companion object {
        const val HEADER = "X-Gateway-Audit-Origin"

        fun sign(address: String, requestId: String, secret: String): AuditOrigin {
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(SecretKeySpec(secret.toByteArray(Charsets.UTF_8), "HmacSHA256"))
            val digest = mac.doFinal("audit-origin/v1/$requestId/$address".toByteArray(Charsets.UTF_8))
            return AuditOrigin(address, address + ";" + HexFormat.of().formatHex(digest))
        }

        fun verified(header: String, requestId: String, secret: String): String? {
            val separator = header.indexOf(';')
            if (separator !in 0..45 || header.length != separator + 65) return null
            val address = header.substring(0, separator)
            if (address.isNotEmpty() && IpNetwork.literal(address) == null) return null
            val expected = sign(address, requestId, secret).header
            return address.takeIf { MessageDigest.isEqual(expected.toByteArray(), header.toByteArray()) }
        }
    }
}
