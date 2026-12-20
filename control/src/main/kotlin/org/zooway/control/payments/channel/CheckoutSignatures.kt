package org.zooway.control.payments.channel

import org.zooway.common.i18n.uiText
import org.zooway.control.http.badInput
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.charset.StandardCharsets.UTF_8
import java.security.MessageDigest
import java.util.HexFormat
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

internal fun paymentForm(fields: Map<String,String>) = fields.entries.joinToString("&") { (k,v) ->
    URLEncoder.encode(k, UTF_8) + "=" + URLEncoder.encode(v, UTF_8)
}

internal fun invalidNotify(): Nothing = badInput(uiText("payment.notification"))

internal fun epayFields(encoded: String): Map<String,String> {
    if (encoded.length !in 1..16384) invalidNotify()
    val result = mutableMapOf<String,String>()
    for (pair in encoded.split('&', limit = 65)) {
        val cut = pair.indexOf('=')
        if (cut <= 0 || result.size >= 64) invalidNotify()
        val key: String
        val value: String
        try {
            key = URLDecoder.decode(pair.substring(0, cut), UTF_8)
            value = URLDecoder.decode(pair.substring(cut+1), UTF_8)
        } catch (_: IllegalArgumentException) { invalidNotify() }
        if (key.length !in 1..64 || key.any { it !in 'A'..'Z' && it !in 'a'..'z' && it !in '0'..'9' && it != '_' } ||
            '&' in value || value.any(Char::isISOControl) || result.put(key,value) != null) invalidNotify()
    }
    return result
}

internal fun epaySignature(fields: Map<String,String>, secret: String): ByteArray {
    // EPay v1 signs the original unescaped scalar values, before URL form encoding.
    val canonical = fields.toSortedMap().filter { (key,value) -> key != "sign" && key != "sign_type" && value.isNotEmpty() }
        .entries.joinToString("&") { (key,value) -> "$key=$value" }
    return MessageDigest.getInstance("MD5").digest((canonical + secret).toByteArray(UTF_8))
}

internal fun signatureMatches(digest: ByteArray, supplied: String?): Boolean {
    if (supplied == null || supplied.length != digest.size*2) return false
    val bytes = try { HexFormat.of().parseHex(supplied) } catch (_: IllegalArgumentException) { return false }
    return MessageDigest.isEqual(digest,bytes)
}

internal fun creemSignature(body: ByteArray, secret: String): ByteArray {
    val mac = Mac.getInstance("HmacSHA256")
    mac.init(SecretKeySpec(secret.toByteArray(UTF_8), "HmacSHA256"))
    return mac.doFinal(body)
}

internal class StripeSignature private constructor(private val timestamp: String, private val signatures: List<String>) {
    fun matches(body: ByteArray, secret: String): Boolean {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(secret.toByteArray(UTF_8), "HmacSHA256"))
        mac.update((timestamp + ".").toByteArray(UTF_8))
        val digest = mac.doFinal(body)
        return signatures.any { signatureMatches(digest,it) }
    }

    companion object {
        fun parse(header: String?, now: Long): StripeSignature {
            if (header == null || header.length !in 1..8192) invalidNotify()
            val entries = header.split(',').map { it.trim() }
            val timestamp = entries.filter { it.startsWith("t=") }.singleOrNull()?.substring(2) ?: invalidNotify()
            val seconds = timestamp.toLongOrNull() ?: invalidNotify()
            if (seconds !in now-300..now+300 || timestamp != seconds.toString()) invalidNotify()
            val signatures = entries.filter { it.startsWith("v1=") }.map { it.substring(3) }
            if (signatures.isEmpty()) invalidNotify()
            return StripeSignature(timestamp, signatures)
        }
    }
}
