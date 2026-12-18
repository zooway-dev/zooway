package org.zooway.gateway.inference

import org.zooway.common.billing.BillingMode
import org.zooway.common.config.HttpClientPools
import org.zooway.common.delegation.INFERENCE_PATH
import org.zooway.common.media.MediaPrepaidLimits
import org.zooway.common.catalog.InferenceApi
import org.zooway.common.config.DelegationSettings
import org.zooway.common.delegation.HttpReply
import org.zooway.common.delegation.HttpResponseReader
import org.zooway.common.delegation.InferenceDelegation
import org.zooway.common.delegation.MEDIA_GATEWAY_START
import org.zooway.common.delegation.MEDIA_PREPAID_LIMITS
import org.zooway.common.observability.AttemptRef
import org.zooway.gateway.config.GatewayMediaSettings
import org.zooway.gateway.config.GatewaySettings
import org.zooway.gateway.routing.UnconfirmedDelegation
import java.time.Instant
import java.util.UUID
import org.springframework.http.MediaType
import org.zooway.gateway.billing.admitBilling
import org.zooway.common.billing.mq.BillingMqMessage
import org.springframework.stereotype.Component
import reactor.core.publisher.Mono
import tools.jackson.databind.ObjectMapper
import tools.jackson.databind.node.ObjectNode

@Component
internal class InferenceTransport(private val embedded: InferenceDelegation?, mapper: ObjectMapper,
        pools: HttpClientPools, gateway: GatewaySettings, delegation: DelegationSettings, mediaConfig: GatewayMediaSettings) {

    val json = HttpResponseReader(mapper, mediaConfig.maxJsonBytes, ::HttpReply)
    private val http = pools.internalClient().baseUrl(gateway.protocolBaseUrl.toString()).defaultHeaders { it.setBearerAuth(delegation.gatewayToken) }.build()

    fun call(api: InferenceApi, endpoint: String, team: UUID, model: String, accepted: Instant, deadline: Long,
             body: ObjectNode, grant: MediaPrepaidLimits?, ref: AttemptRef): Mono<HttpReply> {
        val send = if (embedded != null) embedded.execute(endpoint, api, model, team, accepted, deadline, body, grant)
        else http.post().uri("$INFERENCE_PATH/{endpoint}/{api}", endpoint, api.id)
            .contentType(MediaType.APPLICATION_JSON).header("X-Gateway-Inference-Owner", team.toString())
            .header(BillingMode.HEADER, BillingMode.current.wire)
            .header(MEDIA_GATEWAY_START, accepted.toString()).header("X-Request-Deadline-Ms", deadline.toString())
            .header("X-Request-Id", ref.requestId()).header("X-Attempt-Id", ref.attemptId())
            .headers { h ->
                if (grant!=null) h.set(MEDIA_PREPAID_LIMITS,json.headerValue(grant))
                if (org.zooway.common.billing.mq.BillingMqNode.active!=null) {
                    val native = org.zooway.common.billing.NativeUsageItem.identify("inference_upstream_result",endpoint,ref.attemptId(),api.id,null,null)
                    h.set(BillingMqMessage.KEY_HEADER,BillingMqMessage.key(null,native,ref.requestId()))
                }
            }
            .bodyValue(body).exchangeToMono { json.delegated(it, api == InferenceApi.SPEECH) }
            .onErrorMap { UnconfirmedDelegation(it) }
        return send.admitBilling(endpoint,"inference_upstream_result",api.id)
    }
}
