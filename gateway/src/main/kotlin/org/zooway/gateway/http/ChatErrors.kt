package org.zooway.gateway.http

import org.zooway.common.catalog.ChatApi
import org.zooway.common.billing.WalletReservation
import org.zooway.common.billing.PrepaidLease
import org.zooway.common.catalog.GeminiAction
import org.zooway.common.observability.AttemptRef
import org.zooway.common.observability.reporting.capture.InferenceLog
import org.zooway.common.observability.RuntimeEvent
import org.zooway.common.observability.reporting.capture.TraceCapture
import org.zooway.common.billing.mq.BillingMqNode
import java.time.Instant
import org.slf4j.LoggerFactory
import org.springframework.cloud.gateway.filter.GatewayFilter
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.server.reactive.ServerHttpResponse
import org.springframework.web.reactive.function.client.WebClientResponseException
import org.springframework.web.server.ResponseStatusException
import reactor.core.publisher.Mono
import tools.jackson.databind.ObjectMapper
import tools.jackson.databind.json.JsonMapper

private val traceLog = LoggerFactory.getLogger("org.zooway.events.trace")
private val errorLog = LoggerFactory.getLogger("org.zooway.gateway.http.ChatErrors")
private val eventWriter = JsonMapper.shared().writer()

private fun recordLocalFailure(api: ChatApi, attempt: AttemptRef, failure: ResponseStatusException) {
    val known = failure as? GatewayAdmissionFailure
    val rate = failure as? CustomerRateDenied
    val cause = failure.cause
    val event = RuntimeEvent("gateway", "gateway_request_error", Instant.now(), attempt.requestId(), attempt.attemptId())
    event["api"] = api.path
    event["httpStatus"] = failure.statusCode.value()
    event["failureStage"] = if (rate != null) "customer_rate" else known?.stage ?: "gateway"
    event["failureCode"] = rate?.failureCode ?: known?.failureCode ?: "local_error"
    if (cause != null) event["causeType"] = cause.javaClass.simpleName
    if (cause is WebClientResponseException) event["controlHttpStatus"] = cause.statusCode.value()
    val warn = failure.statusCode.is5xxServerError
    val mq = BillingMqNode.active
    val line = if (warn || mq == null) eventWriter.writeValueAsString(event) else null
    if (TraceCapture.current.records(event)) {
        if (mq == null) traceLog.info("{}", line) else mq.observations.offer("trace", event, eventWriter)
    }
    if (warn) errorLog.warn("{}", line)
}

internal fun writeChatError(
    mapper: ObjectMapper,
    response: ServerHttpResponse,
    api: ChatApi,
    attempt: AttemptRef,
    failure: ResponseStatusException,
    code: String? = null,
    param: String? = null,
): Mono<Void> {
    val status = failure.statusCode
    // Preserve a structured reason for local limits only. Upstream 429s have their own attempt events.
    if (status.is5xxServerError || (status == HttpStatus.TOO_MANY_REQUESTS && TraceCapture.current != TraceCapture.NONE &&
            (failure is CustomerRateDenied || failure is GatewayAdmissionFailure))) {
        recordLocalFailure(api, attempt, failure)
    }
    response.headers.clear()
    response.statusCode = status
    val walletCode = (failure as? GatewayAdmissionFailure)?.failureCode
        ?.takeIf { it == WalletReservation.BUSY || it == PrepaidLease.RECALL_PENDING }
    if (walletCode != null) response.headers.set("X-Gateway-Error-Code", walletCode)
    if (walletCode == PrepaidLease.RECALL_PENDING) response.headers.set(HttpHeaders.RETRY_AFTER,"1")
    if (status == HttpStatus.UNAUTHORIZED) response.headers.set(HttpHeaders.WWW_AUTHENTICATE, "Bearer")
    response.headers.contentType = MediaType.APPLICATION_JSON
    val body = mapper.createObjectNode()
    val type = if (api == ChatApi.MESSAGES) {
        body.put("type", "error").put("request_id", attempt.requestId())
        when (status) {
            HttpStatus.UNAUTHORIZED -> "authentication_error"
            HttpStatus.FORBIDDEN -> "permission_error"
            HttpStatus.TOO_MANY_REQUESTS -> "rate_limit_error"
            HttpStatus.NOT_FOUND -> "not_found_error"
            HttpStatus.CONTENT_TOO_LARGE -> "request_too_large"
            HttpStatus.GATEWAY_TIMEOUT -> "timeout_error"
            else -> if (status.is4xxClientError) "invalid_request_error" else "api_error"
        }
    } else {
        when (status) {
            HttpStatus.UNAUTHORIZED -> "authentication_error"
            HttpStatus.FORBIDDEN -> "permission_error"
            HttpStatus.TOO_MANY_REQUESTS -> "rate_limit_error"
            else -> if (status.is4xxClientError) "invalid_request_error" else "server_error"
        }
    }
    val error = body.putObject("error").put("message", failure.reason ?: "Request failed")
    if (api == ChatApi.GEMINI) error.put("code", status.value()).put("status", GeminiAction.errorStatus(status.value()))
    else error.put("type", type)
    if (code != null) error.put("code", code)
    if (walletCode != null && api != ChatApi.GEMINI) error.put("code", walletCode)
    if (param != null) error.put("param", param)
    val bytes = mapper.writeValueAsBytes(body)
    InferenceLog.gatewayError(attempt, bytes)
    return response.writeWith(Mono.just(response.bufferFactory().wrap(bytes)))
}

internal fun rejectChatRequest(mapper: ObjectMapper, status: HttpStatus, code: String, message: String, param: String? = null) = GatewayFilter { exchange, _ ->
    Mono.deferContextual { ctx ->
        writeChatError(mapper, exchange.response, ChatApi.RESPONSES, ctx.get(AttemptRef::class.java),
            ResponseStatusException(status, message), code, param)
    }
}
