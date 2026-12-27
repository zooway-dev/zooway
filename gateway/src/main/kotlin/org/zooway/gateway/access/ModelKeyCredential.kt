package org.zooway.gateway.access

import org.zooway.common.access.AccessSnapshot
import org.zooway.common.access.ModelKeyFormat
import org.zooway.common.access.ModelKeyHeaders
import java.security.MessageDigest
import java.time.Instant
import java.util.HexFormat
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.web.server.ResponseStatusException

internal fun credentialHash(secret: String): String =
    HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(secret.toByteArray(Charsets.UTF_8)))

internal class ModelKeyCredential(extra: List<String>) {
    private val names = ModelKeyHeaders.required + ModelKeyHeaders.normalize(extra) + ModelKeyHeaders.GEMINI + HttpHeaders.AUTHORIZATION

    fun present(headers: HttpHeaders) = names.any(headers::containsHeader)

    fun resolve(headers: HttpHeaders, keys: Map<String, AccessSnapshot.Client>): AccessSnapshot.Client {
        var match: AccessSnapshot.Client? = null
        var first: String? = null
        var others: HashSet<String>? = null
        var now: Instant? = null
        candidates(headers) { key ->
            // A single credential, including an identical copy in another header, needs no set.
            if (key == first) return@candidates
            if (first == null) first = key else {
                val seen = others ?: HashSet<String>().also { others = it }
                if (!seen.add(key)) return@candidates
            }

            val client = keys[credentialHash(key)] ?: return@candidates
            val expiry = client.expiresAt()
            if (expiry != null) {
                if (now == null) now = Instant.now()
                if (!expiry.isAfter(now)) return@candidates
            }
            if (match != null) invalid()
            match = client
        }
        return match ?: invalid()
    }

    private inline fun candidates(headers: HttpHeaders, accept: (String) -> Unit) {
        for (name in names) {
            val values = headers[name] ?: continue
            for (value in values) {
                // A proxy can combine repeated header lines into one comma-separated field.
                if (',' !in value) candidate(name, value)?.let(accept)
                else for (part in value.split(',')) candidate(name, part.trim(' ', '\t'))?.let(accept)
            }
        }
    }

    private fun candidate(name: String, content: String): String? {
        val bearer = name == HttpHeaders.AUTHORIZATION
        if (bearer && !content.startsWith("Bearer ", true)) return null
        val offset = if (bearer) 7 else 0
        if (!content.startsWith(ModelKeyFormat.PREFIX, offset)) return null
        val value = content.substring(offset)
        val suffix = value.length - ModelKeyFormat.RANDOM_LENGTH
        val start = ModelKeyFormat.PREFIX.length
        if (suffix != start) {
            val separator = suffix - 1
            if (!ModelKeyFormat.validTag(value, start, separator) || value[separator] != '-') return null
        }
        for (i in suffix until value.length) {
            val ch = value[i]
            if (ch !in 'a'..'z' && ch !in 'A'..'Z' && ch !in '0'..'9' && ch != '-' && ch != '_') return null
        }
        return value
    }

    fun strip(headers: HttpHeaders) = names.forEach(headers::remove)

    private fun invalid(): Nothing = throw ResponseStatusException(HttpStatus.UNAUTHORIZED)
}
