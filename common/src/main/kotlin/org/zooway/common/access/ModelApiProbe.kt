package org.zooway.common.access

import java.util.HexFormat
import java.util.UUID
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** A receipt identifies the installation reached by a credential-free model API address check. */
object ModelApiProbe {
    const val CHALLENGE = "X-Gateway-Address-Challenge"
    const val RECEIPT = "X-Gateway-Address-Receipt"
    const val RESOURCE = "v1/models"

    fun receipt(probeKey: UUID, challenge: String): String? {
        if (challenge.length != 32 || challenge.any { !HexFormat.isHexDigit(it.code) }) return null
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(probeKey.toString().toByteArray(Charsets.US_ASCII), "HmacSHA256"))
        val message = "llm-gateway/model-api-base/v1/$challenge".toByteArray(Charsets.US_ASCII)
        return HexFormat.of().formatHex(mac.doFinal(message))
    }
}
