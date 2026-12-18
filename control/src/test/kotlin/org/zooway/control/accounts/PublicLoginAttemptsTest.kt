package org.zooway.control.accounts

import org.zooway.common.access.WebAudience
import org.zooway.control.accounts.login.PublicLoginAttempts
import org.zooway.control.http.auditSourceIp
import jakarta.servlet.http.HttpServletRequestWrapper
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.springframework.http.HttpStatus
import org.springframework.mock.env.MockEnvironment
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.web.server.ResponseStatusException

class PublicLoginAttemptsTest {
    @Test fun `unsigned forwarded addresses do not change the Control source`() {
        val connection = MockHttpServletRequest().apply { remoteAddr = "192.0.2.10" }
        val forwarded = object : HttpServletRequestWrapper(connection) {
            override fun getRemoteAddr(): String = "192.0.2.99"
        }
        assertEquals("192.0.2.10", auditSourceIp(forwarded))
    }

    @Test fun `failed and concurrent password checks share a bounded window per source and audience`() {
        var minute = 10L
        val guard = PublicLoginAttempts(MockEnvironment().withProperty("control.accounts.login-failures-per-minute", "2")) { minute }
        val request = MockHttpServletRequest()
        request.remoteAddr = "192.0.2.10"
        val portal = WebAudience.PORTAL
        val wrong = assertThrows(ResponseStatusException::class.java) {
            guard.authenticate(request, portal) { throw ResponseStatusException(HttpStatus.UNAUTHORIZED) }
        }
        assertEquals(HttpStatus.UNAUTHORIZED, wrong.statusCode)
        guard.authenticate(request, portal) {
            val saturated = assertThrows(ResponseStatusException::class.java) {
                guard.authenticate(request, portal) { error("Password verification must be skipped") }
            }
            assertEquals(HttpStatus.TOO_MANY_REQUESTS, saturated.statusCode)
            guard.authenticate(request, WebAudience.ADMIN) { true }
        }
        guard.authenticate(request, portal) { true }
        minute++
        guard.authenticate(request, portal) { guard.authenticate(request, portal) { true } }
    }

    @Test fun `Browser authorization starts and failed logins behind one NAT have independent configurable limits`() {
        checkBudgets(MockEnvironment(), starts = 120, failures = 30)
        checkBudgets(MockEnvironment().withProperty("control.accounts.login-failures-per-minute", "1"), starts = 120, failures = 1)
        checkBudgets(MockEnvironment().withProperty("control.accounts.oidc-starts-per-minute", "2"), starts = 2, failures = 30)
    }

    private fun checkBudgets(env: MockEnvironment, starts: Int, failures: Int) {
        var minute = 10L
        val guard = PublicLoginAttempts(env) { minute }
        val request = MockHttpServletRequest().apply { remoteAddr = "192.0.2.10" }
        val portal = WebAudience.PORTAL
        repeat(starts - 1) { guard.startAuthorization(request, portal) }
        repeat(failures) {
            val failure = assertThrows(ResponseStatusException::class.java) {
                guard.authenticate(request, portal) { throw ResponseStatusException(HttpStatus.UNAUTHORIZED) }
            }
            assertEquals(HttpStatus.UNAUTHORIZED, failure.statusCode)
        }
        guard.startAuthorization(request, portal)
        assertEquals(HttpStatus.TOO_MANY_REQUESTS, assertThrows(ResponseStatusException::class.java) {
            guard.startAuthorization(request, portal)
        }.statusCode)
        assertEquals(HttpStatus.TOO_MANY_REQUESTS, assertThrows(ResponseStatusException::class.java) {
            guard.authenticate(request, portal) { error("The failed login budget is exhausted") }
        }.statusCode)
        guard.startAuthorization(request, WebAudience.ADMIN)
        minute++
        guard.startAuthorization(request, portal)
        guard.authenticate(request, portal) { true }
    }
}
