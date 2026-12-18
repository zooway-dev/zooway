package org.zooway.control.http

import org.zooway.common.http.PageResponse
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
    val detail = when (error) {
        is ControlProblem -> error.pageMessage()
        is ResponseStatusException -> error.reason
        is MissingServletRequestParameterException -> "缺少必填参数 ${error.parameterName}。"
        is MethodArgumentTypeMismatchException -> "参数 ${error.name} 的格式无效。"
        is MethodArgumentNotValidException -> error.bindingResult.fieldErrors.joinToString { "${it.field} ${it.defaultMessage.orEmpty()}" }
        is HttpMessageNotReadableException -> {
            val path = (error.cause as? DatabindException)?.path.orEmpty().mapNotNull { it.propertyName }.joinToString(".")
            if (path.isEmpty()) "请提供格式正确、包含必填字段的 JSON 请求体。" else "请求体字段 ${path} 缺失或格式错误。"
        }
        is DataIntegrityViolationException -> "记录重复或与已有数据冲突，请核对后重试。"
        is ErrorResponse -> error.body.detail
        else -> null
    }
    val id = request.controlRequestId()
    request.setAttribute(PAGE_OUTCOME, code)
    if (code == 500) log.error("Control page request failed requestId={}", id, cause)
    return PageResponse.failure(code, detail, id)
}

private fun ControlProblem.pageMessage() = buildString {
    append(reason.orEmpty())
    val info = body.properties.orEmpty()
    val field = info["field"] as? String
    if (!field.isNullOrBlank() && field !in this) append("（${field}）")
    for ((key, label) in storageDetails) info[key]?.let { append("  ").append(label).append(" ").append(it) }
    (info["manualCommands"] as? Collection<*>)?.joinToString("\n")?.let { append("\n可手动执行\n").append(it) }
    (info["objects"] as? Collection<*>)?.takeIf { it.isNotEmpty() }?.let { objects ->
        append("  已清理 ").append(objects.joinToString { item ->
            if (item is Map<*, *>) (item["name"] ?: item["index"] ?: item["object"] ?: item).toString() else item.toString()
        })
    }
}

private val storageDetails = mapOf("releasedBytes" to "已释放字节数", "requiredExtraBytes" to "所需额外字节数",
    "availableDiskBytes" to "可用字节数", "shortfallBytes" to "缺少字节数")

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
