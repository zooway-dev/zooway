package org.zooway.gateway.media

import org.zooway.common.billing.BillingMode
import org.zooway.common.delegation.MEDIA_BATCH_RECEIPT
import org.zooway.common.config.HttpClientPools
import org.zooway.common.media.MediaPrepaidLimits
import org.zooway.common.config.DelegationSettings
import org.zooway.common.delegation.MEDIA_ASYNC_OPTION
import org.zooway.common.delegation.MEDIA_GATEWAY_START
import org.zooway.common.delegation.MEDIA_PREPAID_LIMITS
import org.zooway.common.delegation.MEDIA_SUBMISSION
import org.zooway.common.delegation.MediaDelegation
import org.zooway.common.delegation.MediaJson
import org.zooway.common.delegation.MediaReply
import org.zooway.common.media.AcceptedMediaTask
import org.zooway.common.media.MediaApi
import org.zooway.common.media.MediaSubmission
import org.zooway.common.observability.AttemptRef
import org.zooway.common.tasks.ProviderTaskTrace
import org.zooway.common.tasks.TaskSubmission
import org.zooway.gateway.config.GatewayMediaSettings
import org.zooway.gateway.config.GatewaySettings
import org.zooway.gateway.routing.UnconfirmedDelegation
import java.time.Duration
import java.time.Instant
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.zooway.gateway.billing.admitBilling
import org.zooway.common.billing.mq.BillingMqMessage
import org.springframework.stereotype.Component
import org.springframework.web.reactive.function.client.WebClient
import org.springframework.web.reactive.function.client.WebClientRequestException
import org.springframework.web.server.ResponseStatusException
import org.springframework.web.util.UriComponentsBuilder
import org.springframework.web.util.UriUtils
import reactor.core.publisher.Mono
import tools.jackson.databind.ObjectMapper
import tools.jackson.databind.node.ObjectNode

@Component
internal class MediaTransport(private val embedded: MediaDelegation?, private val mapper: ObjectMapper,
                              pools: HttpClientPools, gateway: GatewaySettings, delegation: DelegationSettings, mediaConfig: GatewayMediaSettings) {
    private val base = gateway.protocolBaseUrl

    val json = MediaJson(mapper, mediaConfig.maxJsonBytes)
    private val http = pools.internalClient().defaultHeaders { it.setBearerAuth(delegation.gatewayToken) }.build()

    fun call(endpoint: String, api: MediaApi, model: String, owner: String, deadline: Long, payload: ObjectNode?, task: String?,
             evidenceOnly: Boolean = false, gatewayStartedAt: Instant? = null, submission: MediaSubmission? = null,
             delete: Boolean = false, asyncOption: String? = null, onCreateTrace: ((ProviderTaskTrace) -> Mono<Void>)? = null,
             prepaidLimits: MediaPrepaidLimits? = null): Mono<MediaReply> {
        require(!evidenceOnly || task != null)
        val send = if (embedded != null) embedded.exchange(endpoint, api, model, owner, deadline, payload, task, gatewayStartedAt, submission,
            delete, asyncOption, onCreateTrace, prepaidLimits)
            .map { if (evidenceOnly) it.evidenceOnly() else it }
        else Mono.deferContextual { context ->
            val left = deadline - System.currentTimeMillis()
            if (left <= 0) throw ResponseStatusException(HttpStatus.GATEWAY_TIMEOUT)
            val path = UriComponentsBuilder.fromUri(base).pathSegment("internal", "media", endpoint, api.id)
            if (task != null) path.pathSegment(task)
            if (evidenceOnly) path.pathSegment("evidence")
            val uri = path.build().encode().toUri()
            val outbound = when {
                delete -> http.delete().uri(uri)
                payload == null -> http.get().uri(uri)
                else -> http.post().uri(uri).contentType(MediaType.APPLICATION_JSON).bodyValue(mapper.writeValueAsBytes(payload))
            }
            outbound.headers { headers ->
                headers.set(BillingMode.HEADER, BillingMode.current.wire)
                context.getOrEmpty<String>(BillingMqMessage.KEY_HEADER).ifPresent { headers.set(BillingMqMessage.KEY_HEADER,it) }
                headers.set("X-Gateway-Media-Owner", owner)
                if (context.hasKey(MEDIA_BATCH_RECEIPT)) headers.set(MEDIA_BATCH_RECEIPT,"true")
                headers.set("X-Gateway-Public-Model", UriUtils.encode(model, Charsets.UTF_8))
                headers.set("X-Request-Deadline-Ms", deadline.toString())
                gatewayStartedAt?.let { headers.set(MEDIA_GATEWAY_START, it.toString()) }
                submission?.let { headers.set(MEDIA_SUBMISSION, json.headerValue(it)) }
                prepaidLimits?.let { headers.set(MEDIA_PREPAID_LIMITS, json.headerValue(it)) }
                asyncOption?.let { headers.set(MEDIA_ASYNC_OPTION, it) }
                context.getOrEmpty<AttemptRef>(AttemptRef::class.java).ifPresent { attempt ->
                    headers.set("X-Request-Id", attempt.requestId())
                    headers.set("X-Attempt-Id", attempt.attemptId())
                }
            }.exchangeToMono(json::delegationReply).onErrorMap { error ->
                if (!api.async && payload != null) UnconfirmedDelegation(error) else error
            }.flatMap { reply ->
                val trace = reply.createTrace
                if (trace != null && onCreateTrace != null) onCreateTrace(trace).thenReturn(reply) else Mono.just(reply)
            }
                .timeout(Duration.ofMillis(left))
        }.onErrorMap(WebClientRequestException::class.java) { ResponseStatusException(HttpStatus.BAD_GATEWAY, "Media protocol unavailable") }
        return send.admitBilling(endpoint, "media_upstream_result".takeIf { !api.async || task!=null },api.id,task)
    }

    fun lookup(task: TaskSubmission, deadline: Long): Mono<AcceptedMediaTask> {
        if (embedded != null) return embedded.lookup(task, deadline)
        val uri = UriComponentsBuilder.fromUri(base).pathSegment("internal", "media", task.endpointId(), task.api(), "lookup").build().encode().toUri()
        return http.post().uri(uri).header("X-Request-Id", task.requestId()).header("X-Attempt-Id", task.attemptId())
            .header("X-Request-Deadline-Ms", deadline.toString()).bodyValue(task).retrieve().bodyToMono(AcceptedMediaTask::class.java)
            .timeout(Duration.ofMillis(maxOf(1, deadline - System.currentTimeMillis())))
    }
}
