package org.zooway.protocol.llm.usage

import org.zooway.common.billing.BillingMode
import org.zooway.common.billing.ChatRejection
import org.zooway.common.metrics.LiveRoutingSamples
import org.zooway.common.metrics.NodeMetrics
import org.zooway.common.observability.AttemptRef
import org.zooway.common.observability.RuntimeEvent
import org.zooway.common.observability.reporting.capture.TraceCapture
import org.zooway.common.observability.reporting.BillingReservation
import org.zooway.protocol.catalog.UpstreamEndpoint
import org.zooway.protocol.events.ProtocolEvents
import java.time.Instant
import java.util.concurrent.atomic.AtomicReference
import org.slf4j.LoggerFactory
import org.springframework.http.HttpHeaders
import tools.jackson.databind.node.ObjectNode

internal class ChatUsageLog(
    private val attempt: AttemptRef,
    private val streaming: Boolean,
    private val endpoint: UpstreamEndpoint,
    private val publicModel: String?,
    private val api: String,
    private val reconcileUsage: (ObjectNode?) -> ObjectNode,
    private val requestedServiceTier: String? = null,
    private val billable: Boolean = true,
    private val inspection: ProviderInspection? = null,
    private val nativeProtocol: String? = null,
    private val probeId: String? = null,
    private val accounting: BillingMode = BillingMode.current,
    private val partitionKey: String? = null,
    private val reservation: BillingReservation? = null,
    meterSearch: Boolean = false,
) {
    private val event = if (streaming) "sse_attempt_usage" else "json_attempt_usage"
    private val startedAt = Instant.now()
    private val startedNanos = System.nanoTime()
    // A null reference marks this attempt as finished.
    private val pending = AtomicReference<Snapshot?>(Snapshot(searchCalls = if (meterSearch) 0 else null))
    private val searchIds = if (meterSearch) HashSet<String>() else null

    // Only the ordered response reader updates the set. The finalizer reads the count from the same snapshot as usage.
    fun completedSearch(id: String) {
        val current = pending.get() ?: return
        if (searchIds != null && searchIds.add(id)) pending.compareAndSet(current, current.copy(searchCalls = searchIds.size))
    }

    internal fun observedTokens(): ObjectNode? = pending.get()?.usage?.let(reconcileUsage)

    internal fun completed(reason: String): Boolean = pending.get()?.let { completed(it, reason) } == true

    private fun completed(snapshot: Snapshot, reason: String) = snapshot.httpStatus in 200..299 &&
        (reason == "complete" || reason == "done" || reason == "eof" && (api == "gemini" || nativeProtocol == "google-gemini") &&
            snapshot.usage != null && snapshot.finalUsage)

    init {
        log.debug("attempt_started requestId={} attemptId={} providerId={} endpointId={}",
            attempt.requestId(), attempt.attemptId(), endpoint.providerId, endpoint.id)
        if (accounting == BillingMode.FULL ||
            TraceCapture.current == TraceCapture.FULL) {
            val fields = fields("attempt_started", startedAt)
            if (billable) ProtocolEvents.billing(fields, accounting, partitionKey, reservation)
            fields["event"] = "upstream_attempt_started"
            ProtocolEvents.trace(fields)
        }
    }

    fun observeHttp(status: Int, providerRequestId: String?) {
        val current = pending.get() ?: return
        val elapsed = (System.nanoTime() - startedNanos) / 1_000_000
        pending.compareAndSet(current, current.copy(httpStatus = status, providerRequestId = providerRequestId, upstreamHeadersMs = elapsed))
    }

    fun refusal(cause: org.zooway.common.routing.ChannelRouting.Cause, rejection: ChatRejection?) {
        val current = pending.get() ?: return
        pending.compareAndSet(current, current.copy(refusal = cause.name, rejection = rejection))
    }

    fun firstOutput(receivedNanos: Long) {
        val current = pending.get() ?: return
        if (!streaming || current.ttftMs != null || current.httpStatus !in 200..299) return
        val latency = (receivedNanos - startedNanos) / 1_000_000
        if (pending.compareAndSet(current,current.copy(ttftMs = latency))) {
            NodeMetrics.firstOutput(latency)
            if (accounting != BillingMode.FULL)
                LiveRoutingSamples.observe(endpoint.id,api,latency)
        }
    }

    /** The adapter supplies its current usage snapshot. Events may carry only a response ID. */
    fun observe(providerResponseId: String?, usage: ObjectNode?, finalUsage: Boolean = true, reportedModel: String? = null, serviceTier: String? = null) {
        val current = pending.get() ?: return
        val nextUsage = usage ?: current.usage
        val nextFinal = if (usage != null) finalUsage else current.finalUsage
        val nextId = current.providerResponseId ?: providerResponseId?.takeIf { it.isNotBlank() }
        val nextModel = reportedModel?.takeIf(String::isNotBlank) ?: current.reportedModel
        val nextTier = serviceTier?.let(::tierLabel) ?: current.serviceTier
        if (nextUsage === current.usage && nextId == current.providerResponseId && nextFinal == current.finalUsage &&
            nextModel == current.reportedModel && nextTier == current.serviceTier) return
        // Body events are processed in order. A failed CAS means the final usage was already taken.
        pending.compareAndSet(current, current.copy(usage = nextUsage, providerResponseId = nextId, finalUsage = nextFinal,
            reportedModel = nextModel, serviceTier = nextTier))
    }

    fun writeFinalUsage(reason: String, finished: ((ObjectNode?, Long?, Boolean) -> Unit)? = null) {
        val snapshot = pending.getAndSet(null) ?: return
        try {
            finish(snapshot, reason, finished)
        } finally {
            reservation?.close()
        }
    }

    private fun finish(snapshot: Snapshot, reason: String, finished: ((ObjectNode?, Long?, Boolean) -> Unit)?) {
        val channelCompleted = completed(snapshot, reason)
        if (accounting == BillingMode.OFF && probeId == null && inspection == null &&
            TraceCapture.current == TraceCapture.NONE) {
            if (!channelCompleted && reason != "cancelled") log.warn("upstream_attempt_warning requestId={} attemptId={} endpointId={} reason={} status={}",
                attempt.requestId(),attempt.attemptId(),endpoint.id,reason,snapshot.httpStatus)
            finished?.invoke(snapshot.usage,snapshot.ttftMs,channelCompleted)
            return
        }
        val counts = reconcileUsage(snapshot.usage)
            .put("providerId", endpoint.providerId)
            .put("endpointId", endpoint.id)
            .put("providerEndpointId", endpoint.providerEndpointId)
            .put("model", endpoint.model)
            .put("outboundModel", endpoint.outboundModel)
            .put("reportedModel", snapshot.reportedModel)
            .put("publicModel", publicModel)
            .put("providerResponseId", snapshot.providerResponseId)
            .put("startedAt", startedAt.toString())
        requestedServiceTier?.let { counts.put("requestedServiceTier", tierLabel(it)) }
        snapshot.serviceTier?.let { counts.put("serviceTier", it) }
        snapshot.searchCalls?.let { counts.put("searchCalls", it) }
        if (reason == "http_error" && snapshot.usage == null && snapshot.ttftMs == null) {
            snapshot.rejection?.let { counts.put("rejection", it.name) }
        }
        if (!snapshot.finalUsage && snapshot.usage != null) {
            if (counts.path("status").asString() == "consistent") counts.put("status", "incomplete")
            counts.withArray("issues").add("upstream reported provisional usage")
        }
        if (reason == "missing_terminal" && counts.path("status").asString() == "consistent") {
            counts.put("status", "incomplete")
            counts.withArray("issues").add("upstream ended without an execution result")
        }
        log.debug("{} requestId={} attemptId={} reason={} reconciliation={} usage={}",
            event, attempt.requestId(), attempt.attemptId(), reason, counts, snapshot.usage)
        val fields = fields("attempt_finished", Instant.now())
        fields["startedAt"] = startedAt.toString()
        fields["durationMs"] = (System.nanoTime() - startedNanos) / 1_000_000
        // Preserve HTTP refusals for the existing undelivered-sale policy. A 2xx safety stop has its own reason.
        fields["reason"] = if (snapshot.refusal == "CONTENT" &&
            reason in listOf("complete", "done", "incomplete", "upstream_error")) "content_filter" else reason
        fields["httpStatus"] = snapshot.httpStatus
        snapshot.refusal?.let { fields["channelRefusal"] = it }
        fields["providerRequestId"] = snapshot.providerRequestId
        fields["providerResponseId"] = snapshot.providerResponseId
        fields["reportedModel"] = snapshot.reportedModel
        fields["usageFinal"] = snapshot.usage?.let { snapshot.finalUsage }
        fields["ttftMs"] = snapshot.ttftMs
        fields["channelCompleted"] = channelCompleted
        val reconciliationStatus = counts.path("status").asString()
        if ((!channelCompleted && reason != "cancelled") || reconciliationStatus == "inconsistent") {
            log.warn("upstream_attempt_warning requestId={} attemptId={} endpointId={} reason={} status={} reconciliationStatus={}",
                attempt.requestId(), attempt.attemptId(), endpoint.id, reason, snapshot.httpStatus, reconciliationStatus)
        }
        probeId?.let { fields["channelProbeId"] = it }
        fields["reconciliation"] = counts
        if (billable) ProtocolEvents.billing(fields, accounting, partitionKey, reservation)
        // The trace also preserves the provider's original usage report.
        fields["event"] = "upstream_attempt_finished"
        fields["upstreamHeadersMs"] = snapshot.upstreamHeadersMs
        fields["usage"] = snapshot.usage
        inspection?.finished = fields
        ProtocolEvents.trace(fields)
        finished?.invoke(snapshot.usage, snapshot.ttftMs, channelCompleted)
    }

    private fun fields(event: String, time: Instant) =
        RuntimeEvent("protocol", event, time, attempt.requestId(), attempt.attemptId()).apply {
            put("api", api)
            nativeProtocol?.let { put("nativeProtocol", it) }
            put("streaming", streaming)
            put("providerId", endpoint.providerId)
            put("endpointId", endpoint.id)
            put("providerEndpointId", endpoint.providerEndpointId)
            put("model", endpoint.model)
            put("outboundModel", endpoint.outboundModel)
            put("publicModel", publicModel)
        }

    private data class Snapshot(
        val searchCalls: Int? = null,
        val usage: ObjectNode? = null,
        val providerResponseId: String? = null,
        val finalUsage: Boolean = false,
        val reportedModel: String? = null,
        val serviceTier: String? = null,
        val httpStatus: Int? = null,
        val refusal: String? = null,
        val rejection: ChatRejection? = null,
        val providerRequestId: String? = null,
        val upstreamHeadersMs: Long? = null,
        val ttftMs: Long? = null,
    )

    private companion object {
        private val serviceTiers = setOf("default", "flex", "fast", "scale", "auto", "priority", "standard_only")
        private fun tierLabel(raw: String) = if (raw in serviceTiers) raw else "unknown"
        val log = LoggerFactory.getLogger(ChatUsageLog::class.java)
    }
}

class ProviderInspection internal constructor(internal val applyCompat: Boolean) {
    internal var outboundBody: ObjectNode? = null
    internal var outboundHeaders: Map<String, String> = emptyMap()
    internal var finished: RuntimeEvent? = null

    internal fun headers(wire: HttpHeaders) {
        // Only known public framing values are safe to display. Operators may give custom secret headers any name.
        val visible = setOf("content-type", "accept", "anthropic-version")
        outboundHeaders = wire.headerNames().associateWith {
            if (it.lowercase() in visible) wire.getFirst(it).orEmpty() else "[redacted]"
        }
    }
}
