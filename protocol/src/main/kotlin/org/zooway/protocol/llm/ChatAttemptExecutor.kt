package org.zooway.protocol.llm

import org.zooway.common.billing.BillingMode
import org.zooway.common.billing.mq.BillingMqNode
import org.zooway.common.catalog.ChatApi
import org.zooway.common.delegation.ATTEMPT_RESULT_HEADER
import org.zooway.common.delegation.ENDPOINT_ID_HEADER
import org.zooway.common.delegation.FAILOVER_HEADER
import org.zooway.common.delegation.NOT_DISPATCHED
import org.zooway.common.delegation.PREPAID_MAX_OUTPUT_HEADER
import org.zooway.common.delegation.MIXED_CATALOG_REVISION_HEADER
import org.zooway.common.delegation.SYSTEM_PROMPT_VERSIONS_HEADER
import org.zooway.common.delegation.UNEXPECTED_EVENT_STREAM
import org.zooway.common.observability.AttemptRef
import org.zooway.common.observability.reporting.capture.InferenceLog
import org.zooway.protocol.lifecycle.untilAttemptDeadline
import org.zooway.protocol.llm.conversion.MissingMessagesOutputLimit
import org.zooway.protocol.llm.transport.ChatClient
import org.zooway.protocol.llm.transport.PrepaidRequestRejected
import org.zooway.protocol.llm.transport.StatefulReference
import org.zooway.protocol.llm.transport.UnexpectedEventStream
import org.zooway.protocol.llm.transport.rejectedBeforeProvider
import java.time.Duration
import java.util.EnumMap
import java.util.concurrent.TimeoutException
import org.slf4j.LoggerFactory
import org.springframework.core.codec.DecodingException
import org.springframework.core.io.buffer.DataBufferLimitException
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.stereotype.Component
import org.springframework.web.server.ResponseStatusException
import org.springframework.web.server.ServerWebExchange
import org.springframework.web.util.UriUtils
import reactor.core.publisher.Mono
import tools.jackson.databind.ObjectMapper
import tools.jackson.databind.node.ObjectNode

@Component
internal class ChatAttemptExecutor(
    private val endpoints: ChatRouteLookup, private val mapper: ObjectMapper, clients: List<ChatClient>,
) {
    // Extra endpoint adapters can share an API. Only its canonical protocol defines the inbound contract.
    private val inbound = EnumMap<ChatApi, ChatClient>(ChatApi::class.java).apply {
        for (client in clients) {
            if (client.protocol != client.api.profile) continue
            require(put(client.api, client) == null) { "Duplicate inbound client for ${client.api}" }
        }
        require(keys.containsAll(ChatApi.entries)) { "Missing inbound clients for ${ChatApi.entries - keys}" }
    }
    private val log = LoggerFactory.getLogger(javaClass)

    fun execute(
        api: ChatApi,
        exchange: ServerWebExchange,
        body: Mono<ObjectNode>,
    ): Mono<Void> = Mono.deferContextual { context ->
        val client = inbound.getValue(api)
        val now = System.currentTimeMillis()
        val headers = exchange.request.headers
        val response = exchange.response
        val publicDelegation = headers.containsHeader("X-Gateway-Public-Model")
        val invalidMetadata = if (publicDelegation) HttpStatus.INTERNAL_SERVER_ERROR else HttpStatus.BAD_REQUEST
        val attempt = context.getOrDefault<AttemptRef>(AttemptRef::class.java, null)

        fun reject(status: HttpStatus, message: String = status.reasonPhrase, failover: String? = null,
                   beforeDispatch: Boolean = true, stateful: StatefulReference? = null): Mono<Void> {
            if (response.isCommitted) return Mono.error(IllegalStateException("Protocol response interrupted"))
            response.statusCode = status
            response.headers.contentType = MediaType.APPLICATION_JSON
            if (beforeDispatch && publicDelegation && headers.containsHeader(PREPAID_MAX_OUTPUT_HEADER)) {
                response.headers.set(ATTEMPT_RESULT_HEADER, NOT_DISPATCHED)
            } else response.headers.remove(ATTEMPT_RESULT_HEADER)
            response.headers.remove(HttpHeaders.RETRY_AFTER)
            if (failover == null) response.headers.remove(FAILOVER_HEADER) else response.headers.set(FAILOVER_HEADER, failover)
            val error = client.errorBody(status, response.headers.getFirst("X-Request-Id"), message, stateful)
            val bytes = mapper.writeValueAsBytes(error)
            if (attempt != null) InferenceLog.body(attempt, "protocol_error_response", bytes)
            return response.writeWith(Mono.just(response.bufferFactory().wrap(bytes)))
        }

        if (attempt == null) return@deferContextual reject(invalidMetadata)
        log.debug("protocol_request_received api={}", api)
        val deadline = headers["X-Request-Deadline-Ms"]?.singleOrNull()?.toLongOrNull()
            ?: return@deferContextual reject(invalidMetadata)
        response.headers.set("X-Request-Id", attempt.requestId())
        response.headers.set("X-Attempt-Id", attempt.attemptId())
        val expiresAt = minOf(deadline, now + Duration.ofSeconds(300).toMillis())
        val publicModel = headers.decodedName("X-Gateway-Public-Model")
        if (publicDelegation && publicModel == null) return@deferContextual reject(invalidMetadata)
        val endpointId = headers.decodedName(ENDPOINT_ID_HEADER) ?: return@deferContextual reject(invalidMetadata)

        val mq = BillingMqNode.active
        if (mq != null && BillingMode.forDelegation(headers.getFirst(BillingMode.HEADER)) == BillingMode.FULL && !mq.admit()) {
            return@deferContextual reject(HttpStatus.SERVICE_UNAVAILABLE, "Billing evidence unavailable")
        }

        val incoming = body.onErrorMap(Exception::class.java) { failure ->
            val status = (failure as? ResponseStatusException)?.statusCode
            val rejection = when {
                failure is DataBufferLimitException || status == HttpStatus.CONTENT_TOO_LARGE ->
                    ResponseStatusException(if (publicDelegation) HttpStatus.SERVICE_UNAVAILABLE else HttpStatus.CONTENT_TOO_LARGE)
                failure is DecodingException || status == HttpStatus.BAD_REQUEST -> ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid JSON request")
                else -> failure
            }
            if (rejection is ResponseStatusException) rejectedBeforeProvider(headers, rejection) else rejection
        }
        incoming.flatMap { requestBody ->
            if (System.currentTimeMillis() >= expiresAt) {
                return@flatMap reject(HttpStatus.GATEWAY_TIMEOUT)
            }
            val model = client.requestModel(requestBody, publicModel) ?: return@flatMap reject(HttpStatus.BAD_REQUEST)
            if (publicModel != null && model != publicModel) return@flatMap reject(invalidMetadata)
            val systemPrompt: String?
            val route = try {
                systemPrompt = endpoints.systemPrompt(headers.getFirst(SYSTEM_PROMPT_VERSIONS_HEADER))
                val mixed = headers[MIXED_CATALOG_REVISION_HEADER]
                val selected = if (mixed == null) endpoints[endpointId, api] else {
                    val revision = mixed.singleOrNull()?.toLongOrNull() ?: return@flatMap reject(invalidMetadata)
                    endpoints.mixedRoute(endpointId, api, publicModel ?: return@flatMap reject(invalidMetadata), revision,
                        headers[PREPAID_MAX_OUTPUT_HEADER]?.singleOrNull()?.toLongOrNull())
                }
                selected ?: throw ResponseStatusException(
                    if (publicModel == null) HttpStatus.BAD_REQUEST else HttpStatus.SERVICE_UNAVAILABLE, "Endpoint unavailable for this API")
            } catch (unavailable: ResponseStatusException) {
                if (unavailable.statusCode.is5xxServerError) log.warn(
                    "protocol_route_unavailable requestId={} attemptId={} endpointId={} api={} reason={}",
                    attempt.requestId(), attempt.attemptId(), endpointId, api.profile, unavailable.reason)
                return@flatMap reject(HttpStatus.valueOf(unavailable.statusCode.value()))
            }
            route.execute(requestBody, response, attempt, expiresAt, headers, publicModel, systemPrompt = systemPrompt)
        }.untilAttemptDeadline(expiresAt).onErrorResume(Exception::class.java) { failure ->
            val status = when (failure) {
                is TimeoutException -> HttpStatus.GATEWAY_TIMEOUT
                is ResponseStatusException -> HttpStatus.resolve(failure.statusCode.value()) ?: HttpStatus.INTERNAL_SERVER_ERROR
                else -> HttpStatus.INTERNAL_SERVER_ERROR
            }
            if (status == HttpStatus.INTERNAL_SERVER_ERROR) {
                val at = failure.stackTrace.firstOrNull { it.className.startsWith("org.zooway.") }
                log.error("Protocol execution failed requestId={} attemptId={} status=500 cause={} at={}",
                    attempt.requestId(), attempt.attemptId(), failure.javaClass.name, at)
            } else {
                log.warn("Protocol execution failed requestId={} attemptId={} status={} cause={}",
                    attempt.requestId(), attempt.attemptId(), status.value(), failure.javaClass.simpleName)
            }
            if (response.isCommitted) return@onErrorResume Mono.error(failure)
            val failover = UNEXPECTED_EVENT_STREAM.takeIf {
                failure is UnexpectedEventStream && publicDelegation && it in headers.getValuesAsList(FAILOVER_HEADER)
            }
            val local = if (failure is PrepaidRequestRejected) failure.cause else failure
            val message = when {
                local is MissingMessagesOutputLimit -> local.reason
                status == HttpStatus.BAD_REQUEST && failure is ResponseStatusException -> failure.reason
                else -> null
            }
            reject(status, message ?: status.reasonPhrase, failover, beforeDispatch = failure is PrepaidRequestRejected,
                stateful = local as? StatefulReference)
        }
    }
}

private fun HttpHeaders.decodedName(name: String): String? {
    val encoded = this[name]?.singleOrNull() ?: return null
    val value = try { UriUtils.decode(encoded, Charsets.UTF_8) } catch (_: IllegalArgumentException) { return null }
    return value.takeIf { it.isNotBlank() && it.none(Char::isISOControl) }
}
