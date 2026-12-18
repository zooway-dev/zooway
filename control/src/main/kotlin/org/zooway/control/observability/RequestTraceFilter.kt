package org.zooway.control.observability

import org.zooway.common.access.AuditOrigin
import org.zooway.common.observability.AttemptRef
import org.zooway.control.http.REQUEST_ID_HEADER
import org.zooway.control.http.controlRequestId
import jakarta.servlet.DispatcherType
import jakarta.servlet.FilterChain
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.slf4j.LoggerFactory
import org.slf4j.MDC
import org.springframework.boot.web.servlet.FilterRegistrationBean
import org.springframework.core.Ordered
import org.springframework.core.env.Environment
import org.springframework.stereotype.Component
import org.springframework.web.filter.OncePerRequestFilter

@Component
internal class ControlTraceRegistration(env: Environment) : FilterRegistrationBean<RequestTraceFilter>(
    RequestTraceFilter(env.getRequiredProperty("control.accounts.service-token"))) {
    init {
        order = Ordered.HIGHEST_PRECEDENCE
        setDispatcherTypes(DispatcherType.REQUEST, DispatcherType.ASYNC, DispatcherType.ERROR)
    }
}

internal class RequestTraceFilter(private val serviceToken: String? = null) : OncePerRequestFilter() {
    private val log = LoggerFactory.getLogger(javaClass)
    override fun shouldNotFilterAsyncDispatch() = false
    override fun shouldNotFilterErrorDispatch() = false

    override fun doFilterInternal(request: HttpServletRequest, response: HttpServletResponse, chain: FilterChain) {
        val previous = MDC.getCopyOfContextMap()
        try {
            val id = request.controlRequestId()
            val origin = request.getHeader(AuditOrigin.HEADER)
            if (origin != null && serviceToken != null) {
                AuditOrigin.verified(origin, id, serviceToken)?.let { request.setAttribute(AuditOrigin.HEADER, it) }
            }
            MDC.put("requestId", id)
            if (!response.isCommitted) response.setHeader(REQUEST_ID_HEADER, id)
            val attempt = request.getHeaders("X-Attempt-Id").toList().singleOrNull()
            if (AttemptRef.validId(attempt)) MDC.put("attemptId", attempt) else MDC.remove("attemptId")
            log.debug("Control request {} {}", request.method, request.requestURI)
            chain.doFilter(request, response)
        } finally {
            if (previous == null) MDC.clear() else MDC.setContextMap(previous)
        }
    }

    override fun doFilterNestedErrorDispatch(request: HttpServletRequest, response: HttpServletResponse, chain: FilterChain) =
        doFilterInternal(request, response, chain)
}
