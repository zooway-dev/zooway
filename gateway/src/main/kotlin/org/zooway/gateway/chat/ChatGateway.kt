package org.zooway.gateway.chat

import org.zooway.common.i18n.UiLanguage
import org.zooway.gateway.api.paths.ChatEndpoints
import org.zooway.common.catalog.ChatApi
import org.zooway.common.billing.BillingMode
import org.zooway.common.billing.mixedChatOutputLimit
import org.zooway.common.billing.mq.BillingMqNode
import org.zooway.common.billing.mq.BillingMqMessage
import org.zooway.common.catalog.GeminiAction
import org.zooway.common.catalog.rewrite.REWRITE_REVISION_HEADER
import org.zooway.common.config.DelegationSettings
import org.zooway.common.config.LogReportingSettings
import org.zooway.common.delegation.ALLOW_CONVERSION_HEADER
import org.zooway.common.delegation.ATTEMPT_RESULT_HEADER
import org.zooway.common.delegation.ChatDelegation
import org.zooway.common.delegation.ENDPOINT_ID_HEADER
import org.zooway.common.delegation.FAILOVER_HEADER
import org.zooway.common.delegation.INFERENCE_INPUT_ATTEMPT_HEADER
import org.zooway.common.delegation.MIXED_CATALOG_REVISION_HEADER
import org.zooway.common.delegation.NOT_DISPATCHED
import org.zooway.common.delegation.PREPAID_MAX_OUTPUT_HEADER
import org.zooway.common.delegation.PROVIDER_ACCEPTED_HEADER
import org.zooway.common.delegation.STREAM_RESULT_HEADER
import org.zooway.common.delegation.SYSTEM_PROMPT_VERSIONS_HEADER
import org.zooway.common.delegation.UNEXPECTED_EVENT_STREAM
import org.zooway.common.observability.AttemptRef
import org.zooway.common.observability.reporting.capture.InferenceLog
import org.zooway.common.observability.context.withAttempt
import org.zooway.common.observability.context.inAttempt
import org.zooway.gateway.access.ManagedAccess
import org.zooway.gateway.access.DiagnosticDispatch
import org.zooway.gateway.diagnostics.DiagnosticTransport
import org.zooway.gateway.access.ModelAccess
import org.zooway.gateway.billing.WalletAdmission
import org.zooway.gateway.config.GatewayNodeSettings
import org.zooway.gateway.config.GatewaySettings
import org.zooway.gateway.http.GatewayAdmissionFailure
import org.zooway.gateway.http.writeChatError
import org.zooway.gateway.observability.GatewayAttempts
import org.zooway.gateway.observability.GatewayRequestLifecycle
import org.zooway.gateway.routing.CandidateOrder
import org.zooway.gateway.routing.ChannelAdmission
import org.zooway.gateway.routing.ChannelPermit
import org.zooway.gateway.routing.CustomerRequestSlots
import org.zooway.gateway.routing.EndpointSlots
import org.zooway.gateway.routing.GatewayConcurrency
import org.zooway.gateway.routing.GatewayModels
import org.zooway.gateway.routing.PoolRanking
import org.zooway.gateway.routing.PublicModel
import org.zooway.gateway.routing.SelectedSystemPrompt
import java.net.ConnectException
import java.net.URI
import java.net.UnknownHostException
import java.time.Duration
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.SSLException
import org.slf4j.LoggerFactory
import org.springframework.cloud.gateway.filter.GatewayFilter
import org.springframework.cloud.gateway.filter.GatewayFilterChain
import org.springframework.cloud.gateway.filter.NettyWriteResponseFilter
import org.springframework.cloud.gateway.route.builder.GatewayFilterSpec
import org.springframework.cloud.gateway.support.ServerWebExchangeUtils
import org.springframework.core.Ordered
import org.springframework.core.ResolvableType
import org.springframework.core.codec.DecodingException
import org.springframework.core.io.buffer.DataBuffer
import org.springframework.core.io.buffer.DataBufferLimitException
import org.springframework.core.io.buffer.DefaultDataBufferFactory
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpMethod
import org.springframework.http.HttpStatus
import org.springframework.http.InvalidMediaTypeException
import org.springframework.http.MediaType
import org.springframework.http.codec.ServerCodecConfigurer
import org.springframework.http.server.reactive.ServerHttpRequest
import org.springframework.http.server.reactive.ServerHttpRequestDecorator
import org.springframework.http.server.reactive.ServerHttpResponse
import org.springframework.stereotype.Component
import org.springframework.web.reactive.function.UnsupportedMediaTypeException
import org.springframework.web.reactive.function.server.ServerRequest
import org.springframework.web.server.ResponseStatusException
import org.springframework.web.server.ServerWebExchange
import org.springframework.web.util.UriComponentsBuilder
import org.springframework.web.util.UriUtils
import reactor.core.publisher.Flux
import reactor.core.publisher.Mono
import reactor.util.context.ContextView
import reactor.netty.http.client.PrematureCloseException
import tools.jackson.core.JacksonException
import tools.jackson.databind.ObjectMapper
import tools.jackson.databind.node.ObjectNode

@Component
internal class ChatGateway(
    codecs: ServerCodecConfigurer,
    private val mapper: ObjectMapper,
    private val models: GatewayModels,
    private val embedded: ChatDelegation?,
    private val lifecycle: GatewayRequestLifecycle,
    private val accounts: ManagedAccess,
    private val wallet: WalletAdmission,
    private val concurrency: GatewayConcurrency,
    private val channels: ChannelAdmission,
    private val ranking: PoolRanking, private val diagnostics: DiagnosticTransport,
    gateway: GatewaySettings, delegation: DelegationSettings, nodeConfig: GatewayNodeSettings, reporting: LogReportingSettings,
) {
    private val protocolToken = delegation.gatewayToken
    private val requestTimeout = gateway.requestTimeout
    private val sseGroupDiagnostics = gateway.sseGroupDiagnostics
    private val maxRequestSize = nodeConfig.requestBodyLimit
    private val indexBodyText = reporting.indexBodyText
    private val capture = reporting.capture
    private val errorsOnly = reporting.captureMode == "errors-only"

    private val log = LoggerFactory.getLogger(javaClass)
    private val readers = codecs.readers
    private val jsonType = ResolvableType.forClass(ObjectNode::class.java)

    class Target(val api: ChatApi, baseUrl: URI) {
        val uri: URI = UriComponentsBuilder.fromUri(baseUrl)
            .pathSegment("internal").path("/${api.path}").build(true).toUri()
        private val forwardedHeaders = if (api == ChatApi.MESSAGES) listOf(HttpHeaders.ACCEPT, HttpHeaders.ACCEPT_LANGUAGE, "anthropic-version", "anthropic-beta")
            else listOf(HttpHeaders.ACCEPT, HttpHeaders.ACCEPT_LANGUAGE)

        fun request(incoming: ServerHttpRequest, remoteToken: String?): ServerHttpRequest.Builder {
            // Spring's mutate() copies every header. Keep its URI, context path and native request
            // handling, but only read the explicitly forwarded headers from the client.
            val request = object : ServerHttpRequestDecorator(incoming) {
                override fun getHeaders(): HttpHeaders = HttpHeaders.EMPTY
            }.mutate()
            if (remoteToken == null) request.path(uri.rawPath) else request.uri(uri)
            return request.headers { headers ->
                if (remoteToken != null) headers.setBearerAuth(remoteToken)
                headers.contentType = MediaType.APPLICATION_JSON
                for (name in forwardedHeaders) {
                    incoming.headers[name]?.let { headers.addAll(name, it) }
                }
            }
        }
    }

    private val base = when (gateway.protocolMode.lowercase()) {
        "remote" -> gateway.protocolBaseUrl.also { uri ->
            require(uri.scheme in setOf("http", "https") && uri.host != null &&
                uri.userInfo == null && uri.query == null && uri.fragment == null) {
                "gateway.protocol-base-url must be an HTTP(S) base URL"
            }
        }
        "embedded" -> {
            checkNotNull(embedded) { "Embedded Protocol was not initialized" }
            URI.create("embedded://protocol")
        }
        else -> error("gateway.protocol-mode must be remote or embedded")
    }

    init {
        require(requestTimeout.toMillis() > 0) { "gateway.request-timeout must be positive" }
    }

    fun target(api: ChatApi) = Target(api, base)

    fun filters(filters: GatewayFilterSpec, target: Target): GatewayFilterSpec {
        val delegation = GatewayFilter { exchange, chain ->
            Mono.deferContextual { context ->
                delegate(exchange, chain, target, context)
            }
        }
        // Wrap Netty's response writer so a long SSE stream shares the original deadline.
        filters.filter(delegation, NettyWriteResponseFilter.WRITE_RESPONSE_FILTER_ORDER - 1)

        val protocol = embedded ?: return filters.also {
            if (errorsOnly) it.filter({ exchange, chain ->
                // NettyRoutingFilter returns on private HTTP headers, before NettyWriteResponseFilter starts the public write.
                chain.filter(exchange).doOnSuccess {
                    if (exchange.response.headers.getFirst(PROVIDER_ACCEPTED_HEADER) == "true")
                        exchange.getAttribute<Runnable>(PROVIDER_ACCEPTED_HEADER)?.run()
                }
            }, NettyWriteResponseFilter.WRITE_RESPONSE_FILTER_ORDER + 1)
        }
        return filters.filter(
            { exchange, chain -> routeEmbedded(protocol, exchange, chain) },
            Ordered.LOWEST_PRECEDENCE,
        )
    }

    private fun routeEmbedded(
        protocol: ChatDelegation,
        exchange: ServerWebExchange,
        chain: GatewayFilterChain,
    ): Mono<Void> {
        val uri = exchange.getRequiredAttribute<URI>(ServerWebExchangeUtils.GATEWAY_REQUEST_URL_ATTR)
        if (uri.scheme != "embedded" || ServerWebExchangeUtils.isAlreadyRouted(exchange)) {
            return chain.filter(exchange)
        }

        ServerWebExchangeUtils.setAlreadyRouted(exchange)
        val api = ChatApi.entries.firstOrNull { uri.rawPath == "/internal/${it.path}" }
            ?: throw ResponseStatusException(HttpStatus.NOT_FOUND)
        if (exchange.request.method != HttpMethod.POST) {
            throw ResponseStatusException(HttpStatus.METHOD_NOT_ALLOWED)
        }
        return protocol.execute(api, exchange)
    }

    private fun delegate(exchange: ServerWebExchange, chain: GatewayFilterChain, target: Target, context: ContextView): Mono<Void> {
        val attempts = context.get<GatewayAttempts>(GatewayAttempts::class.java)
        val deadline = attempts.startedAt.toEpochMilli() + requestTimeout.toMillis()
        val response = exchange.response
        val input = if (errorsOnly) FailedInput(attempts.current) else null

        // Retain bounded, replayable bytes once. A later attempt gets its own buffer view of the same bytes.
        val body = if (exchange.request.headers.contentLength > maxRequestSize.toBytes()) {
            Mono.error<ByteArray>(ResponseStatusException(HttpStatus.CONTENT_TOO_LARGE, "Chat request body is too large"))
        } else {
            Mono.defer {
                val type = exchange.request.headers.contentType ?: MediaType.APPLICATION_OCTET_STREAM
                // The byte-array reader accepts any media type. Keep the configured JSON reader's content negotiation.
                if (readers.none { it.canRead(jsonType, type) }) {
                    throw ResponseStatusException(HttpStatus.UNSUPPORTED_MEDIA_TYPE, "Expected JSON content")
                }
                ServerRequest.create(exchange, readers).bodyToMono(ByteArray::class.java)
            }
        }
        return body
            .switchIfEmpty(Mono.error { ResponseStatusException(HttpStatus.BAD_REQUEST, "Expected a JSON request body") })
            .map { bytes ->
                if (input != null) input.begin(bytes)
                else if (capture) InferenceLog.request(attempts.current, bytes, indexBodyText)
                if (target.api != ChatApi.GEMINI) ChatRequestBody.scan(bytes, mapper, target.api) else {
                    val path = exchange.request.path.pathWithinApplication().value()
                    val action = ChatEndpoints.geminiAction(path) ?: throw ResponseStatusException(HttpStatus.NOT_FOUND, "Unknown Gemini action")
                    val name = UriUtils.decode(path.substringAfter(ChatEndpoints.GEMINI_MODELS).substringBeforeLast(':'), Charsets.UTF_8)
                    if (action == GeminiAction.COUNT) ChatRequestBody(bytes, name, true, action)
                    else ChatRequestBody.scan(bytes, mapper, target.api, name, action)
                }
            }
            .onErrorMap(::requestBodyError)
            .flatMap { request ->
                val access = accounts.authorize(context, exchange.request.headers, request.model, target.api.profile)
                submit(exchange, chain, target, attempts, deadline, request, input, access)
            }
            .onErrorMap({ it is ConnectException || it is PrematureCloseException || it is UnknownHostException || it is SSLException }) {
                ResponseStatusException(HttpStatus.BAD_GATEWAY, "Protocol service unavailable", it)
            }
            .timeout(Duration.ofMillis((deadline - System.currentTimeMillis()).coerceAtLeast(0)), Mono.defer {
                attempts.deadlineReached = true
                if (response.isCommitted) {
                    Mono.error(TimeoutException("Gateway request deadline reached"))
                } else {
                    Mono.error(ResponseStatusException(HttpStatus.GATEWAY_TIMEOUT, "Gateway request deadline reached"))
                }
            })
            .onErrorResume(Exception::class.java) { failure ->
                if (response.isCommitted) return@onErrorResume Mono.error(failure)
                input?.failed()
                val error = failure as? ResponseStatusException ?: ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR).also {
                    log.error("Gateway request failed requestId={} cause={}", attempts.current.requestId(), failure.javaClass.simpleName)
                }
                if (attempts.siteTrial != null && error is GatewayAdmissionFailure && error.stage == "channel_health")
                    exchange.getAttribute<DiagnosticDispatch>(DiagnosticDispatch.attribute)?.trialChannelFailure = error.failureCode
                writeChatError(mapper, response, target.api, attempts.current, error)
            }
            .doOnCancel { input?.clientLeft() }
    }

    private fun requestBodyError(error: Throwable): Throwable = when (error) {
        is UnsupportedMediaTypeException, is InvalidMediaTypeException ->
            ResponseStatusException(HttpStatus.UNSUPPORTED_MEDIA_TYPE, "Expected JSON content", error)
        is JacksonException, is DecodingException -> ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid JSON request", error)
        is DataBufferLimitException -> ResponseStatusException(HttpStatus.CONTENT_TOO_LARGE, "Chat request body is too large", error)
        else -> error
    }

    private fun submit(
        exchange: ServerWebExchange,
        chain: GatewayFilterChain,
        target: Target,
        attempts: GatewayAttempts,
        deadline: Long,
        body: ChatRequestBody,
        input: FailedInput?,
        access: ModelAccess,
    ): Mono<Void> {
        val name = body.model
        val client = access.client
        attempts.client = client
        val diagnostic = exchange.getAttribute<DiagnosticDispatch>(DiagnosticDispatch.attribute)
        val trial = diagnostic?.trial
        val model = if (trial != null) {
            val route = trial.target
            if (route.publicModel != name || route.protocol != target.api.profile || route.endpointId != diagnostic.call.endpointId ||
                !body.nonStreaming || body.geminiAction == GeminiAction.COUNT || route.catalogRevision != diagnostic.call.trial?.revision)
                throw ResponseStatusException(HttpStatus.FORBIDDEN)
            models.trial(route)
        } else models.byName[name] ?: throw ResponseStatusException(HttpStatus.NOT_FOUND, "Unknown model")
        val published = access.requireChatCandidates(model, target.api.profile,
            nativeOnly = trial != null || body.geminiAction == GeminiAction.COUNT)
        val mixed = model.mixedRoutes[target.api.profile]
        val crossModel = mixed != null && body.allowsMixedText(mapper)
        val prompts = if (target.api == ChatApi.SYSTEM_ONE) emptyMap() else model.systemPrompts(client, published)
        val candidates = published.filter { endpoint ->
            if (mixed != null && !crossModel && endpoint !in model.primaryEndpoints) return@filter false
            if (diagnostic == null) {
                val features = if (endpoint in prompts) body.requiredCapabilities + "systemInstruction" else body.requiredCapabilities
                model.supports(endpoint, target.api.profile, features)
            } else diagnostic.call.endpointId.isEmpty() || endpoint == diagnostic.call.endpointId
        }
        if (candidates.isEmpty()) {
            val status = if (published.any { it in model.candidates(target.api.profile) }) HttpStatus.SERVICE_UNAVAILABLE else HttpStatus.BAD_REQUEST
            throw ResponseStatusException(status, "No authorized endpoint supports the requested features")
        }
        if (body.geminiAction != GeminiAction.COUNT && BillingMode.current == BillingMode.FULL) {
            val mq = BillingMqNode.active
            if (mq != null) mq.requireReady() else attempts.reserveOutcome()
        }
        if (trial != null) {
            if (candidates.singleOrNull() != trial.target.endpointId) throw ResponseStatusException(HttpStatus.FORBIDDEN)
            attempts.siteTrial = trial
        }
        attempts.publicModel = model.name
        val extra = if (prompts.isEmpty()) 0 else candidates.maxOf { prompts[it]?.bytes ?: 0 }
        val inputBytes = body.inputBytes(extra)
        val mixedLimit = if (mixed != null && crossModel) {
            val limit = mixedChatOutputLimit(inputBytes, mixed.contextWindow(), mixed.maxOutputTokens())
            if (limit <= 0 || (body.requestedMaxOutputTokens ?: 0L) > limit)
                throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Input and requested output exceed the published model limits")
            // Opting in to an additional supplier must not increase a pre-existing default grant.
            body.requestedMaxOutputTokens ?: minOf(limit, model.defaultOutput ?: limit)
        } else null
        val ordered = accounts.order(client, name, target.api.profile, candidates, deadline, access.pool?.source?.businessId())
            .flatMap { ranking.order(it, access.pool?.source?.routing(), client.teamId(), name, target.api.path, !body.nonStreaming) }
        return concurrency.withRequest(access.concurrency, name, deadline) { slots ->
            fun dispatch(maxOutputTokens: Long?): Mono<Void> {
                val plan = Delegation(exchange, chain, target, attempts, deadline, body, model, access, slots,
                    maxOutputTokens ?: mixedLimit, prompts, input)
                return ordered.flatMap(plan::start)
            }
            if (body.geminiAction == GeminiAction.COUNT) dispatch(null)
            else wallet.chat(client.teamId(), name, target.api.profile, candidates, attempts,
                mixedLimit ?: body.requestedMaxOutputTokens ?: model.defaultOutput, inputBytes, body.webSearch,
                model.catalogRevision.takeIf { crossModel }, ::dispatch)
        }
    }

    // Deadline and provider headers can arrive on separate event loops. The winner releases or logs this same reference.
    private inner class FailedInput(private val original: AttemptRef) {
        private val bytes = AtomicReference<ByteArray?>()
        // EMPTY_BODY marks a recorded or abandoned request. A retry may rearm only after accepted headers cleared the slot.
        fun begin(value: ByteArray) { bytes.compareAndSet(null, value) }
        fun accepted() {
            val value = bytes.get()
            if (value !== EMPTY_BODY) bytes.compareAndSet(value, null)
        }
        fun clientLeft() { bytes.set(EMPTY_BODY) }
        fun failed() {
            val value = bytes.getAndSet(EMPTY_BODY) ?: return
            if (value !== EMPTY_BODY) InferenceLog.request(original, value, indexBodyText)
        }
    }

    /** The HTTP cancellation and the asynchronous quota reply may arrive on different threads. */
    private class Replacement {
        private val closed = EndpointSlots(-1)
        private val selected = AtomicReference<EndpointSlots?>()

        fun reserve(value: EndpointSlots): Boolean {
            if (selected.compareAndSet(null, value)) return true
            value.discard()
            return false
        }

        fun take(): EndpointSlots? = selected.getAndSet(closed)?.takeUnless { it === closed }
        fun close() { take()?.discard() }
    }

    private inner class Delegation(
        val exchange: ServerWebExchange, val chain: GatewayFilterChain, val target: Target, val attempts: GatewayAttempts,
        val deadline: Long, val body: ChatRequestBody, val model: PublicModel,
        val access: ModelAccess, val customerRequest: CustomerRequestSlots?, val maxOutputTokens: Long?,
        val prompts: Map<String, SelectedSystemPrompt>, val input: FailedInput?,
    ) {
        // chat_requesting is recorded once, before the first candidate. Retried attempts reference the same input.
        val inferenceInput = attempts.current.attemptId().takeIf { capture && !errorsOnly && InferenceLog.enabled && body.bytes.size >= 1024 }

        fun start(order: CandidateOrder): Mono<Void> =
            concurrency.select(access.concurrency, order.endpoints, 0, deadline, channels)
                .flatMap { selected -> dispatch(order, selected, first = true) }

        private fun dispatch(order: CandidateOrder, selected: EndpointSlots, first: Boolean): Mono<Void> {
            if (System.currentTimeMillis() >= deadline) {
                return selected.release().then(Mono.error(ResponseStatusException(HttpStatus.GATEWAY_TIMEOUT)))
            }
            val endpoint = order.endpoints[selected.index]
            val rewrite = if (body.geminiAction == GeminiAction.COUNT || attempts.diagnosticRequestId != null) null
                else model.rewrite(endpoint, target.api)
            // A malformed client field must release the selected slots before any execution or dispatch begins.
            val forwarded = if (rewrite == null) null else try {
                HttpHeaders().also {
                    it.set(REWRITE_REVISION_HEADER, model.catalogRevision.toString())
                    rewrite.headers?.delegateRequest(exchange.request.headers, it)
                }
            } catch (_: IllegalArgumentException) {
                return selected.release().then(Mono.error(ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid request header for forwarding")))
            }
            if (customerRequest?.enterExecution() == false) return selected.release()
            val attempt = if (first) attempts.current else attempts.next()
            val cancelUpstream = BillingMode.current == BillingMode.OFF
            val limited = selected.response(!body.nonStreaming && !cancelUpstream, deadline, customerRequest)
            val statuses = model.failoverStatuses(endpoint)
            val mayRetry = selected.index < order.endpoints.lastIndex && access.client.retryEnabled() &&
                (body.nonStreaming || statuses.isNotEmpty())
            val canLearn = order.endpoints.size > 1 && endpoint != order.preferred && access.client.affinityEnabled()
            val learn = body.nonStreaming && canLearn
            val learnStream = !body.nonStreaming && canLearn && BillingMode.current != BillingMode.FULL
            val localComplete = if (learnStream && embedded != null) java.util.concurrent.atomic.AtomicBoolean() else null
            attempts.streamAffinity = if (!body.nonStreaming && canLearn) org.zooway.gateway.observability.StreamAffinity(
                target.api.profile, access.client.revision(), access.pool?.source?.businessId().orEmpty()) else null
            val verifyFirstDispatch = first && maxOutputTokens != null
            val permit = checkNotNull(selected.channel)
            val progress = if (embedded == null && !body.nonStreaming) attempts else null
            val candidate = when {
                learn -> CandidateResponse(exchange.response, rewrite = rewrite?.headers) { reply ->
                    if (reply.statusCode?.is2xxSuccessful == true && reply.headers.getFirst(ATTEMPT_RESULT_HEADER) == "complete")
                        accounts.remember(access.client, model.name, target.api.profile, endpoint, attempt, access.pool?.source?.businessId())
                }
                body.nonStreaming -> CandidateResponse(exchange.response, rewrite = rewrite?.headers)
                else -> {
                    attempts.streamBodyWritten = false
                    CandidateResponse(exchange.response, progress, limited?.streaming == true, sseGroupDiagnostics, rewrite?.headers) {
                        attempts.streamBodyWritten = true
                    }
                }
            }
            if (input != null) {
                if (!first) input.begin(body.bytes)
                val accepted = Runnable {
                    input.accepted()
                    // A non-stream 200/SSE mismatch can still require these bytes to retry the POST.
                    if (!mayRetry || !body.nonStreaming) body.bytes = EMPTY_BODY
                }
                exchange.attributes[PROVIDER_ACCEPTED_HEADER] = accepted
                candidate.beforeCommit {
                    if (candidate.headers.getFirst(PROVIDER_ACCEPTED_HEADER) == "true") accepted.run()
                    else if (candidate.statusCode?.isError == true) input.failed()
                    Mono.empty()
                }
            }
            candidate.beforeCommit {
                if (progress != null) progress.observeChannels(exchange.getAttribute(ServerWebExchangeUtils.CLIENT_RESPONSE_CONN_ATTR), exchange.response)
                channels.observe(permit, candidate.headers)
            }
            if (verifyFirstDispatch) observeDispatch(candidate)
            val replacement = if (mayRetry) Replacement() else null
            if (replacement != null) candidate.retryBeforeCommit(body.nonStreaming, statuses) {
                // A is finished. Its endpoint and provider slots can be reused while the request still owns its customer limits.
                (limited?.finished ?: Mono.empty()).then(
                    concurrency.select(access.concurrency, order.endpoints, selected.index + 1, deadline, channels)
                ).map(replacement::reserve).defaultIfEmpty(false).onErrorResume(ResponseStatusException::class.java) { error ->
                    if (error.statusCode.is5xxServerError) Mono.just(false) else Mono.error(error)
                }
            }
            val response = limited?.response(candidate, progress) ?: candidate
            val mq = BillingMqNode.active
            // Cancellation can close the local lease during admission. Both hops must keep the original key.
            val billingKey = if (mq!=null && BillingMode.current==BillingMode.FULL) attempts.billingKey() else null
            val send = Mono.defer {
                if (billingKey != null) mq?.requireReady()
                if (first && !attempts.beginDispatch()) Mono.empty()
                else sendAttempt(this, attempt, endpoint, response, mayRetry, statuses, learn, permit, learnStream, billingKey, forwarded)
            }
            // A detached limited stream still owns its private read until that read is cancelled.
            val transfer = progress?.trackPrivateResponse(send) ?: send
            val execution = limited?.execute(transfer, cancelUpstream) ?: transfer
            val delivered = if (localComplete == null && (embedded == null || input == null)) execution.inAttempt(attempt)
            else execution.contextWrite {
                val callback = exchange.getAttribute<Runnable>(PROVIDER_ACCEPTED_HEADER)
                var context = it.withAttempt(attempt)
                if (localComplete != null) context = context.put(STREAM_RESULT_HEADER, Runnable { localComplete.set(true) })
                if (callback != null && embedded != null) context.put(PROVIDER_ACCEPTED_HEADER, callback) else context
            }
            val sent = if (learnStream) delivered.then(Mono.defer<Void> {
                if (attempts.streamBodyWritten != true || candidate.statusCode?.is2xxSuccessful != true) Mono.empty()
                else confirmStream(endpoint, attempt, localComplete?.get())
            }) else delivered
            if (replacement == null) return sent
            return sent.then(Mono.defer {
                val next = replacement.take() ?: return@defer Mono.empty()
                exchange.attributes.remove(ServerWebExchangeUtils.CLIENT_RESPONSE_CONN_ATTR)
                exchange.attributes.remove(ServerWebExchangeUtils.CLIENT_RESPONSE_HEADER_NAMES)
                ServerWebExchangeUtils.reset(exchange)
                dispatch(order, next, first = false)
            }).doOnCancel(replacement::close).doFinally { replacement.close() }
        }

        private fun confirmStream(endpoint: String, ref: AttemptRef, local: Boolean?): Mono<Void> {
            val confirmed = if (local != null) Mono.just(local) else {
                exchange.getAttribute<reactor.netty.http.client.HttpClientResponse>(ServerWebExchangeUtils.CLIENT_RESPONSE_ATTR)
                    ?.trailerHeaders()?.map { it.get(STREAM_RESULT_HEADER) == "complete" } ?: return Mono.empty()
            }
            return confirmed.filter { it }.doOnNext {
                accounts.remember(access.client, model.name, target.api.profile, endpoint, ref, access.pool?.source?.businessId())
            }.onErrorComplete().then()
        }

        private fun observeDispatch(candidate: CandidateResponse) {
            candidate.beforeCommit {
                if (candidate.headers.getFirst(ATTEMPT_RESULT_HEADER) == NOT_DISPATCHED) attempts.confirmNotDispatched()
                Mono.empty()
            }
        }
    }

    private fun sendAttempt(
        requestPlan: Delegation, attempt: AttemptRef, endpoint: String, response: ServerHttpResponse,
        mayRetry: Boolean, statuses: Set<Int>, learn: Boolean, permit: ChannelPermit, learnStream: Boolean, billingKey: String?,
        forwarded: HttpHeaders?,
    ): Mono<Void> = with(requestPlan) {
        log.debug("gateway_route_selected publicModel={} endpointId={}", model.name, endpoint)
        lifecycle.routeSelected(model.name, endpoint, attempt, target.api.path, attempts, access.pool?.source)
        val diagnostic = exchange.getAttribute<DiagnosticDispatch>(DiagnosticDispatch.attribute)
        if (diagnostic != null) {
            if (diagnostic.trial != null && diagnostic.trial.target.channel != permit.target) {
                attempts.confirmNotDispatched()
                return Mono.error(ResponseStatusException(HttpStatus.CONFLICT))
            }
            val call = diagnostic.call.copy(endpointId = endpoint, maxOutputTokens = maxOutputTokens,
                systemPromptVersions = prompts[endpoint]?.versions, trial = diagnostic.call.trial?.copy(partitionKey = billingKey))
            val language = UiLanguage.from(exchange.request.headers.getFirst(HttpHeaders.ACCEPT_LANGUAGE))
            return diagnostics.execute(call, attempt, minOf(deadline, diagnostic.deadline, permit.deadline), language).flatMap { result ->
                if (result.path("notDispatched").asBoolean(false)) {
                    attempts.confirmNotDispatched()
                    if (call.probeField == null || !result.path("verdict").isObject) {
                        return@flatMap Mono.error<Void>(ResponseStatusException(org.springframework.http.HttpStatusCode.valueOf(result.path("httpStatus").asInt())))
                    }
                }
                result.put("parentRequestId", diagnostic.parentRequestId)
                response.statusCode = org.springframework.http.HttpStatusCode.valueOf(result.path("httpStatus").asInt())
                response.headers.contentType = MediaType.APPLICATION_JSON
                response.writeWith(Mono.fromSupplier { response.bufferFactory().wrap(mapper.writeValueAsBytes(result)) })
            }
        }
        val request = target.request(exchange.request, if (embedded == null) protocolToken else null)
        val outbound = request.headers { headers ->
            if (forwarded != null) headers.putAll(forwarded)
            headers.set("X-Request-Id", attempt.requestId())
            headers.set("X-Attempt-Id", attempt.attemptId())
            headers.set(BillingMode.HEADER, BillingMode.current.wire)
            billingKey?.let { headers.set(BillingMqMessage.KEY_HEADER,it) }
            if (input != null) headers.set(PROVIDER_ACCEPTED_HEADER, "report")
            headers.set("X-Request-Deadline-Ms", minOf(deadline, permit.deadline).toString())
            permit.probe?.let { headers.set(org.zooway.common.routing.ChannelRouting.PROBE, it.toString()) }
            headers.set("X-Gateway-Public-Model", model.headerValue)
            headers.set(ENDPOINT_ID_HEADER, UriUtils.encode(endpoint, Charsets.UTF_8))
            if (target.api.profile in model.mixedRoutes) headers.set(MIXED_CATALOG_REVISION_HEADER, model.catalogRevision.toString())
            inferenceInput?.let { headers.set(INFERENCE_INPUT_ATTEMPT_HEADER, it) }
            prompts[endpoint]?.let { headers.set(SYSTEM_PROMPT_VERSIONS_HEADER, it.versions) }
            if (access.client.allowProtocolConversion() && body.geminiAction != GeminiAction.COUNT) headers.set(ALLOW_CONVERSION_HEADER, "true")
            body.geminiAction?.let { headers.set(GeminiAction.HEADER, it.wire) }
            maxOutputTokens?.let { headers.set(PREPAID_MAX_OUTPUT_HEADER, it.toString()) }
            if (mayRetry) {
                if (body.nonStreaming) headers.add(FAILOVER_HEADER, UNEXPECTED_EVENT_STREAM)
                statuses.forEach { headers.add(FAILOVER_HEADER, it.toString()) }
            }
            if (learn || permit.probe != null) headers.set(ATTEMPT_RESULT_HEADER, "report")
            if (learnStream) headers.set(STREAM_RESULT_HEADER, "report")
            headers.contentLength = body.bytes.size.toLong()
        }.build()
        val replayable = object : ServerHttpRequestDecorator(outbound) {
            override fun getBody(): Flux<DataBuffer> =
                Flux.defer { Flux.just(DefaultDataBufferFactory.sharedInstance.wrap(requestPlan.body.bytes)) }
        }
        chain.filter(exchange.mutate().request(replayable).response(response).build())
    }
}

private val EMPTY_BODY = byteArrayOf()
