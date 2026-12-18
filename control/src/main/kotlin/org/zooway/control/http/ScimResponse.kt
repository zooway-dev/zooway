package org.zooway.control.http

import org.zooway.common.access.SCIM_MEDIA
import org.zooway.common.access.scimError
import jakarta.servlet.http.HttpServletRequest
import org.slf4j.LoggerFactory
import org.springframework.core.NestedExceptionUtils
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.http.converter.HttpMessageNotReadableException
import org.springframework.web.ErrorResponse
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException
import org.springframework.web.server.ResponseStatusException

internal class ScimProblem(status: HttpStatus, reason: String, val type: String? = null) : ResponseStatusException(status, reason)

private val scimLog = LoggerFactory.getLogger("org.zooway.control.http.ScimResponse")

internal fun scimFailure(request: HttpServletRequest, error: Throwable?, fallback: Int = 500): ResponseEntity<Map<String, Any>> {
    val status = when (error) {
        is HttpMessageNotReadableException, is MethodArgumentTypeMismatchException -> 400
        is ErrorResponse -> error.statusCode.value()
        is DataIntegrityViolationException -> 409
        else -> fallback
    }
    val detail = (error as? ResponseStatusException)?.reason?.takeIf { status in 400..499 }
        ?: HttpStatus.resolve(status)?.reasonPhrase ?: "SCIM request failed"
    val headers = HttpHeaders()
    headers.contentType = MediaType.parseMediaType(SCIM_MEDIA)
    if (status in 500..599) {
        val requestId = request.controlRequestId()
        headers.set(REQUEST_ID_HEADER, requestId)
        scimLog.error("scim_request_failed requestId={} status={} cause={} rootCause={}", requestId, status,
            error?.javaClass?.name ?: "unknown", error?.let(NestedExceptionUtils::getMostSpecificCause)?.javaClass?.name ?: "unknown")
    }
    if (status == 401) headers.set(HttpHeaders.WWW_AUTHENTICATE, "Bearer")
    if (status == 429) headers.set(HttpHeaders.RETRY_AFTER, "60")
    return ResponseEntity.status(status).headers(headers).body(scimError(status, detail, (error as? ScimProblem)?.type))
}
