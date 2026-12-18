package org.zooway.protocol.inference

import org.zooway.common.billing.BillingMode
import org.zooway.common.media.MediaPrepaidLimits
import org.zooway.common.billing.measurement.measureInference
import org.zooway.common.billing.mq.BillingMqNode
import org.zooway.common.catalog.InferenceApi
import org.zooway.common.config.DelegationSettings
import org.zooway.common.delegation.HttpReply
import org.zooway.common.delegation.InferenceDelegation
import org.zooway.common.delegation.inferenceError
import org.zooway.common.lifecycle.InFlightCalls
import org.zooway.common.observability.AttemptRef
import org.zooway.common.observability.RuntimeEvent
import org.zooway.common.observability.reporting.BillingReservation
import org.zooway.common.observability.reporting.BillingShards
import org.zooway.protocol.billing.checkTarget
import org.zooway.protocol.catalog.NativeEndpointLookup
import org.zooway.protocol.catalog.UpstreamEndpoint
import org.zooway.protocol.events.ProtocolEvents
import org.zooway.protocol.lifecycle.untilAttemptDeadline
import org.zooway.protocol.transport.ProviderHttpClients
import org.zooway.protocol.transport.ProviderResponseReader
import java.time.Instant
import java.util.UUID
import java.util.concurrent.TimeoutException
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
class InferenceProtocol internal constructor(private val registry: NativeEndpointLookup, private val clients: ProviderHttpClients,
        private val shutdown: InFlightCalls, private val mapper: ObjectMapper,
        delegation: DelegationSettings) : InferenceDelegation {

    internal val json = ProviderResponseReader(mapper, delegation.maxMediaJsonBytes, ::HttpReply)

    override fun execute(id: String, api: InferenceApi, model: String, team: UUID, accepted: Instant, deadline: Long,
                payload: ObjectNode, grant: MediaPrepaidLimits?, admitted: Boolean): Mono<HttpReply> = Mono.deferContextual { context ->
        val started = Instant.now()
        val expires = minOf(deadline, started.toEpochMilli() + 300_000)
        val attempt = context.get<AttemptRef>(AttemptRef::class.java)
        val accounting = context.getOrEmpty<BillingMode>(BillingMode::class.java).orElse(BillingMode.current)
        val endpoint: UpstreamEndpoint
        val request: WebClient.RequestHeadersSpec<*>
        val credential: String
        val reservation: BillingReservation?
        try {
            if (expires <= started.toEpochMilli()) throw ResponseStatusException(HttpStatus.GATEWAY_TIMEOUT)
            endpoint = registry.native(id, api.id) ?: throw ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Inference endpoint unavailable")
            grant?.checkTarget(endpoint.providerId, endpoint.model, endpoint.outboundModel)
            validateInference(api, payload, model)
            val recording = if (api.acceptsFile()) audioBytes(payload.path("input_audio")) else null
            if (grant?.inference()?.let { !it.covers(measureInference(api, payload, recording)) } == true)
                throw ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Inference input exceeds spending authorization")
            credential = endpoint.staticKey()
                ?: throw ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Provider credential unavailable")
            payload.put("model", endpoint.outboundModel)
            val uri = UriComponentsBuilder.fromUri(endpoint.baseUrl).path(api.resource).build(true).toUri()
            val outgoing = clients.clientFor(endpoint.proxy).post().uri(uri).httpRequest { wire ->
                val type = wire.headers.contentType
                wire.headers.clear()
                wire.cookies.clear()
                wire.headers.contentType = type
                wire.headers.accept = if (api == InferenceApi.SPEECH) listOf(MediaType.parseMediaType("audio/*"), MediaType.APPLICATION_OCTET_STREAM)
                    else listOf(MediaType.APPLICATION_JSON)
                wire.headers.setBearerAuth(credential)
                endpoint.upstreamHeaders.writeTo(wire.headers)
            }
            request = outgoing.inferenceBody(api, payload, recording)
            reservation = if (accounting == BillingMode.FULL && BillingMqNode.active == null) BillingShards.reserve(1) else null
        } catch (error: ResponseStatusException) {
            return@deferContextual Mono.just(inferenceError(mapper, error).also { it.notDispatched = true })
        }
        val recorded = reservation?.let { java.util.concurrent.atomic.AtomicBoolean() }
        var status: Int? = null
        var trace: String? = null
        fun resultEvent(reply: HttpReply?, reason: String): RuntimeEvent {
            val successful = reply?.status?.is2xxSuccessful == true
            val event = RuntimeEvent("protocol", "inference_upstream_result", Instant.now(), attempt.requestId(), attempt.attemptId()).apply {
                put("operation", "create")
                put("api", api.id)
                put("providerId", endpoint.providerId)
                put("endpointId", id)
                put("providerModel", endpoint.model)
                put("outboundModel", endpoint.outboundModel)
                put("publicModel", model)
                put("teamId", team)
                put("startedAt", started.toString())
                put("gatewayStartedAt", accepted.toString())
                put("httpStatus", status)
                put("providerRequestId", trace)
                put("reason", reason)
                put("usageFinal", successful)
                if (successful) put("usage", inferenceUsage(api, payload, reply.json))
            }
            return event
        }
        fun record(reply: HttpReply?, reason: String) {
            if (recorded != null && !recorded.compareAndSet(false, true)) return
            try {
                val event = resultEvent(reply, reason)
                ProtocolEvents.billing(event, accounting, reservation = reservation)
                ProtocolEvents.trace(event)
            } finally {
                reservation?.close()
            }
        }
        val work = request.exchangeToMono { response ->
            status = response.statusCode().value()
            trace = response.headers().asHttpHeaders().getFirst("x-request-id")?.take(256)
            if (api == InferenceApi.SPEECH) json.speechReply(response, credential) else json.providerJson(response, credential)
        }.map { reply ->
            if (reply.status.is2xxSuccessful) {
                checkInferenceResult(api, reply.json)
                reply.json?.takeIf { it.has("model") }?.put("model", model)
            }
            reply.maskProviderError = endpoint.hideProviderInErrors
            reply
        }
        shutdown.track(incomingRequest = !admitted) { operation -> operation.interruptible(work).untilAttemptDeadline(expires)
            .doOnSuccess { record(it, if (it?.status?.is2xxSuccessful == true) "response" else "upstream_error") }
            .doOnError { record(null, "incomplete") }.doOnCancel { record(null, "cancelled") }
        }.onErrorMap(TimeoutException::class.java) { ResponseStatusException(HttpStatus.GATEWAY_TIMEOUT, "Inference timed out") }
            .onErrorMap(WebClientRequestException::class.java) { ResponseStatusException(HttpStatus.BAD_GATEWAY, "Provider connection failed") }
    }
}
