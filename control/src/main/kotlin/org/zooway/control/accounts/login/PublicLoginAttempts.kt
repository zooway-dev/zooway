package org.zooway.control.accounts.login

import org.zooway.common.access.WebAudience
import org.zooway.control.http.auditSourceIp
import org.zooway.control.http.controlRequestId
import jakarta.servlet.http.HttpServletRequest
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.core.env.Environment
import org.springframework.core.env.StandardEnvironment
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Component
import org.springframework.util.ConcurrentLruCache
import org.springframework.web.server.ResponseStatusException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/** Per-source budgets for login verification and for allocating authorization code state. */
@Component
internal class PublicLoginAttempts(env: Environment, private val currentMinute: () -> Long) {
    @Autowired
    constructor(env: Environment = StandardEnvironment()) : this(env, { TimeUnit.NANOSECONDS.toMinutes(System.nanoTime()) })

    private val failureLimit = env.getProperty("control.accounts.login-failures-per-minute", Int::class.java, 30)
    private val oidcStartLimit = env.getProperty("control.accounts.oidc-starts-per-minute", Int::class.java, 120)

    init {
        require(failureLimit > 0) { "control.accounts.login-failures-per-minute must be positive" }
        require(oidcStartLimit > 0) { "control.accounts.oidc-starts-per-minute must be positive" }
    }

    private class Window(val minute: Long, val used: AtomicInteger = AtomicInteger())
    private val windows = ConcurrentLruCache<Pair<WebAudience, String>, AtomicReference<Window?>>(4096) { AtomicReference() }
    private val starts = ConcurrentLruCache<Pair<WebAudience, String>, AtomicReference<Window?>>(4096) { AtomicReference() }
    private val lastLogged = AtomicLong(Long.MIN_VALUE)
    private val log = LoggerFactory.getLogger(javaClass)

    /** Each successful OIDC or corporate OAuth2 start allocates a short-lived state row. */
    fun startAuthorization(request: HttpServletRequest, audience: WebAudience) { reserve(starts, oidcStartLimit, request, audience) }

    private fun reserve(cache: ConcurrentLruCache<Pair<WebAudience,String>,AtomicReference<Window?>>, limit: Int,
                        request: HttpServletRequest, audience: WebAudience): Window {
        val address = auditSourceIp(request)
        val minute = currentMinute()
        val window = checkNotNull(cache.get(audience to address).updateAndGet { previous ->
            if (previous == null || previous.minute < minute) Window(minute) else previous
        })
        if (window.used.getAndUpdate { if (it < limit) it + 1 else it } >= limit) {
            report(request, audience, address, minute, "rate_limit")
            throw ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "Retry login after one minute.")
        }
        return window
    }

    fun <T> authenticate(request: HttpServletRequest, audience: WebAudience, external: Boolean = false, check: () -> T): T {
        val window = reserve(windows, failureLimit, request, audience)
        var invalid = false
        try {
            return check()
        } catch (error: ResponseStatusException) {
            // A wrong re-entered password consumes the same budget without invalidating a valid session.
            invalid = error.statusCode == HttpStatus.UNAUTHORIZED || error.body.properties?.get("code") == "CURRENT_PASSWORD_INVALID" ||
                external && error.statusCode in setOf(HttpStatus.FORBIDDEN,HttpStatus.CONFLICT)
            if (invalid) report(request, audience, auditSourceIp(request), window.minute, "invalid_credentials")
            throw error
        } finally {
            if (!invalid) window.used.decrementAndGet()
        }
    }

    private fun report(request: HttpServletRequest, audience: WebAudience, address: String, minute: Long, reason: String) {
        if (lastLogged.getAndAccumulate(minute, ::maxOf) < minute) {
            log.warn("public_login_rejected audience={} sourceIp={} requestId={} reason={}",
                audience, address, request.controlRequestId(), reason)
        }
    }
}
