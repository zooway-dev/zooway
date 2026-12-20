package org.zooway.gateway.access

import org.zooway.common.access.AuditOrigin
import org.zooway.common.access.WebAudience
import org.zooway.common.access.WebSession
import org.zooway.common.access.publicIdentityLogin
import org.zooway.common.access.publicPaymentCallback
import org.zooway.common.access.scimPath
import org.zooway.common.access.scimRouteStatus
import org.zooway.common.config.ADMIN_API_PREFIX
import org.zooway.common.config.ADMIN_NAMESPACE
import org.zooway.common.config.MODEL_API_PREFIX
import org.zooway.common.config.PORTAL_API_PREFIX
import org.zooway.gateway.control.allowedControlPath
import org.zooway.gateway.config.GatewayAccountSettings
import java.net.InetAddress
import org.springframework.http.HttpMethod
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Component
import org.springframework.web.server.ServerWebExchange
import org.springframework.web.server.ResponseStatusException
import org.springframework.web.server.WebFilter
import org.springframework.web.server.WebFilterChain
import reactor.core.publisher.Mono

/** The three public credential boundaries. New portal and admin routes require a session by default. */
@Component
internal class PublicAuthenticationFilter(private val models: ManagedAccess, private val sessions: GatewayWebSessions,
                                          private val settings: GatewayAccountSettings) : WebFilter {
    override fun filter(exchange: ServerWebExchange, chain: WebFilterChain): Mono<Void> {
        val headers = exchange.request.headers
        val clean = if (headers.containsHeader(WebSession.HEADER) || headers.containsHeader(AuditOrigin.HEADER))
            exchange.mutate().request { request -> request.headers {
                it.remove(WebSession.HEADER)
                it.remove(AuditOrigin.HEADER)
            } }.build() else exchange
        val path = clean.request.path.pathWithinApplication().value()
        if (path.startsWith("$ADMIN_NAMESPACE/") || path.startsWith("$PORTAL_API_PREFIX/")) {
            if (!allowedControlPath(clean.request.uri.rawPath)) return Mono.error(ResponseStatusException(HttpStatus.NOT_FOUND))
            val ip = sourceAddress(clean.request, settings.trustedNetworks)?.let { InetAddress.getByAddress(it).hostAddress }.orEmpty()
            val requestId = clean.request.headers.getFirst("X-Request-Id").orEmpty()
            clean.attributes[AuditOrigin.HEADER] = AuditOrigin.sign(ip, requestId, settings.serviceToken)
        }
        return when {
            path.startsWith("$MODEL_API_PREFIX/") -> models.authenticate(clean, chain, path)
            scimPath(path) -> {
                val raw = clean.request.uri.rawPath
                val status = if (raw == path) scimRouteStatus(clean.request.method.name(), raw) else 404
                if (status == 200) chain.filter(clean) else Mono.error(ResponseStatusException(HttpStatus.valueOf(status)))
            }
            path.startsWith("$PORTAL_API_PREFIX/") -> portal(clean, chain, path.removePrefix(PORTAL_API_PREFIX))
            path.startsWith("$ADMIN_API_PREFIX/") -> admin(clean, chain, path.removePrefix(ADMIN_API_PREFIX))
            path.startsWith("$ADMIN_NAMESPACE/") -> admin(clean, chain, path.removePrefix(ADMIN_NAMESPACE))
            else -> chain.filter(clean)
        }
    }

    private fun portal(exchange: ServerWebExchange, chain: WebFilterChain, path: String): Mono<Void> {
        val method = exchange.request.method
        if (publicPaymentCallback(method.name(), exchange.request.uri.rawPath)) return chain.filter(exchange)
        if (publicIdentityLogin(WebAudience.PORTAL, method.name(), path) &&
            exchange.request.uri.rawPath == PORTAL_API_PREFIX + path) return chain.filter(exchange)
        if (method == HttpMethod.POST && path in portalLoginAndSignup) return chain.filter(exchange)
        if (method == HttpMethod.POST && path in resetPaths && exchange.request.uri.rawPath == PORTAL_API_PREFIX + path) return chain.filter(exchange)
        val guest = path in guestReads || path.startsWith("/catalog/models/")
        if (method in reads && guest && !exchange.request.headers.containsHeader("Authorization") &&
            !exchange.request.queryParams.containsKey("teamId")) return chain.filter(exchange)
        return sessions.authenticate(WebAudience.PORTAL, path, exchange, chain)
    }

    private fun admin(exchange: ServerWebExchange, chain: WebFilterChain, path: String): Mono<Void> {
        if (publicIdentityLogin(WebAudience.ADMIN, exchange.request.method.name(), path) &&
            exchange.request.uri.rawPath == ADMIN_API_PREFIX + path) return chain.filter(exchange)
        if (exchange.request.method == HttpMethod.POST && path in operatorLogin) return chain.filter(exchange)
        return sessions.authenticate(WebAudience.ADMIN, path, exchange, chain)
    }

    companion object {
        private val reads = setOf(HttpMethod.GET, HttpMethod.HEAD)
        private val portalLoginAndSignup = setOf("/account/login", "/account/registration/email", "/account/registration/confirm")
        private val resetPaths = setOf("/account/password-reset/email","/account/password-reset/confirm")
        private val guestReads = setOf("/catalog/models", "/catalog/changelog", "/announcements/active", "/settings/model-api-base",
            "/settings/public","/settings/site","/settings/site/support-channels")
        private val operatorLogin = setOf("/auth/login", "/auth/bootstrap", "/auth/change-password")
    }
}
