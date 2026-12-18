package org.zooway.control.http

import org.zooway.common.observability.AttemptRef
import org.zooway.common.access.AuditOrigin
import org.zooway.common.access.IpNetwork
import org.zooway.common.observability.GatewayRequestId
import jakarta.servlet.ServletRequest
import jakarta.servlet.ServletRequestWrapper
import jakarta.servlet.http.HttpServletRequest
import java.time.Instant

private const val TRACE_ID_ATTRIBUTE = "org.zooway.control.requestId"
internal const val REQUEST_ID_HEADER = "X-Request-Id"

/** Ignore remoteAddr rewritten by a servlet Forwarded-header wrapper when establishing the actual peer. */
internal fun ServletRequest.socketRequest(): HttpServletRequest? {
    var original = this
    while (original is ServletRequestWrapper) original = original.request
    return original as? HttpServletRequest
}

internal fun auditSourceIp(request: HttpServletRequest): String =
    request.getAttribute(AuditOrigin.HEADER) as? String
        ?: request.socketRequest()?.remoteAddr?.takeIf { IpNetwork.literal(it) != null }.orEmpty()

internal fun HttpServletRequest.controlRequestId(): String {
    (getAttribute(TRACE_ID_ATTRIBUTE) as? String)?.let { return it }
    val incoming = getHeaders(REQUEST_ID_HEADER).toList().singleOrNull()
    val id = incoming?.takeIf(AttemptRef::validId) ?: GatewayRequestId.create(Instant.now())
    setAttribute(TRACE_ID_ATTRIBUTE, id)
    return id
}
