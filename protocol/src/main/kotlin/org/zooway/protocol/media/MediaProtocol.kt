package org.zooway.protocol.media

import org.zooway.common.billing.BillingMode
import org.zooway.common.media.MediaPrepaidLimits
import org.zooway.common.billing.mq.BillingMqNode
import org.zooway.common.config.DelegationSettings
import org.zooway.common.delegation.MEDIA_BATCH_RECEIPT
import org.zooway.common.delegation.MediaDelegation
import org.zooway.common.delegation.MediaReply
import org.zooway.common.delegation.mediaErrorReply
import org.zooway.common.lifecycle.InFlightCalls
import org.zooway.common.media.AcceptedMediaTask
import org.zooway.common.media.MediaApi
import org.zooway.common.media.MediaSubmission
import org.zooway.common.media.finalMediaStatuses
import org.zooway.common.media.validMediaId
import org.zooway.common.observability.AttemptRef
import org.zooway.common.observability.RuntimeEvent
import org.zooway.common.observability.reporting.BillingShards
import org.zooway.common.observability.reporting.BillingSpoolFull
import org.zooway.common.tasks.BatchResource
import org.zooway.common.tasks.ProviderTaskTrace
import org.zooway.common.tasks.TaskSubmission
import org.zooway.protocol.billing.checkTarget
import org.zooway.protocol.catalog.NativeEndpointLookup
import org.zooway.protocol.catalog.UpstreamEndpoint
import org.zooway.protocol.events.ProtocolEvents
import org.zooway.protocol.lifecycle.untilAttemptDeadline
import org.zooway.protocol.transport.ProviderHttpClients
import java.net.URI
import java.time.Instant
import java.util.UUID
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import org.springframework.http.HttpMethod
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.stereotype.Component
import org.springframework.web.reactive.function.client.WebClient
import org.springframework.web.reactive.function.client.WebClientRequestException
import org.springframework.web.server.ResponseStatusException
import org.springframework.web.util.UriComponentsBuilder
import reactor.core.publisher.Mono
import tools.jackson.databind.ObjectMapper
import tools.jackson.databind.node.ObjectNode

@Component
class MediaProtocol internal constructor(private val registry: NativeEndpointLookup, private val httpClients: ProviderHttpClients,
                                         private val shutdown: InFlightCalls, private val mapper: ObjectMapper,
                                         delegation: DelegationSettings, handlers: List<MediaApiHandler>) : MediaDelegation {

    private val handlersByApi = indexMediaHandlers(handlers)
    internal fun handler(api: MediaApi): MediaApiHandler = handlersByApi.getValue(api)
    internal val json = MediaResponseReader(mapper, delegation.maxMediaJsonBytes)

    override fun lookup(task: TaskSubmission, deadline: Long, admitted: Boolean): Mono<AcceptedMediaTask> = Mono.deferContextual { context ->
        val api = MediaApi.taskApi(task.api())
        if (task.dispatchedAt() == null || task.attempt() != context.getOrDefault<AttemptRef>(AttemptRef::class.java, null))
            throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid submission lookup")
        val endpoint = registry.native(task.endpointId(), api.id, existing = true)
            ?: throw ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Media endpoint unavailable")
        val expires = minOf(deadline, System.currentTimeMillis() + 300_000)
        if (expires <= System.currentTimeMillis()) throw ResponseStatusException(HttpStatus.GATEWAY_TIMEOUT)
        val search = findListedMediaTask(task, handler(api), endpoint) { uri ->
            request(endpoint, HttpMethod.GET, uri).retrieve().bodyToMono(ObjectNode::class.java)
                .switchIfEmpty(Mono.error { ResponseStatusException(HttpStatus.BAD_GATEWAY, "Empty provider task list response") })
        }.onErrorMap(IllegalArgumentException::class.java) { ResponseStatusException(HttpStatus.BAD_GATEWAY, "Invalid provider task list", it) }
        shutdown.track(incomingRequest = !admitted) { it.interruptible(search) }.untilAttemptDeadline(expires)
    }

    private fun request(endpoint: UpstreamEndpoint, method: HttpMethod, uri: URI, asyncHeader: Pair<String, String>? = null): WebClient.RequestBodySpec {
        val key = endpoint.staticKey()
            ?: throw ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Media provider credentials unavailable")
        return httpClients.clientFor(endpoint.proxy).method(method).uri(uri).httpRequest { wire ->
            wire.headers.clear()
            wire.cookies.clear()
            wire.headers.setBearerAuth(key)
            wire.headers.accept = listOf(MediaType.APPLICATION_JSON)
            if (method == HttpMethod.POST) wire.headers.contentType = MediaType.APPLICATION_JSON
            if (asyncHeader != null) wire.headers.set(asyncHeader.first, asyncHeader.second)
            endpoint.upstreamHeaders.writeTo(wire.headers)
        }
    }

    override fun exchange(endpointId: String, api: MediaApi, model: String, owner: String, deadline: Long,
                 payload: ObjectNode?, task: String?, gatewayStartedAt: Instant?, submission: MediaSubmission?,
                 delete: Boolean, asyncOption: String?, onCreateTrace: ((ProviderTaskTrace) -> Mono<Void>)?,
                 prepaidLimits: MediaPrepaidLimits?): Mono<MediaReply> =
        execute(endpointId, api, model, owner, deadline, payload, task, admitted = false, gatewayStartedAt = gatewayStartedAt,
            submission = submission, delete = delete, asyncOption = asyncOption, onCreateTrace = onCreateTrace, prepaidLimits = prepaidLimits)

    private data class Prepared(val team: String?, val endpoint: UpstreamEndpoint, val request: WebClient.RequestBodySpec)

    private fun prepare(endpointId: String, handler: MediaApiHandler, model: String, owner: String, deadline: Long, payload: ObjectNode?,
                        task: String?, delete: Boolean, asyncOption: String?, limits: MediaPrepaidLimits?): Prepared {
        if (deadline <= System.currentTimeMillis()) throw ResponseStatusException(HttpStatus.GATEWAY_TIMEOUT)
        if (model.isBlank() || model.length > 256 || model.any(Char::isISOControl)) throw ResponseStatusException(HttpStatus.BAD_REQUEST)
        val teamId = if (owner == "local") null else try { UUID.fromString(owner).toString() } catch (_: IllegalArgumentException) {
            throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid media task owner")
        }
        val api = handler.api
        val tasks = handler.tasks
        val endpoint = registry.native(endpointId, api.id, existing = task != null)
            ?: throw ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Media endpoint unavailable")
        if (delete && (tasks?.canDelete != true || task == null)) throw ResponseStatusException(HttpStatus.BAD_REQUEST)
        if (task == null) {
            if (!api.async && asyncOption.equals("enable", true)) {
                throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Use the asynchronous media endpoint")
            }
            if (payload == null || !payload.path("model").let { it.isString && it.stringValue() == model }) {
                throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Unexpected media model")
            }
            if (limits != null) {
                limits.checkTarget(endpoint.providerId, endpoint.model, endpoint.outboundModel)
                handler.preparePrepaid(payload, endpoint.model, limits)
            }
            handler.validate(payload, endpoint.model)
            payload.put("model", endpoint.outboundModel)
        } else if (!api.async || !validMediaId(task) || payload != null) throw ResponseStatusException(HttpStatus.BAD_REQUEST)
        val path = if (task == null) handler.createPath else "${requireNotNull(tasks).path}/$task"
        val uri = UriComponentsBuilder.fromUri(endpoint.baseUrl).path(path).build(true).toUri()
        val method = if (delete) HttpMethod.DELETE else if (task == null) HttpMethod.POST else HttpMethod.GET
        return Prepared(teamId, endpoint, request(endpoint, method, uri, if (task == null) tasks?.createHeader else null))
    }

    internal fun execute(endpointId: String, api: MediaApi, model: String, owner: String, deadline: Long,
                         payload: ObjectNode?, task: String?, admitted: Boolean, gatewayStartedAt: Instant? = null,
                         submission: MediaSubmission? = null, delete: Boolean = false, asyncOption: String? = null,
                         onCreateTrace: ((ProviderTaskTrace) -> Mono<Void>)? = null, prepaidLimits: MediaPrepaidLimits? = null): Mono<MediaReply> = Mono.deferContextual { context ->
        val started = Instant.now()
        val expires = minOf(deadline, started.toEpochMilli() + 300_000)
        val handler = handler(api)
        val (teamId, endpoint, request) = try {
            prepare(endpointId, handler, model, owner, expires, payload, task, delete, asyncOption, prepaidLimits)
        } catch (failure: ResponseStatusException) {
            if (task != null) throw failure
            return@deferContextual Mono.just(mediaErrorReply(mapper, api, failure).also { it.notDispatched = true })
        }
        val fields = handler.taskFields
        val poll = if (task != null && !delete) fields else null
        val inputVideo = handler.inputVideo(payload, submission)
        val webSearch = handler.webSearch(payload, submission)
        val ref = context.getOrEmpty<AttemptRef>(AttemptRef::class.java).orElse(null)
        val accounting = context.getOrEmpty<BillingMode>(BillingMode::class.java).orElse(BillingMode.current)
        val outbound = if (payload == null) request else request.bodyValue(mapper.writeValueAsBytes(payload))
        val mayTrace = ref != null && task == null && handler.tasks?.let { it.tracesRequestIds && it.supports(endpoint) } == true
        val local = BillingMqNode.active == null
        // Even a synchronous route may return a native task ID used for recovery when accounting is off.
        val resultSlot = try {
            if (local) BillingShards.reserve(1) else null
        } catch (full: BillingSpoolFull) {
            return@deferContextual Mono.just(mediaErrorReply(mapper, api, full).also { it.notDispatched = true })
        }
        val traceSlot = try {
            if (local && mayTrace) BillingShards.reserve(1)?.let { java.util.concurrent.atomic.AtomicReference(it) } else null
        } catch (full: BillingSpoolFull) {
            resultSlot?.close()
            return@deferContextual Mono.just(mediaErrorReply(mapper, api, full).also { it.notDispatched = true })
        }
        val once = AtomicBoolean()
        var receivedStatus: Int? = null
        var providerRequestId: String? = null
        var createTrace: ProviderTaskTrace? = null
        fun remember(id: String?): Mono<Void> {
            if (!mayTrace || createTrace != null || id == null || !validMediaId(id) || receivedStatus !in 200..299)
                return Mono.empty()
            val trace = ProviderTaskTrace(endpoint.providerId, endpoint.outboundModel, id, started)
            if (!trace.usable()) return Mono.empty()
            // Cancellation releases an unused trace slot; a trace already claimed here still gets written.
            val slot = if (traceSlot == null) null else traceSlot.getAndSet(null) ?: return Mono.empty()
            createTrace = trace
            try {
                ProtocolEvents.billing(RuntimeEvent("protocol", "media_create_trace", Instant.now(), ref.requestId(), ref.attemptId()).apply {
                    put("teamId", teamId)
                    put("endpointId", endpoint.id)
                    put("publicModel", model)
                    put("api", api.id)
                    put("providerTrace", trace)
                }, accounting, reservation = slot)
            } finally {
                slot?.close()
            }
            return onCreateTrace?.invoke(trace) ?: Mono.empty()
        }
        fun resultEvent(result: ObjectNode?, reason: String, resultCount: Int?): RuntimeEvent {
            val returnedTask = result?.let(fields::taskId)
            val status = fields.status(result, missing = receivedStatus == 404 && poll != null)
            val receiptRequestId = result?.get("request_id")?.takeIf { it.isString }?.stringValue()?.takeIf(::validMediaId) ?: providerRequestId
            val event = RuntimeEvent("protocol", "media_upstream_result", Instant.now(), ref?.requestId(), ref?.attemptId()).apply {
                put("startedAt", started.toString())
                if (task == null && gatewayStartedAt != null) put("gatewayStartedAt", gatewayStartedAt.toString())
                put("teamId", teamId)
                put("api", api.id)
                put("operation", if (delete) "delete" else if (task == null) "create" else "query")
                if (context.hasKey(MEDIA_BATCH_RECEIPT)) put("mediaBatchItem",true)
                put("providerId", endpoint.providerId)
                put("endpointId", endpoint.id)
                put("publicModel", model)
                put("outboundModel", endpoint.outboundModel)
                put("providerModel", endpoint.model)
                handler.recordFacts(this, result, inputVideo, webSearch)
                put("providerRequestId", receiptRequestId)
                put("nativeTaskId", task ?: returnedTask)
                put("taskStatus", status)
                put("httpStatus", receivedStatus)
                put("reason", reason)
                put("resultCount", resultCount)
                put("usageFinal", result != null && (!api.async || status in finalMediaStatuses))
                put("usage", handler.usage(payload, result, inputVideo))
            }
            return event
        }
        fun evidence(result: ObjectNode?, reason: String, resultCount: Int? = null): ObjectNode? {
            if (!once.compareAndSet(false, true)) return null
            try {
                val event = resultEvent(result, reason, resultCount)
                ProtocolEvents.billing(event, accounting, reservation = resultSlot)
                ProtocolEvents.trace(event)
                return mapper.valueToTree(event)
            } finally {
                resultSlot?.close()
                traceSlot?.getAndSet(null)?.close()
            }
        }
        val call = outbound.exchangeToMono { response ->
            receivedStatus = response.statusCode().value()
            val headers = response.headers().asHttpHeaders()
            providerRequestId = headers.getFirst("x-request-id")?.takeIf(::validMediaId) ?: headers.getFirst("x-tt-logid")?.takeIf(::validMediaId)
            remember(providerRequestId).then(json.reply(response, poll,
                asyncCreate = api.async && task == null, credential = endpoint.staticKey()))
        }.flatMap { reply ->
            val bodyId = reply.json?.get("request_id")?.takeIf { it.isString }?.stringValue() ?: reply.providerRequestId
            // A valid creation receipt already carries the task ID. Keep a body-only trace if that receipt is missing.
            if (api.async && task == null && reply.json?.let(fields::taskId) == null) remember(bodyId).thenReturn(reply)
            else Mono.just(reply)
        }.map { reply ->
            reply.providerRequestId?.takeIf(::validMediaId)?.let { providerRequestId = it }
            val result = reply.json
            val resultCount = result?.let { handler.resultCount(it) }
            val nativeTask = if (api.async && !delete && result != null) fields.verifiedTaskId(result, task) else null
            if (result != null && !delete) {
                if (!handler.hasExpectedCount(payload, endpoint.model, result, resultCount)) {
                    val receipt = evidence(result, "invalid_output", resultCount)
                    return@map mediaErrorReply(mapper, api, ResponseStatusException(HttpStatus.BAD_GATEWAY, "Invalid generated image result"))
                        .also { it.evidence = receipt }
                }
                if (!api.async && resultCount == null) throw ResponseStatusException(HttpStatus.BAD_GATEWAY, "Missing generated images")
            }
            val receipt = evidence(result, if (result == null) "upstream_error" else "response", resultCount)
            val pollError = poll?.pollError(receipt)
            if (pollError != null) {
                return@map mediaErrorReply(mapper, api, ResponseStatusException(HttpStatus.BAD_GATEWAY, pollError))
                    .also { it.evidence = receipt }
            }
            reply.evidence = receipt
            reply.maskProviderError = endpoint.hideProviderInErrors
            if (result != null && result.has("model")) result.put("model", model)
            if (nativeTask != null && result != null) {
                fields.replaceId(result, BatchResource.publicId(owner, "media", endpoint.id, nativeTask))
                if (task == null) reply.acceptedTask = AcceptedMediaTask(nativeTask, started, inputVideo, webSearch)
            }
            if (reply.acceptedTask == null) reply.createTrace = createTrace
            reply
        }
        shutdown.track(incomingRequest = !admitted) { it.interruptible(call) }.untilAttemptDeadline(expires)
            .onErrorMap(TimeoutException::class.java) { ResponseStatusException(HttpStatus.GATEWAY_TIMEOUT, "Media request timed out") }
            .onErrorMap(WebClientRequestException::class.java) { ResponseStatusException(HttpStatus.BAD_GATEWAY, "Media endpoint unavailable") }
            .doOnError { evidence(null, "incomplete") }.doOnCancel { evidence(null, "cancelled") }
            .onErrorResume(Exception::class.java) { error ->
                val trace = createTrace ?: return@onErrorResume Mono.error(error)
                Mono.just(mediaErrorReply(mapper, api, error).also { it.createTrace = trace })
            }
    }
}
