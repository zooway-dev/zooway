package org.zooway.gateway.control

import org.zooway.common.access.paymentCallbackPath
import org.zooway.common.config.PORTAL_API_PREFIX
import org.zooway.common.access.AuditOrigin
import org.zooway.common.access.WebSession
import org.zooway.gateway.api.paths.controlNamespaces
import java.nio.charset.StandardCharsets.UTF_8
import java.util.Base64
import tools.jackson.databind.ObjectMapper
import org.springframework.cloud.gateway.filter.GatewayFilter
import org.springframework.http.HttpStatus
import org.springframework.web.server.ResponseStatusException
import org.springframework.web.util.UriUtils
import reactor.core.publisher.Mono

internal fun controlPublicPathFilter(serviceToken: String, mapper: ObjectMapper) = GatewayFilter { exchange, chain ->
    if (!allowedControlPath(exchange.request.uri.rawPath)) {
        return@GatewayFilter Mono.error(ResponseStatusException(HttpStatus.NOT_FOUND))
    }
    val session = exchange.getAttribute<WebSession>(WebSession::class.java.name)
    val origin = exchange.getAttribute<AuditOrigin>(AuditOrigin.HEADER)
    if (session == null && origin == null) return@GatewayFilter chain.filter(exchange)
    val verified = exchange.mutate().request { request -> request.headers { headers ->
        if (origin != null) headers.set(AuditOrigin.HEADER, origin.header)
        if (session != null) {
            headers.setBearerAuth(serviceToken)
            headers.set(WebSession.HEADER, Base64.getUrlEncoder().withoutPadding().encodeToString(mapper.writeValueAsBytes(session)))
        }
    } }.build()
    chain.filter(verified)
}

internal fun allowedControlPath(raw: String): Boolean {
    if (controlNamespaces.none { raw == it || raw.startsWith("$it/") }) return false
    val decoded = try { UriUtils.decode(raw, UTF_8) } catch (_: IllegalArgumentException) { return false }
    // Check separators and dot segments even if another HTTP layer decodes once more.
    // Forward the original URI so a model ID containing literal "%2F" survives exactly.
    val path = if ('%' in decoded) decoded.replace("%2e", ".", true).replace("%2f", "/", true)
        .replace("%5c", "\\", true).replace("%3b", ";", true) else decoded
    if (path.startsWith("$PORTAL_API_PREFIX/payments/")) return paymentCallbackPath(raw)
    if ('\\' in path || path.any(Char::isISOControl)) return false
    return path.split('/').none { it.substringBefore(';') in setOf(".", "..") }
}
