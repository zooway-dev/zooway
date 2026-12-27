package org.zooway.gateway.observability

import org.zooway.common.access.AccessSnapshot
import org.zooway.common.access.BusinessPool
import org.zooway.common.billing.BillingMode
import org.zooway.common.catalog.ChatApi
import org.zooway.common.delegation.ATTEMPT_RESULT_HEADER
import org.zooway.common.delegation.ChatDelegation
import org.zooway.common.delegation.ENDPOINT_ID_HEADER
import org.zooway.common.delegation.FAILOVER_HEADER
import org.zooway.common.delegation.REALTIME_API
import org.zooway.common.access.TrialAuthorization
import org.zooway.common.id.UuidV7
import org.zooway.common.lifecycle.InFlightCalls
import org.zooway.common.metrics.NodeMetrics
import org.zooway.common.lifecycle.Readiness
import org.zooway.common.observability.AttemptRef
import org.zooway.common.observability.GatewayRequestId
import org.zooway.common.observability.RuntimeEvent
import org.zooway.common.observability.reporting.BillingReservation
import org.zooway.common.observability.reporting.BillingSpoolFull
import org.zooway.common.observability.reporting.BillingShards
import org.zooway.common.observability.reporting.capture.TraceCapture
import org.zooway.common.observability.context.withAttempt
import org.zooway.common.tasks.TaskSubmission
import org.zooway.gateway.api.paths.ChatEndpoints
import org.zooway.gateway.api.paths.DiagnosticEndpoints
import org.zooway.gateway.api.paths.MediaEndpoints
import org.zooway.gateway.api.paths.ModelEndpoints
import org.zooway.gateway.api.paths.TraceEndpoints
import org.zooway.gateway.routing.PrivateResponseGroupObserver
import java.math.BigDecimal
import org.zooway.common.billing.mq.BillingMqNode
import java.time.Instant
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference
import org.slf4j.LoggerFactory
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpMethod
import org.springframework.http.MediaType
import org.springframework.http.server.reactive.HttpHandler
import org.springframework.http.server.reactive.HttpHandlerDecoratorFactory
import org.springframework.http.server.reactive.ServerHttpResponse
import org.springframework.http.server.reactive.ServerHttpResponseDecorator
import org.reactivestreams.Publisher
import reactor.core.publisher.Flux
import org.springframework.stereotype.Component
import reactor.core.publisher.Mono
import reactor.core.publisher.SignalType
import tools.jackson.databind.ObjectMapper
import tools.jackson.databind.SerializationFeature

internal class MediaDelivery(val endpointId: String, val publicModel: String, val teamId: String?) {
    @Volatile var resultWritten = false
}

internal data class StreamAffinity(val api: String, val keyRevision: Long, val businessId: String)

internal data class GatewayLeaseSpend(val leaseId: UUID, val amount: BigDecimal, val usedAt: Instant, val holder: String)

internal class GatewayAttempts(val startedAt: Instant, initial: AttemptRef = AttemptRef(GatewayRequestId.create(startedAt), UuidV7.create().toString()),
                              val api: String = "unmatched", val expectsLocalOutcome: Boolean = false) : PrivateResponseGroupObserver {
    // A cancelled HTTP call can finish while a detached wallet or routing callback is about to start.
    // Sealing this slot stops that callback from acquiring capacity after the terminal observer has gone.
    private val outcome = if (expectsLocalOutcome) AtomicReference<Any?>() else null
    private object OutcomeClosed
    fun reserveOutcome() {
        val state = outcome ?: return
        val existing = state.get()
        if (existing is BillingReservation) return
        if (existing === OutcomeClosed) throw BillingSpoolFull()
        val permit = BillingShards.reserve(1) ?: throw BillingSpoolFull()
        val previous = state.compareAndExchange(null, permit) ?: return
        permit.close()
        if (previous === OutcomeClosed) throw BillingSpoolFull()
    }
    fun finishOutcome() = outcome?.getAndSet(OutcomeClosed) as? BillingReservation

    private enum class Dispatch { READY, STARTED, CLOSED }
    // Cancellation can seal a preauthorization while a quota/HTTP response is resuming on another thread.
    // A successful READY -> CLOSED prevents a later subscription from sending the first attempt.
    private val dispatch = AtomicReference(Dispatch.READY)
    // An upstream admission callback can race the client's cancellation. Closing this slot decides
    // whether this request reports the spend or the local block restores it before returning its balance.
    private object LeaseClosed
    private val lease = AtomicReference<Any?>()

    fun billingKey() = (lease.get() as? GatewayLeaseSpend)?.leaseId?.toString() ?: current.requestId()
    fun attachLease(spend: GatewayLeaseSpend) = lease.compareAndSet(null, spend)
    fun finishLease(): GatewayLeaseSpend? = lease.getAndSet(LeaseClosed) as? GatewayLeaseSpend

    fun beginDispatch() = dispatch.compareAndSet(Dispatch.READY, Dispatch.STARTED)
    fun confirmNotDispatched() { dispatch.compareAndSet(Dispatch.STARTED, Dispatch.CLOSED) }
    fun sealDispatch() = dispatch.compareAndExchange(Dispatch.READY, Dispatch.CLOSED) == Dispatch.STARTED

    @Volatile var client: AccessSnapshot.Client? = null
    @Volatile var diagnosticRequestId: String? = null
    @Volatile var siteTrial: TrialAuthorization? = null
    @Volatile var publicModel: String? = null
    var meteringOutcome: Map<String,Any?>? = null
    @Volatile var endpointId: String? = null
    @Volatile var businessId: String? = null
    @Volatile var mediaDelivery: MediaDelivery? = null
    @Volatile var streamAffinity: StreamAffinity? = null
    @Volatile var streamBodyWritten: Boolean? = null
    @Volatile var upstreamGroupCount = 0L
    @Volatile private var privateEnd: AtomicReference<SignalType>? = null
    val upstreamGroupsCompleted get() = privateEnd?.get() == SignalType.ON_COMPLETE
    val upstreamGroupsErrored get() = privateEnd?.get() == SignalType.ON_ERROR
    val upstreamGroupsCancelled get() = privateEnd?.get() == SignalType.CANCEL
    @Volatile var endOfBodyEmitted = false
    @Volatile var endOfBodySubscribed = false
    @Volatile var publicGroupsCompleted = -1L
    @Volatile var publicWriteSignal: SignalType? = null
    @Volatile var publicChannel: io.netty.channel.Channel? = null
        private set
    @Volatile var sameEventLoop: Boolean? = null
        private set
    @Volatile var deadlineReached = false

    fun observeChannels(privateConnection: reactor.netty.Connection?, response: ServerHttpResponse) {
        // Netty can deregister the socket during cancellation, before the outer handler's doFinally.
        val native = runCatching { ServerHttpResponseDecorator.getNativeResponse<Any>(response) }.getOrNull()
        val channel = (native as? reactor.netty.Connection)?.channel()
        publicChannel = channel
        sameEventLoop = if (channel == null || privateConnection == null) null else
            runCatching { channel.eventLoop() === privateConnection.channel().eventLoop() }.getOrNull()
    }

    private fun beginPrivateRead() = AtomicReference<SignalType>().also { privateEnd = it }

    // Spring cancels the private subscription before the writer. Netty can emit onComplete
    // while draining that cancellation. Mark this attempt before entering the write barrier.
    fun trackPrivateResponse(write: Mono<Void>): Mono<Void> {
        val end = beginPrivateRead()
        return write.doOnCancel { end.compareAndSet(null, SignalType.CANCEL) }
    }

    override fun <T : Any> observePrivateGroups(body: Publisher<out T>): Flux<T> {
        val end = privateEnd ?: beginPrivateRead()
        return Flux.from<T>(body).doOnEach { signal ->
            if (signal.isOnNext) upstreamGroupCount++ else end.compareAndSet(null, signal.type)
        }.doOnCancel { end.compareAndSet(null, SignalType.CANCEL) }
    }
    @Volatile var current = initial
        private set

    var attemptCount = 1
        private set
    fun next(): AttemptRef = AttemptRef(current.requestId(), UuidV7.create().toString()).also { current = it; attemptCount++ }
}

@Component
class GatewayRequestLifecycle(private val embedded: ChatDelegation?, mapper: ObjectMapper,
                              private val shutdown: InFlightCalls,
                              private val slot: org.zooway.common.slots.SlotAdmission? = null) : HttpHandlerDecoratorFactory {
    private val log = LoggerFactory.getLogger(javaClass)
    private val traceLog = LoggerFactory.getLogger("org.zooway.events.trace")
    private val usageLog = LoggerFactory.getLogger("org.zooway.events.usage")

    private val eventWriter = mapper.writer().without(SerializationFeature.INDENT_OUTPUT)

    override fun apply(next: HttpHandler): HttpHandler = HttpHandler { request, response ->
        val requestPath = request.path.pathWithinApplication()
        val path = requestPath.value()
        if (path == Readiness.PATH) return@HttpHandler next.handle(request, response)
        if (slot != null && !slot.ready() && path != "/internal/metrics" && path != "/livez") {
            response.statusCode = org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE
            return@HttpHandler response.setComplete()
        }
        val startedAt = Instant.now()
        val api = ChatEndpoints.identify(path)
        val apiName = when {
            api == ChatApi.GEMINI -> "gemini/" + ChatEndpoints.geminiAction(path)!!.wire
            api != null -> api.path
            request.method == HttpMethod.POST && (path == DiagnosticEndpoints.INVOKE || path == DiagnosticEndpoints.BASE) -> "operator-invoke"
            request.method == HttpMethod.POST && DiagnosticEndpoints.probePath.matches(requestPath) -> "operator-probe"
            request.method == HttpMethod.POST && DiagnosticEndpoints.trialPath.matches(requestPath) -> "operator-trial"
            path == ModelEndpoints.FILES || path.startsWith("${ModelEndpoints.FILES}/") -> "files"
            path == ModelEndpoints.BATCHES || path.startsWith("${ModelEndpoints.BATCHES}/") -> "batches"
            path == ModelEndpoints.MEDIA_BATCHES || path.startsWith("${ModelEndpoints.MEDIA_BATCHES}/") -> "media-batches"
            path == ModelEndpoints.REALTIME -> REALTIME_API
            else -> MediaEndpoints.identify(path) ?: ModelEndpoints.inference[path]?.id ?: "unmatched"
        }
        val tracePath = TraceEndpoints.path(requestPath)
        val traceMethod = request.method.name().takeIf { it in traceMethods }
        val startedNanos = System.nanoTime()
        val localOutcome = request.method == HttpMethod.POST && BillingMode.current == BillingMode.FULL &&
            BillingShards.localWriterActive && apiName != "gemini/countTokens" &&
            (api != null || path in MediaEndpoints.create || path in ModelEndpoints.inference)
        val attempts = GatewayAttempts(startedAt, api = apiName, expectsLocalOutcome = localOutcome)
        val attempt = attempts.current
        response.beforeCommit {
            Mono.fromRunnable {
                response.headers.set("X-Request-Id", attempt.requestId())
                if (api == ChatApi.MESSAGES) response.headers.set("request-id", attempt.requestId())
                response.headers.remove("X-Attempt-Id")
                response.headers.remove("X-Request-Deadline-Ms")
                response.headers.remove(ENDPOINT_ID_HEADER)
                response.headers.remove(FAILOVER_HEADER)
                response.headers.remove(ATTEMPT_RESULT_HEADER)
            }
        }
        // The outer HTTP handler includes framework error responses and the final response write.
        val traced = request.mutate().headers {
            it.set("X-Request-Id", attempt.requestId())
            it.set("X-Attempt-Id", attempt.attemptId())
        }.build()
        val handling = Mono.defer { next.handle(traced, response) }
        val admitted = if (api != null && request.method == HttpMethod.POST) {
            // A remote Protocol has its own drain. End the local dispatch before the Gateway flushes its receipts.
            embedded?.acceptGatewayRequest(response, handling)
                ?: shutdown.trackRequest(response, handling, checkAdmission = true)
        } else handling
        val responseMetrics = if (api != null) NodeMetrics.countSse(response, admitted) else admitted
        responseMetrics
            .doOnSubscribe {
                log.debug("gateway_request_started api={}", apiName)
                trace("gateway_request_started", startedAt, attempt, apiName) {
                    if (traceMethod != null) put("httpMethod", traceMethod)
                    if (tracePath != null) put("requestPath", tracePath)
                }
            }
            .doFinally { signal ->
                val status = response.statusCode
                val terminalLog = if (signal == SignalType.ON_ERROR || status?.isError == true) log.atWarn() else log.atDebug()
                terminalLog.log("gateway_request_finished api={} signal={} status={}", apiName, signal, status?.value())
                attempts.finishOutcome().use { permit -> recordOutcome(attempts, apiName, startedAt, response, signal, permit) }
                trace("gateway_request_finished", Instant.now(), attempts.current, apiName) {
                    if (traceMethod != null) put("httpMethod", traceMethod)
                    if (tracePath != null) put("requestPath", tracePath)
                    attempts.meteringOutcome?.let { putAll(it) }
                    identify(attempts.client)
                    attempts.diagnosticRequestId?.let { put("diagnosticRequestId", it) }
                    attempts.publicModel?.let { put("publicModel", it) }
                    (attempts.endpointId ?: attempts.mediaDelivery?.endpointId)?.let { put("endpointId", it) }
                    attempts.businessId?.let { put("businessId", it) }
                    put("startedAt", startedAt.toString())
                    put("durationMs", (System.nanoTime() - startedNanos) / 1_000_000)
                    put("signal", signal.toString())
                    put("httpStatus", response.statusCode?.value() ?: if (response.isCommitted) 200 else null)
                }
                reportIncompleteSse(attempts, response, signal)
            }
            .contextWrite { context ->
                context.put(GatewayAttempts::class.java, attempts).withAttempt(attempt)
            }
    }

    internal fun reportIncompleteSse(attempts: GatewayAttempts, response: ServerHttpResponse, signal: SignalType) {
        if (attempts.streamBodyWritten == null || !response.isCommitted || (response.statusCode?.value() ?: 200) != 200) return
        if (signal == SignalType.ON_COMPLETE && (attempts.publicWriteSignal == null || attempts.publicWriteSignal == SignalType.ON_COMPLETE)
            && !attempts.deadlineReached && attempts.streamBodyWritten == true) return
        if (response.headers.contentType?.isCompatibleWith(MediaType.TEXT_EVENT_STREAM) != true) return
        val channel = attempts.publicChannel
        log.warn("gateway_sse_incomplete requestId={} attemptId={} deadlineReached={} handlerSignal={} " +
            "upstreamGroupCount={} upstreamGroupsCompleted={} upstreamGroupsErrored={} upstreamGroupsCancelled={} " +
            "endOfBodyEmitted={} endOfBodySubscribed={} publicGroupsCompleted={} publicWriteSignal={} " +
            "sameEventLoop={} publicActive={} publicWritable={} publicOpen={} pendingWriteBytes={}",
            attempts.current.requestId(), attempts.current.attemptId(), attempts.deadlineReached, signal.name,
            attempts.upstreamGroupCount, attempts.upstreamGroupsCompleted, attempts.upstreamGroupsErrored, attempts.upstreamGroupsCancelled,
            attempts.endOfBodyEmitted, attempts.endOfBodySubscribed, attempts.publicGroupsCompleted,
            attempts.publicWriteSignal?.name ?: "NONE", attempts.sameEventLoop, channel?.isActive, channel?.isWritable,
            channel?.isOpen, channel?.unsafe()?.outboundBuffer()?.totalPendingWriteBytes())
    }

    private fun recordOutcome(
        attempts: GatewayAttempts, api: String, startedAt: Instant, response: ServerHttpResponse, signal: SignalType,
        permit: BillingReservation?,
    ) {
        val leased = attempts.finishLease()
        if (attempts.expectsLocalOutcome && permit == null) return
        if (api == "gemini/countTokens" || BillingMode.current == BillingMode.OFF) return
        // Realtime charges each provider response.id. The session terminal only supplies usage-mode metadata.
        if (api == REALTIME_API && BillingMode.current == BillingMode.FULL) return
        val native = attempts.mediaDelivery
        val model = native?.publicModel ?: attempts.publicModel ?: return
        val attempt = attempts.current
        val status = response.statusCode?.value() ?: if (response.isCommitted) 200 else null
        val sse = response.headers.getFirst(HttpHeaders.CONTENT_TYPE)?.substringBefore(';')
            ?.trim().equals(MediaType.TEXT_EVENT_STREAM_VALUE, ignoreCase = true)
        val delivery = when {
            api == REALTIME_API && status == 101 && response.isCommitted -> "delivered"
            !response.isCommitted || status == null || status !in 200..299 -> "undelivered"
            native != null -> if (native.resultWritten && signal == SignalType.ON_COMPLETE) "delivered" else "unknown"
            signal == SignalType.ON_COMPLETE || sse -> "delivered"
            else -> "unknown" // An interrupted JSON write may have sent only part of the document.
        }
        if (BillingMode.current == BillingMode.USAGE_ONLY) {
            attempts.meteringOutcome = mapOf(
                "attemptCount" to attempts.attemptCount, "dispatched" to attempts.sealDispatch(),
                "deliveredAttemptId" to attempt.attemptId().takeIf { delivery=="delivered" }, "delivery" to delivery,
            )
            return
        }
        val event = if (native == null) "request_outcome" else "native_delivery"
        val outcome = RuntimeEvent("gateway", event, Instant.now(), attempt.requestId(), attempt.attemptId())
        outcome.identify(attempts.client)
        if (native != null) {
            outcome["teamId"] = native.teamId
            outcome["endpointId"] = native.endpointId
        }
        outcome["api"] = api
        outcome["publicModel"] = model
        outcome["startedAt"] = (if (native == null) startedAt else Instant.ofEpochMilli(startedAt.toEpochMilli())).toString()
        leased?.let {
            outcome["prepaidLeaseId"] = it.leaseId
            outcome["prepaidLeaseAmount"] = it.amount.toPlainString()
            outcome["prepaidLeaseUsedAt"] = it.usedAt.toString()
            outcome["gatewayInstance"] = it.holder
        }
        attempts.diagnosticRequestId?.let { outcome["diagnosticRequestId"] = it }
        attempts.siteTrial?.let {
            outcome["siteTrial"] = mapOf("requestId" to attempts.diagnosticRequestId,
                "authorizedAt" to it.authorizedAt.toString(), "endpointId" to it.target.endpointId)
        }
        outcome["httpStatus"] = status
        outcome["signal"] = signal.toString()
        outcome["delivery"] = delivery
        outcome["attemptCount"] = attempts.attemptCount
        outcome["dispatched"] = attempts.sealDispatch()
        outcome["deliveredAttemptId"] = attempt.attemptId().takeIf { delivery == "delivered" }
        if (sse) attempts.streamBodyWritten?.let { outcome["streamBodyWritten"] = it }
        if (sse && attempts.streamBodyWritten == true && delivery == "delivered" && signal == SignalType.ON_COMPLETE)
            attempts.streamAffinity?.let { outcome["affinity"] = it }
        BillingShards.write(outcome, eventWriter, permit)
    }

    private val traceMethods = HttpMethod.values().mapTo(mutableSetOf()) { it.name() }

    private inline fun trace(
        event: String, timestamp: Instant, attempt: AttemptRef, api: String, details: RuntimeEvent.() -> Unit = {},
    ) {
        val fields = RuntimeEvent("gateway", event, timestamp, attempt.requestId(), attempt.attemptId())
        fields["api"] = api
        fields.details()
        NodeMetrics.observe(fields)
        val summary = event == "gateway_request_finished" && api != "unmatched" &&
            (BillingMode.current == BillingMode.USAGE_ONLY || BillingMode.current == BillingMode.FULL && TraceCapture.current != TraceCapture.FULL)
        val diagnostic = TraceCapture.current.records(fields)
        if (summary || diagnostic) {
            val mq = BillingMqNode.active
            if (mq != null) {
                if (summary) mq.observations.offer("usage", fields, eventWriter)
                if (diagnostic) mq.observations.offer("trace", fields, eventWriter)
                return
            }
            val line = eventWriter.writeValueAsString(fields)
            if (summary) usageLog.info("{}", line)
            if (diagnostic) traceLog.info("{}", line)
        }
    }

    internal fun routeSelected(model: String, endpoint: String, attempt: AttemptRef, api: String,
                               attempts: GatewayAttempts, pool: BusinessPool?) {
        attempts.endpointId = endpoint
        attempts.businessId = pool?.businessId()
        trace("gateway_route_selected", Instant.now(), attempt, api) {
            put("publicModel", model)
            put("endpointId", endpoint)
            if (pool != null) {
                put("businessPoolId", pool.id())
                pool.businessId()?.let { put("businessId", it) }
            }
            identify(attempts.client)
        }
    }

    internal fun submission(task: TaskSubmission, result: String, providerStatus: Int? = null) {
        trace("task_submission", Instant.now(), task.attempt(), task.api()) {
            put("endpointId", task.endpointId())
            put("retries", task.retries())
            put("result", result)
            put("providerStatus", providerStatus)
        }
    }

    private fun RuntimeEvent.identify(client: AccessSnapshot.Client?) {
        if (client == null) return
        put("keyId", client.keyId())
        put("userId", client.userId())
        put("teamId", client.teamId())
    }
}
