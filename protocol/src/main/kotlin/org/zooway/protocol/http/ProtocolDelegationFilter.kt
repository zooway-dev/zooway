package org.zooway.protocol.http

import org.zooway.common.billing.BillingMode
import org.zooway.common.config.DelegationSettings
import org.zooway.common.lifecycle.Readiness
import java.security.MessageDigest
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Component
import org.springframework.web.server.ServerWebExchange
import org.springframework.web.server.WebFilter
import org.springframework.web.server.WebFilterChain
import reactor.core.publisher.Mono

/** Only the standalone Protocol registers this filter. Embedded calls use the JVM entry point. */
@Component
internal class ProtocolDelegationFilter(delegation: DelegationSettings) : WebFilter {

    private val expected = delegation.gatewayToken.also { require(it.length in 32..512) { "Configure a Protocol delegation credential" } }
        .toByteArray(Charsets.UTF_8)

    override fun filter(exchange: ServerWebExchange, chain: WebFilterChain): Mono<Void> {
        val path = exchange.request.path.pathWithinApplication().value()
        if (path == "/internal/metrics" || path == Readiness.PATH) return chain.filter(exchange)
        val header = exchange.request.headers[HttpHeaders.AUTHORIZATION]?.singleOrNull()
        if (header != null && header.startsWith("Bearer ", true) &&
            MessageDigest.isEqual(expected, header.substring(7).toByteArray(Charsets.UTF_8))) {
            val modes = exchange.request.headers[BillingMode.HEADER]
            val mode = if (modes == null) BillingMode.FULL else BillingMode.entries.firstOrNull { it.wire == modes.singleOrNull() }
            if (mode != null) return chain.filter(exchange).contextWrite { it.put(BillingMode::class.java, mode) }
            exchange.response.statusCode = HttpStatus.BAD_REQUEST
            return exchange.response.setComplete()
        }
        exchange.response.statusCode = HttpStatus.UNAUTHORIZED
        exchange.response.headers.set(HttpHeaders.WWW_AUTHENTICATE, "Bearer")
        return exchange.response.setComplete()
    }
}
