package org.zooway.control.directory.scim

import org.zooway.common.access.ModelKeyFormat
import org.zooway.common.access.SCIM_BASE
import org.zooway.common.access.WebAudience
import org.zooway.common.access.scimRouteStatus
import org.zooway.control.directory.DirectorySource
import org.zooway.control.directory.store.DirectorySourceQuery
import org.zooway.control.http.auditSourceIp
import org.zooway.control.http.controlRequestId
import org.zooway.control.http.unauthorized
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import org.slf4j.LoggerFactory
import org.springframework.core.env.Environment
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Component
import org.springframework.util.ConcurrentLruCache
import org.springframework.web.server.ResponseStatusException
import org.springframework.web.servlet.HandlerInterceptor
import org.springframework.web.servlet.config.annotation.InterceptorRegistry
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer

@Component
internal class ScimAccess(private val sources: DirectorySourceQuery, env: Environment) : HandlerInterceptor, WebMvcConfigurer {
    private val failures = ScimFailures(env.getProperty("control.accounts.scim-failures-per-minute", Int::class.java, 30))

    override fun addInterceptors(registry: InterceptorRegistry) {
        registry.addInterceptor(this).addPathPatterns(SCIM_BASE, "$SCIM_BASE/**").order(-10)
    }

    override fun preHandle(request: HttpServletRequest, response: HttpServletResponse, handler: Any): Boolean {
        val raw = request.requestURI.removePrefix(request.contextPath)
        val status = scimRouteStatus(request.method, raw)
        if (status != 200) throw ResponseStatusException(HttpStatus.valueOf(status))
        val key = raw.substring(SCIM_BASE.length + 1).substringBefore('/')
        val source = failures.authenticate(request) { source(request, key) }
        request.setAttribute(DirectorySource::class.java.name, source)
        return true
    }

    private fun source(request: HttpServletRequest, id: String): DirectorySource? {
        val token = scimBearer(request.getHeaders("Authorization").asSequence().singleOrNull()) ?: return null
        val source = sources.scim(id) ?: return null
        if (!source.secretEnv.startsWith("ZOOWAY_IDP_SECRET_SCIM_")) return null
        return source.takeIf { scimBearerMatches(token, System.getenv(source.secretEnv)) }
    }
}

/** Failed machine credentials share a budget per verified address across SCIM source names on this Control. */
internal class ScimFailures(private val limit: Int, private val minute: () -> Long = { TimeUnit.NANOSECONDS.toMinutes(System.nanoTime()) }) {
    init { require(limit > 0) { "control.accounts.scim-failures-per-minute must be positive" } }

    private data class Window(val minute: Long, val failures: Int)
    private val windows = ConcurrentLruCache<String, AtomicReference<Window>>(4096) { AtomicReference(Window(Long.MIN_VALUE, 0)) }
    private val lastWarn = AtomicLong(Long.MIN_VALUE)
    private val log = LoggerFactory.getLogger(ScimFailures::class.java)

    fun <T : Any> authenticate(request: HttpServletRequest, verify: () -> T?): T {
        verify()?.let { return it }
        val address = auditSourceIp(request)
        val now = minute()
        val previous = windows.get(address).getAndUpdate { window ->
            when {
                window.minute < now -> Window(now, 1)
                window.minute == now && window.failures < limit -> Window(now, window.failures + 1)
                else -> window
            }
        }
        reject(request, address, now, previous.minute == now && previous.failures >= limit)
    }

    private fun reject(request: HttpServletRequest, address: String, now: Long, limited: Boolean): Nothing {
        if (lastWarn.getAndAccumulate(now, ::maxOf) < now) {
            log.warn("scim_auth_rejected sourceIp={} requestId={} reason={}", address, request.controlRequestId(),
                if (limited) "rate_limit" else "invalid_credentials")
        }
        if (limited) throw ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "Retry SCIM authentication after one minute.")
        unauthorized()
    }
}

internal fun HttpServletRequest.scimSource() = getAttribute(DirectorySource::class.java.name) as? DirectorySource ?: unauthorized()

internal fun scimBearer(header: String?): String? {
    if (header == null || header.length !in 8..4103 || !header.startsWith("Bearer ", ignoreCase = true)) return null
    val token = header.substring(7)
    if (token.isBlank() || token.startsWith(ModelKeyFormat.PREFIX) || WebAudience.entries.any { token.startsWith(it.prefix) }) return null
    return token
}

internal fun scimBearerMatches(token: String, expected: String?): Boolean {
    if (expected.isNullOrBlank()) return false
    return MessageDigest.isEqual(expected.toByteArray(), token.toByteArray())
}
