package org.zooway.gateway.access

import org.zooway.common.access.ModelKeyFormat
import org.zooway.common.access.ModelKeyHeaders
import java.security.MessageDigest
import java.util.HexFormat
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.web.server.ResponseStatusException

internal fun credentialHash(secret: String): String =
    HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(secret.toByteArray(Charsets.UTF_8)))

internal class ModelKeyCredential(extra: List<String>) {
    private val names = ModelKeyHeaders.required + ModelKeyHeaders.normalize(extra) + ModelKeyHeaders.GEMINI + HttpHeaders.AUTHORIZATION

    fun present(headers: HttpHeaders) = names.any(headers::containsHeader)

    fun digest(headers: HttpHeaders, gemini: Boolean): String {
        var value: String? = null
        for (name in names) {
            val values = headers[name] ?: continue
            if (value != null || values.size != 1 || (name == ModelKeyHeaders.GEMINI && !gemini)) invalid()
            val content = values.single()
            value = if (name == HttpHeaders.AUTHORIZATION) {
                if (!content.startsWith("Bearer ", true)) invalid()
                content.substring(7)
            } else content
        }
        if (value == null || !value.startsWith(ModelKeyFormat.PREFIX)) invalid()
        val suffix = value.length - ModelKeyFormat.RANDOM_LENGTH
        val start = ModelKeyFormat.PREFIX.length
        if (suffix != start) {
            val separator = suffix - 1
            if (!ModelKeyFormat.validTag(value, start, separator) || value[separator] != '-') invalid()
        }
        for (i in suffix until value.length) {
            val ch = value[i]
            if (ch !in 'a'..'z' && ch !in 'A'..'Z' && ch !in '0'..'9' && ch != '-' && ch != '_') invalid()
        }
        return credentialHash(value)
    }

    fun strip(headers: HttpHeaders) = names.forEach(headers::remove)

    private fun invalid(): Nothing = throw ResponseStatusException(HttpStatus.UNAUTHORIZED)
}
