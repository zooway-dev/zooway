package org.zooway.common.delegation

import java.util.Base64
import org.springframework.http.HttpHeaders

/** A complete provider error response. The public HTTP status may differ. */
class ProviderTaskError(val status: Int, val message: String?) {
    fun headerValue(): String {
        if (message == null) return status.toString()
        val text = Base64.getUrlEncoder().withoutPadding().encodeToString(message.toByteArray(Charsets.UTF_8))
        return "$status.$text"
    }

    companion object {
        const val HEADER = "X-Gateway-Task-Error"
        const val MAX_MESSAGE = 1024

        fun fromProtocol(headers: HttpHeaders): ProviderTaskError? {
            val value = headers[HEADER]?.singleOrNull() ?: return null
            if (value.length !in 3..4100) return null // 3 status digits, dot and at most 3072 UTF-8 bytes in base64.
            val status = value.substring(0, 3).toIntOrNull()?.takeIf { it in 100..599 } ?: return null
            if (value.length == 3) return ProviderTaskError(status, null)
            if (value[3] != '.') return null
            val bytes = try { Base64.getUrlDecoder().decode(value.substring(4)) } catch (_: IllegalArgumentException) { return null }
            return ProviderTaskError(status, boundedMessage(bytes.toString(Charsets.UTF_8)))
        }

        fun boundedMessage(text: String?, credential: String? = null): String? {
            if (text == null) return null
            val end = minOf(text.length, MAX_MESSAGE)
            val result = StringBuilder(end)
            var index = 0
            while (index < end) {
                if (!credential.isNullOrEmpty() && text.startsWith(credential, index)) {
                    result.append('…')
                    index += credential.length
                    continue
                }
                val point = text.codePointAt(index)
                index += Character.charCount(point)
                if (index > end) break
                // JSON escapes can contain a lone surrogate or NUL. Both the wire header and PostgreSQL need valid text.
                result.appendCodePoint(when (point) {
                    0 -> ' '.code
                    in 0xD800..0xDFFF -> 0xFFFD
                    else -> point
                })
            }
            return result.toString().takeUnless(String::isBlank)
        }
    }
}


val maskedProviderError = """{"error":{"message":"Provider request failed"}}""".toByteArray()
