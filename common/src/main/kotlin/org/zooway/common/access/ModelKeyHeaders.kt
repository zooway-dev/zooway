package org.zooway.common.access

import java.util.Locale

object ModelKeyHeaders {
    val required = listOf("apikey", "api-key", "x-api-key")
    const val GEMINI = "x-goog-api-key"
    private val reserved = setOf("authorization", "cookie", "set-cookie", "host", "connection", "accept",
        "forwarded", "transfer-encoding", "upgrade", "te", "trailer", "expect", "origin", "referer", "user-agent",
        "via", "date", "range", "cache-control", "pragma", "keep-alive", "max-forwards",
        "traceparent", "tracestate", "baggage", "x-real-ip", "x-request-id", "x-attempt-id", "x-business-id",
        "anthropic-version", "anthropic-beta", GEMINI)
    private val reservedPrefixes = listOf("x-gateway-", "x-forwarded-", "x-request-", "content-", "accept-", "sec-", "proxy-", "if-")

    fun normalize(names: List<String?>): List<String> {
        require(names.size <= 16) { "At most 16 additional API key headers are allowed." }
        return names.map { name ->
            require(name != null && name.length in 1..64 && letter(name[0]) && name.all { letter(it) || it in '0'..'9' || it == '-' }) {
                "Use 1–64 ASCII letters, digits or hyphens, starting with a letter."
            }
            val lower = name.lowercase(Locale.ROOT)
            require(lower !in reserved && reservedPrefixes.none(lower::startsWith)) { "This header has a reserved HTTP or gateway meaning." }
            lower
        }.distinct().filterNot(required::contains)
    }

    private fun letter(c: Char) = c in 'a'..'z' || c in 'A'..'Z'
}
