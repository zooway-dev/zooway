package org.zooway.control.http

import org.zooway.common.http.PageResponse
import org.zooway.common.i18n.UiLanguage
import org.zooway.common.access.scimPath
import org.zooway.common.access.financialDownloadPath
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.slf4j.LoggerFactory
import org.springframework.core.Ordered
import org.springframework.core.annotation.Order
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.http.converter.HttpMessageNotReadableException
import org.springframework.web.ErrorResponse
import org.springframework.web.bind.MethodArgumentNotValidException
import org.springframework.web.bind.MissingServletRequestParameterException
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.RestControllerAdvice
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException
import org.springframework.web.server.ResponseStatusException
import tools.jackson.databind.DatabindException

private val log = LoggerFactory.getLogger("org.zooway.control.http.PageErrors")

internal fun pageFailure(request: HttpServletRequest, cause: Throwable?, defaultStatus: Int): PageResponse {
    // A field deserializer can reject a financial input with a precise path before MVC sees the conversion failure.
    val error = if (cause is HttpMessageNotReadableException)
        generateSequence(cause.cause) { it.cause }.filterIsInstance<ControlProblem>().firstOrNull() ?: cause else cause
    val code = when (error) {
        is DataIntegrityViolationException -> 409
        is HttpMessageNotReadableException, is MethodArgumentTypeMismatchException -> 400
        is ErrorResponse -> error.statusCode.value()
        else -> defaultStatus
    }
    val language = UiLanguage.from(request.getHeader(HttpHeaders.ACCEPT_LANGUAGE))
    val detail = when (error) {
        is ControlProblem -> error.pageMessage(language)
        is ResponseStatusException -> error.pageReason(language)
        is MissingServletRequestParameterException -> language.text("page.missing", error.parameterName)
        is MethodArgumentTypeMismatchException -> language.text("page.format", error.name)
        is MethodArgumentNotValidException -> error.bindingResult.fieldErrors.joinToString { "${it.field} ${it.defaultMessage.orEmpty()}" }
        is HttpMessageNotReadableException -> {
            val path = (error.cause as? DatabindException)?.path.orEmpty().mapNotNull { it.propertyName }.joinToString(".")
            if (path.isEmpty()) language.text("page.json") else language.text("page.jsonField", path)
        }
        is DataIntegrityViolationException -> language.text("page.duplicate")
        is ErrorResponse -> error.body.detail
        else -> null
    }
    val id = request.controlRequestId()
    request.setAttribute(PAGE_OUTCOME, code)
    if (code == 500) log.error("Control page request failed requestId={}", id, cause)
    return PageResponse.failure(code, detail, id, language)
}

private fun ControlProblem.pageMessage(language: UiLanguage) = buildString {
    append(pageReason(language).orEmpty())
    val info = body.properties.orEmpty()
    val field = info["field"] as? String
    if (!field.isNullOrBlank() && field !in this) append(language.text("page.field", field))
    for (key in storageDetails) info[key]?.let { append("  ").append(language.text("page.$key")).append(" ").append(it) }
    (info["manualCommands"] as? Collection<*>)?.joinToString("\n")?.let { appendLine().appendLine(language.text("page.run")).append(it) }
    (info["objects"] as? Collection<*>)?.takeIf { it.isNotEmpty() }?.let { objects ->
        append("  ").append(language.text("page.cleaned")).append(" ").append(objects.joinToString { item ->
            if (item is Map<*, *>) (item["name"] ?: item["index"] ?: item["object"] ?: item).toString() else item.toString()
        })
    }
}

private val storageDetails = listOf("releasedBytes", "requiredExtraBytes", "availableDiskBytes", "shortfallBytes")

@RestControllerAdvice
@Order(Ordered.HIGHEST_PRECEDENCE)
internal class ControlProblemHandler {
    @ExceptionHandler(Exception::class)
    fun handle(error: Exception, request: HttpServletRequest, response: HttpServletResponse): ResponseEntity<*> {
        if (!response.isCommitted && scimPath(request.requestURI.removePrefix(request.contextPath))) return scimFailure(request, error)
        if (!request.isPageRequest() || response.isCommitted) {
            if (error is ControlProblem && !response.isCommitted) return ResponseEntity.status(error.statusCode).body(error.body)
            throw error
        }
        val headers = HttpHeaders()
        if (error is ErrorResponse) headers.putAll(error.headers)
        headers.contentType = MediaType.APPLICATION_JSON
        headers.remove(HttpHeaders.CONTENT_LENGTH)
        headers.set(REQUEST_ID_HEADER, request.controlRequestId())
        response.resetBuffer()
        val outcome = pageFailure(request, error, 500)
        val download = financialDownloadPath(request.method, request.requestURI.removePrefix(request.contextPath))
        return ResponseEntity.status(if (download) outcome.code else 200).headers(headers).body(outcome)
    }
}
