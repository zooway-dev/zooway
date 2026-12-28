package org.zooway.protocol.llm.transport

import org.zooway.common.billing.BillingMode
import org.zooway.common.billing.mq.BillingMqMessage
import org.zooway.common.billing.mq.BillingMqNode
import org.zooway.common.catalog.ChatApi
import org.zooway.common.catalog.GeminiAction
import org.zooway.common.catalog.rewrite.AttemptRewrite
import org.zooway.common.delegation.INFERENCE_INPUT_ATTEMPT_HEADER
import org.zooway.common.delegation.PREPAID_MAX_OUTPUT_HEADER
import org.zooway.common.delegation.PROVIDER_ACCEPTED_HEADER
import org.zooway.common.observability.AttemptRef
import org.zooway.common.observability.reporting.capture.InferenceLog
import org.zooway.common.observability.evidence.OutboundRequestDelta
import org.zooway.common.observability.reporting.BillingShards
import org.zooway.protocol.catalog.UpstreamEndpoint
import org.zooway.protocol.llm.conversion.ConversationConversion
import org.zooway.protocol.llm.usage.ChatUsageFormat
import org.zooway.protocol.llm.usage.ChatUsageLog
import org.zooway.protocol.llm.usage.ProviderInspection
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.web.server.ResponseStatusException
import tools.jackson.databind.ObjectMapper
import tools.jackson.databind.node.ObjectNode

internal class UnexpectedEventStream : ResponseStatusException(HttpStatus.BAD_GATEWAY, "Upstream returned SSE for a non-stream request")

internal class PrepaidRequestRejected(failure: ResponseStatusException) :
    ResponseStatusException(failure.statusCode, failure.reason, failure)

internal fun rejectedBeforeProvider(headers: HttpHeaders, failure: ResponseStatusException): ResponseStatusException =
    if (headers.containsHeader(PREPAID_MAX_OUTPUT_HEADER)) PrepaidRequestRejected(failure) else failure

/** Capture the unmodified input only when a later outbound delta will reference it. */
internal fun captureInput(request: ObjectNode, headers: HttpHeaders): Pair<String, ObjectNode>? {
    val attempt = headers[INFERENCE_INPUT_ATTEMPT_HEADER]?.singleOrNull()
    if (!InferenceLog.enabled || attempt == null || !AttemptRef.validId(attempt) ||
        headers.getFirst(PROVIDER_ACCEPTED_HEADER) == "report") return null
    return attempt to request.deepCopy()
}

class ChatExecution internal constructor(
    val endpoint: UpstreamEndpoint,
    val attempt: AttemptRef,
    val expiresAt: Long,
    internal val requestHeaders: HttpHeaders,
    private val format: ChatUsageFormat,
    val publicModel: String?,
    private val api: ChatApi,
    internal val inspection: ProviderInspection? = null,
    internal val conversion: ConversationConversion? = null,
    internal val sourceStreaming: Boolean = false,
    internal val hideUsageFrame: Boolean = false,
    private var inputForLog: Pair<String, ObjectNode>? = null,
    private val meteredSearch: Boolean = false,
    internal val rewrite: AttemptRewrite? = null,
) {
    internal fun logOutbound(mapper: ObjectMapper, request: ObjectNode, bytes: ByteArray, keywordSearch: Boolean) {
        val input = inputForLog
        inputForLog = null // The immutable copy is needed only until dispatch; an SSE can run for minutes.
        val delta = input?.let { (sourceAttempt, original) ->
            val protocols = conversion?.let { it.inbound.profile to it.nativeProtocol }
            OutboundRequestDelta.encode(mapper, sourceAttempt, endpoint.outboundModel, original, request, bytes, protocols)
        }
        if (delta == null) InferenceLog.body(attempt, "send_to_provider", bytes, keywordSearch)
        else InferenceLog.body(attempt, "send_to_provider_delta", delta, false)
    }

    internal fun usageLog(streaming: Boolean, request: ObjectNode? = null): ChatUsageLog {
        val billable = requestHeaders.getFirst(GeminiAction.HEADER) != GeminiAction.COUNT.wire
        val mode = BillingMode.forDelegation(requestHeaders.getFirst(BillingMode.HEADER))
        val probe = requestHeaders.getFirst(org.zooway.common.routing.ChannelRouting.PROBE)
        val mq = BillingMqNode.active
        val reservation = when {
            mq != null || !billable -> null
            mode == BillingMode.FULL -> BillingShards.reserve(2)
            probe != null -> BillingShards.reserve(1)
            else -> null
        }
        try {
            return ChatUsageLog(attempt, streaming, endpoint, publicModel, api.path, request?.let(format::forRequest) ?: format::reconcile,
                request?.get("service_tier")?.asString(""), billable = billable, inspection = inspection,
                nativeProtocol = conversion?.nativeProtocol, probeId = probe, accounting = mode, reservation = reservation,
                meterSearch = meteredSearch && request?.path("tools")?.any { it.text("type") == "web_search" } == true,
                partitionKey = if (mq == null) null else requestHeaders.getFirst(BillingMqMessage.KEY_HEADER))
        } catch (failure: Exception) {
            reservation?.close()
            throw failure
        }
    }
}
