package org.zooway.protocol.llm.transport

import org.zooway.common.billing.BillingMode
import org.zooway.common.billing.mq.BillingMqUnavailable
import org.zooway.common.catalog.RuntimeCatalog.ForbiddenRule
import org.zooway.common.catalog.rewrite.AttemptRewrite
import org.zooway.common.catalog.rewrite.REWRITE_REVISION_HEADER
import org.zooway.common.delegation.ATTEMPT_RESULT_HEADER
import org.zooway.common.delegation.FAILOVER_HEADER
import org.zooway.common.delegation.PROVIDER_ACCEPTED_HEADER
import org.zooway.common.delegation.PROVIDER_HTTP_ERROR
import org.zooway.common.delegation.STREAM_RESULT_HEADER
import org.zooway.common.delegation.UNEXPECTED_EVENT_STREAM
import org.zooway.common.delegation.maskedProviderError
import org.zooway.common.lifecycle.InFlightCalls
import org.zooway.common.lifecycle.ServiceStopping
import org.zooway.common.observability.AttemptRef
import org.zooway.common.observability.reporting.capture.InferenceLog
import org.zooway.common.observability.reporting.BillingSpoolFull
import org.zooway.common.routing.ChannelRouting
import org.zooway.protocol.catalog.ChatAuthorization
import org.zooway.protocol.lifecycle.untilAttemptDeadline
import org.zooway.protocol.llm.conversion.ConversationConversion
import org.zooway.protocol.llm.conversion.ConvertedStream
import org.zooway.protocol.llm.sse.SseAnswer
import org.zooway.protocol.llm.sse.SseResponseRelay
import org.zooway.protocol.llm.usage.ChatUsageLog
import org.zooway.protocol.transport.InvalidUpstreamResponse
import org.zooway.protocol.transport.ProviderHttpClients
import org.zooway.protocol.transport.copyStatusAndTypeTo
import org.zooway.protocol.transport.upstreamReadFailure
import java.nio.ByteBuffer
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicReference
import org.slf4j.LoggerFactory
import org.springframework.core.io.buffer.DataBufferLimitException
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.InvalidMediaTypeException
import org.springframework.http.MediaType
import org.springframework.http.server.reactive.ServerHttpResponse
import org.springframework.http.server.reactive.ServerHttpResponseDecorator
import org.springframework.stereotype.Component
import org.springframework.web.reactive.function.BodyExtractors
import org.springframework.web.reactive.function.client.ClientResponse
import org.springframework.web.reactive.function.client.WebClient
import org.springframework.web.reactive.function.client.WebClientRequestException
import org.springframework.web.server.ResponseStatusException
import reactor.core.publisher.Mono
import reactor.netty.http.server.HttpServerResponse
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.ObjectMapper
import tools.jackson.databind.node.ObjectNode

private val providerRequestIdHeaders = listOf("x-request-id", "request-id", "x-ds-trace-id", "x-tt-logid", "x-amzn-requestid", "x-goog-request-id")

/** Emit the private receipt after the adapter consumed a complete result and before Netty writes the last chunk. */
private fun installStreamResult(downstream: ServerHttpResponse, relay: SseResponseRelay, record: ChatUsageLog, local: Runnable?) {
    val report = local ?: run {
        val completed = java.util.concurrent.atomic.AtomicBoolean()
        downstream.headers.add(HttpHeaders.TRAILER, STREAM_RESULT_HEADER)
        ServerHttpResponseDecorator.getNativeResponse<HttpServerResponse>(downstream)
            .trailerHeaders { trailers -> if (completed.get()) trailers.set(STREAM_RESULT_HEADER, "complete") }
        Runnable { completed.set(true) }
    }
    relay.onProviderEnd = { reason -> if (record.completed(reason)) report.run() }
}

@Component
internal class NativeChatTransport(
    private val httpClients: ProviderHttpClients,
    private val mapper: ObjectMapper,
    private val shutdown: InFlightCalls,
    private val reporting: org.zooway.common.config.LogReportingSettings,
) : NativeChatExchange {
    private val log = LoggerFactory.getLogger(javaClass)
    private val replyReader = mapper.readerFor(ObjectNode::class.java)
        .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
        .with(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)

    override fun execute(adapter: NativeChatClient, request: ObjectNode, downstream: ServerHttpResponse,
                         execution: ChatExecution, wire: ChatWire): Mono<Void> {
        // The credentials publisher's mapper can remain reachable until the response ends.
        val pending = AtomicReference<ObjectNode?>(request)
        return execution.endpoint.authProvider.authorize(execution.endpoint).untilAttemptDeadline(execution.expiresAt).onErrorMap { failure ->
            // Credential services can return credential material in an error. Log only the sanitized stage and HTTP status.
            val detail = execution.endpoint.authProvider.failureStage(failure)
            log.warn("provider_auth_unavailable endpointId={} auth={} stage={}", execution.endpoint.id, execution.endpoint.auth, detail)
            val status = if (System.currentTimeMillis() >= execution.expiresAt) HttpStatus.GATEWAY_TIMEOUT else HttpStatus.SERVICE_UNAVAILABLE
            rejectedBeforeProvider(execution.requestHeaders, ResponseStatusException(status, "Provider authentication unavailable"))
        }.flatMap { auth -> executeAuthorized(adapter, checkNotNull(pending.getAndSet(null)), downstream, execution, auth, wire) }
    }

    private fun executeAuthorized(adapter: NativeChatClient, request: ObjectNode, downstream: ServerHttpResponse,
                                  execution: ChatExecution, auth: ChatAuthorization, wire: ChatWire): Mono<Void> {
        val endpoint = execution.endpoint
        val protocolHeaders = HttpHeaders()
        adapter.setProtocolHeaders(protocolHeaders, if (execution.conversion == null) execution.requestHeaders else HttpHeaders.EMPTY)
        val rewrite = execution.rewrite
        endpoint.upstreamHeaders.writeTo(protocolHeaders, rewrite?.values?.now)
        if (rewrite != null) try {
            rewrite.headers?.writeRequest(execution.requestHeaders, protocolHeaders, rewrite.values)
        } catch (_: IllegalArgumentException) {
            throw rejectedBeforeProvider(execution.requestHeaders,
                ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Invalid outbound rewrite header"))
        }
        val replyRules = rewrite?.takeIf { it.headers != null && execution.requestHeaders.containsHeader(REWRITE_REVISION_HEADER) }
        val (uri, streaming) = wire.prepare(request, protocolHeaders, execution, adapter.upstreamPath)
        val pending = AtomicReference<ObjectNode?>(request)
        val errorsOnly = reporting.captureMode == "errors-only"
        val billingMode = BillingMode.forDelegation(execution.requestHeaders.getFirst(BillingMode.HEADER))
        val framed = wire.frames
        val sanitize = wire.sanitizeReply
        execution.inspection?.outboundBody = request
        fun newSseResponseRelay(): SseResponseRelay {
            val answer = if (reporting.captureMode == "answer" && InferenceLog.enabled)
                SseAnswer(execution.conversion?.nativeProtocol ?: adapter.protocol, mapper,
                    framed?.let { it::captureAnswer } ?: adapter::captureAnswer) { index, bytes ->
                    InferenceLog.write("protocol", execution.attempt, "sse_answer", index, 0, bytes, 0, bytes.size, true,
                        indexText = reporting.indexBodyText)
                } else null
            return SseResponseRelay(execution.attempt, execution.expiresAt, shutdown, reporting.captureMode, answer, reporting.indexBodyText,
                billingMode == BillingMode.OFF, inspectBeforeCapture = sanitize != null)
        }
        var sseRelay = if (streaming) newSseResponseRelay() else null
        fun upstreamCall(post: WebClient.RequestBodyUriSpec, record: ChatUsageLog, outbound: AtomicReference<ByteArray?>) = Mono.deferContextual { context ->
            post.uri(uri)
                .httpRequest { outgoing ->
                    // WebClient has already applied its defaults, cookies and observation headers here.
                    outgoing.cookies.clear()
                    val headers = outgoing.headers
                    headers.clear()
                    headers.contentType = MediaType.APPLICATION_JSON
                    headers.accept = listOf(when {
                        !streaming -> MediaType.APPLICATION_JSON
                        framed != null -> framed.contentType
                        else -> MediaType.TEXT_EVENT_STREAM
                    })
                    headers.putAll(protocolHeaders)
                    auth.apply(headers, uri, checkNotNull(outbound.get()))
                    execution.inspection?.headers(headers)
                }
                // bodyValue would retain its byte array in WebClient's request until the SSE completes.
                .body { message, _ ->
                    val bytes = checkNotNull(outbound.get())
                    message.headers.contentLength = bytes.size.toLong()
                    message.writeWith(Mono.just(message.bufferFactory().wrap(bytes)))
                }
                .exchangeToMono { upstream ->
                    if (upstream.statusCode().value() == 401 || upstream.statusCode().value() == 403) auth.rejected()
                    val headers = upstream.headers().asHttpHeaders()
                    val providerRequestId = providerRequestIdHeaders.firstNotNullOfOrNull { name ->
                        headers.getFirst(name)?.takeIf(String::isNotBlank)
                    }
                    record.observeHttp(upstream.statusCode().value(), providerRequestId)
                    val successful = upstream.statusCode().is2xxSuccessful
                    if (successful && streaming && execution.requestHeaders.getFirst(STREAM_RESULT_HEADER) == "report") {
                        installStreamResult(downstream, checkNotNull(sseRelay), record, context.getOrDefault<Runnable>(STREAM_RESULT_HEADER, null))
                    }
                    val sent = outbound.getAndSet(null)
                    if (errorsOnly && !successful && sent != null && sseRelay?.isAttached() != false)
                        InferenceLog.body(execution.attempt, "send_to_provider", sent, reporting.indexBodyText)
                    if (successful) sseRelay?.providerAccepted = true
                    if (successful && execution.requestHeaders.getFirst(PROVIDER_ACCEPTED_HEADER) == "report") {
                        downstream.headers.set(PROVIDER_ACCEPTED_HEADER, "true")
                        val local = context.getOrDefault<Runnable>(PROVIDER_ACCEPTED_HEADER, null)
                        local?.run()
                        sseRelay?.flushPrivateHeaders = local == null
                    }
                    val responseLog = if (successful) log.atDebug() else log.atWarn()
                    responseLog.log("upstream_response endpointId={} status={} providerRequestId={}",
                        endpoint.id, upstream.statusCode().value(), providerRequestId)
                    val publicModel = (execution.publicModel ?: endpoint.outboundModel.takeIf { execution.conversion != null })
                        .takeIf { successful }
                    val eventStream = upstream.matchesType(MediaType.TEXT_EVENT_STREAM, framed == null && streaming && successful)
                    val binary = framed != null && successful && upstream.matchesType(framed.contentType, streaming)
                    if (successful && !streaming && (eventStream || binary)) {
                        // Subscribe and cancel on headers. WebClient's implicit body drain could wait for the SSE to end.
                        return@exchangeToMono upstream.body(BodyExtractors.toDataBuffers()).take(0, false)
                            .then(Mono.error(UnexpectedEventStream()))
                    }
                    if (successful && streaming && framed != null) {
                        if (!binary) return@exchangeToMono upstream.body(BodyExtractors.toDataBuffers()).take(0, false)
                            .then(Mono.error(InvalidUpstreamResponse()))
                        return@exchangeToMono framed.forward(upstream, downstream, execution, record, checkNotNull(sseRelay), replyReader)
                    }
                    val reportRejection = !successful && execution.publicModel != null &&
                        upstream.statusCode().value().toString() in execution.requestHeaders.getValuesAsList(FAILOVER_HEADER)
                    val hideError = sanitize != null || endpoint.hideProviderInErrors && execution.publicModel != null
                    val result = if (eventStream && !reportRejection && (successful || !hideError)) {
                        // An unmasked final refusal can itself be a stream. Do not wait for EOF to deliver its first frame.
                        if (!successful) reportRefusal(downstream, upstream.statusCode().value(), null, record, endpoint.forbiddenRules)
                        val relay = sseRelay ?: newSseResponseRelay().also { sseRelay = it }
                        val conversion = execution.conversion?.takeIf { successful }?.let {
                            ConvertedStream(it, publicModel ?: endpoint.outboundModel, execution.attempt.attemptId(), record::observedTokens)
                        }
                        val events = adapter.events(replyReader, mapper, record, publicModel, hideError, conversion, execution.hideUsageFrame,
                            sanitize, relay.answer?.let { it::accept })
                        // SSE can commit before the first usage event. Only immutable attempt context and HTTP fields are used.
                        if (successful && replyRules != null) replyRules.headers?.writeResponse(headers, downstream.headers, replyRules.values)
                        relay.forward(upstream, downstream, adapter.maxEventBytes, publicModel != null || conversion != null || sanitize != null,
                            events, conversion?.let { it::eof })
                    } else {
                        val reportResult = execution.requestHeaders.getFirst(ATTEMPT_RESULT_HEADER) == "report"
                        val captureBody = reporting.capture && (!errorsOnly || (!successful && sseRelay?.isAttached() != false))
                        val response = if (sanitize == null && captureBody && InferenceLog.enabled)
                            upstream.withInferenceBody(execution.attempt, reporting.indexBodyText) else upstream
                        response.forwardJson(downstream, adapter, record, sseRelay,
                            publicModel, reportResult, reportRejection, hideError, execution.conversion?.takeIf { successful },
                            execution.attempt, endpoint.forbiddenRules, errorsOnly && successful, sanitize, captureBody, replyRules)
                    }
                    if (successful) result else result.thenReturn("http_error")
                }
                .onErrorMap(WebClientRequestException::class.java) { failure ->
                    ResponseStatusException(HttpStatus.BAD_GATEWAY, "Upstream connection failed", failure)
                }
        }
        // The source can outlive the HTTP request after an SSE disconnect. Drain it independently.
        val exchange = shutdown.track { operation ->
            if (operation.stopped) return@track Mono.error(rejectedBeforeProvider(execution.requestHeaders, ServiceStopping()))
            if (System.currentTimeMillis() >= execution.expiresAt) {
                return@track Mono.error(rejectedBeforeProvider(execution.requestHeaders,
                    ResponseStatusException(HttpStatus.GATEWAY_TIMEOUT, "Protocol attempt deadline reached")))
            }
            val post = try {
                httpClients.chatPost(endpoint.proxy, billingMode)
            } catch (failure: BillingMqUnavailable) {
                return@track Mono.error(rejectedBeforeProvider(execution.requestHeaders, failure))
            }
            val body = checkNotNull(pending.getAndSet(null))
            val outbound = AtomicReference<ByteArray?>(mapper.writeValueAsBytes(body))
            if (reporting.capture && !errorsOnly) execution.logOutbound(mapper, body, checkNotNull(outbound.get()), reporting.indexBodyText)
            val record = try { execution.usageLog(streaming, body) } catch (full: BillingSpoolFull) {
                return@track Mono.error(rejectedBeforeProvider(execution.requestHeaders, full))
            }
            fun finish(reason: String) = record.writeFinalUsage(reason) { usage, first, completed ->
                sseRelay?.let {
                    it.answer?.finish(reason, usage, first, completed, !it.isAttached())
                    if (!completed && it.providerAccepted && reason != "cancelled" && reason != "non_sse") it.failed(reason)
                }
            }
            fun finishFailure(reason: String) {
                val bytes = outbound.getAndSet(null)
                if (errorsOnly && bytes != null && sseRelay?.isAttached() != false)
                    InferenceLog.body(execution.attempt, "send_to_provider", bytes, reporting.indexBodyText)
                finish(reason)
            }
            // Observe the tracked operation's terminal signal before shutdown releases it.
            // Closing the socket during a forced stop can surface a later WebClient error.
            operation.interruptible(upstreamCall(post, record, outbound).untilAttemptDeadline(execution.expiresAt))
                .doOnSuccess { reason -> finish(reason ?: "missing_terminal") }
                .doOnError { error ->
                    val reason = sseRelay?.terminalReason ?: when {
                        error is ServiceStopping || shutdown.forcing -> "shutdown"
                        error is DataBufferLimitException -> "response_too_large"
                        error is TimeoutException || System.currentTimeMillis() >= execution.expiresAt -> "deadline"
                        error is UnexpectedEventStream -> UNEXPECTED_EVENT_STREAM
                        error is ResponseStatusException && error.statusCode == HttpStatus.BAD_GATEWAY -> "upstream_error"
                        else -> "internal_error"
                    }
                    finishFailure(reason)
                }
                .doOnCancel {
                    val reason = when {
                        shutdown.forcing -> "shutdown"
                        System.currentTimeMillis() >= execution.expiresAt -> "deadline"
                        else -> "cancelled"
                    }
                    if (reason == "cancelled") {
                        outbound.set(null)
                        finish(reason)
                    } else finishFailure(sseRelay?.terminalReason ?: reason)
                }
                .onErrorMap(DataBufferLimitException::class.java) { error ->
                    ResponseStatusException(HttpStatus.BAD_GATEWAY, "Upstream response exceeds the configured size limit", error)
                }.then()
        }
        return sseRelay?.completeIndependently(exchange) ?: exchange
    }

    private fun reportRefusal(downstream: ServerHttpResponse, status: Int, body: ObjectNode?, record: ChatUsageLog,
                              rules: List<ForbiddenRule>): ChannelRouting.Cause {
        val cause = classifyProviderRefusal(status, body, rules)
        record.refusal(cause, chatRejection(status, body, cause))
        downstream.headers.set(ChannelRouting.OUTCOME, cause.name)
        return cause
    }

    private fun ClientResponse.forwardJson(
        downstream: ServerHttpResponse,
        adapter: NativeChatClient,
        record: ChatUsageLog,
        sseRelay: SseResponseRelay?,
        publicModel: String?,
        reportResult: Boolean,
        reportRejection: Boolean,
        hideError: Boolean,
        conversion: ConversationConversion?,
        attempt: AttemptRef,
        forbiddenRules: List<ForbiddenRule>,
        captureError: Boolean,
        sanitize: ((ObjectNode) -> Boolean)?,
        captureBody: Boolean,
        replyRules: AttemptRewrite?,
    ): Mono<String> {
        val body = bodyToMono(ByteArray::class.java).onErrorMap(Exception::class.java, ::upstreamReadFailure)
        return body.defaultIfEmpty(ByteArray(0)).flatMap { bytes ->
            val reply = readObject { replyReader.readValue(bytes) }
            if (sanitize == null && captureError && (reply == null || adapter.isErrorEnvelope(reply)))
                InferenceLog.body(attempt, "received_no_stream_info", bytes, reporting.indexBodyText)
            if (reply == null && (publicModel != null || conversion != null)) throw InvalidUpstreamResponse()
            val observed = adapter.observeJson(reply, record)
            if (sanitize != null && statusCode().is2xxSuccessful && reply != null && filteredOutput(reply))
                record.refusal(ChannelRouting.Cause.CONTENT, null)
            val publicError = publicModel != null && reply != null && adapter.isErrorEnvelope(reply)
            val reason = if (publicError) "upstream_error" else observed
            if (conversion != null && sseRelay != null && !publicError) throw InvalidUpstreamResponse()
            val masked = hideError && (publicError || !statusCode().is2xxSuccessful || sanitize != null &&
                (reply == null || reply.hasNonNull("error") || reply.text("type") == "error" || observed == "upstream_error"))
            val changed = !masked && reply != null && sanitize?.invoke(reply) == true
            val output = when {
                masked -> maskedProviderError
                conversion != null && !publicError && reply != null -> mapper.writeValueAsBytes(
                    conversion.reply(reply, publicModel ?: reply.text("model") ?: reply.text("modelVersion") ?: throw InvalidUpstreamResponse(),
                        attempt.attemptId(), java.time.Instant.now().epochSecond)
                        .json(conversion.inbound, record.observedTokens()))
                !publicError && reply != null && (adapter.expose(reply, publicModel) || changed) -> mapper.writeValueAsBytes(reply)
                else -> bytes
            }
            if (sanitize != null && InferenceLog.enabled && (captureBody || captureError && masked))
                InferenceLog.body(attempt, "received_no_stream_info", output, reporting.indexBodyText)
            copyStatusAndTypeTo(downstream, MediaType.APPLICATION_JSON_VALUE)
            if (replyRules != null && statusCode().is2xxSuccessful && !masked && reason == "complete" && reply != null)
                replyRules.headers?.writeResponse(headers().asHttpHeaders(), downstream.headers, replyRules.values)
            val refusal = if (!statusCode().is2xxSuccessful)
                reportRefusal(downstream, statusCode().value(), reply, record, forbiddenRules) else null
            if (masked) downstream.headers.contentType = MediaType.APPLICATION_JSON
            // A complete provider refusal is safe to hand back to the scheduler. A read failure never reaches here.
            if (reportRejection && refusal != ChannelRouting.Cause.CONTENT) downstream.headers.set(FAILOVER_HEADER, PROVIDER_HTTP_ERROR)
            if (publicError) downstream.statusCode = HttpStatus.BAD_GATEWAY
            if (reportResult && publicModel != null && sseRelay == null && reason == "complete") {
                downstream.headers.set(ATTEMPT_RESULT_HEADER, "complete")
            }
            val writer = downstream.writeWith(Mono.just(downstream.bufferFactory().wrap(output)))
            (sseRelay?.whileAttached(writer) ?: writer).thenReturn(if (sseRelay != null && reason == "complete") "non_sse" else reason)
        }
    }
}

private fun ClientResponse.withInferenceBody(attempt: AttemptRef, indexText: Boolean): ClientResponse {
    var piece = 0L
    val tail = if (indexText) InferenceLog.SearchTail() else null
    return mutate().body { original ->
        original.doOnNext { buffer ->
            val bytes = ByteArray(buffer.readableByteCount())
            if (bytes.isNotEmpty()) {
                buffer.toByteBuffer(buffer.readPosition(), ByteBuffer.wrap(bytes), 0, bytes.size)
                piece = InferenceLog.write("protocol", attempt, "received_no_stream_info", 0, piece, bytes, 0, bytes.size, false,
                    previous = tail, indexText = indexText)
            }
        }.doOnComplete {
            InferenceLog.write("protocol", attempt, "received_no_stream_info", 0, piece, byteArrayOf(), 0, 0, true,
                previous = tail, indexText = indexText)
        }
    }.build()
}

private fun ClientResponse.matchesType(type: MediaType, fallback: Boolean): Boolean = try {
    headers().contentType().map(type::includes).orElse(fallback)
} catch (_: InvalidMediaTypeException) {
    throw InvalidUpstreamResponse()
}
