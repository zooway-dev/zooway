package org.zooway.protocol.events

import org.zooway.common.billing.BillingMode
import org.zooway.common.billing.mq.writeObservation
import org.zooway.common.metrics.NodeMetrics
import org.zooway.common.observability.RuntimeEvent
import org.zooway.common.observability.reporting.capture.TraceCapture
import org.zooway.common.observability.reporting.BillingReservation
import org.zooway.common.observability.reporting.BillingShards
import java.time.Instant
import org.slf4j.LoggerFactory
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.JsonNodeFactory
import tools.jackson.databind.node.ObjectNode

internal object ProtocolEvents {
    private val traceLog = LoggerFactory.getLogger("org.zooway.events.trace")
    val writer = JsonMapper.shared().writer()

    private val usageLog = LoggerFactory.getLogger("org.zooway.events.usage")

    fun billing(event: RuntimeEvent, accounting: BillingMode = BillingMode.current, partitionKey: String? = null,
                reservation: BillingReservation? = null) {
        if (accounting == BillingMode.FULL) {
            // Only the financial envelope carries the delegated lease key; trace and usage retain their original fields.
            val receipt = if (partitionKey == null || partitionKey == event["requestId"]) event
                else event + (org.zooway.common.billing.mq.BillingMqMessage.ROUTING_FIELD to partitionKey)
            BillingShards.write(receipt, writer, reservation)
            return
        }
        val kind = event["event"]
        if (kind == "attempt_started") return
        event["accountingMode"] = accounting.wire
        val receipt = kind == "batch_task_accepted" || kind == "media_create_trace" ||
            kind == "media_upstream_result" && (event["mediaBatchItem"] == true || !event["nativeTaskId"]?.toString().isNullOrBlank()) ||
            kind == "attempt_finished" && event.containsKey("channelProbeId")
        if (receipt) BillingShards.write(event, writer, reservation)
        if (kind == "media_upstream_result" && receipt) return
        if (accounting != BillingMode.USAGE_ONLY || kind == "batch_task_accepted" || kind == "media_create_trace") return
        if (kind != "attempt_finished") {
            usageLog.writeObservation("usage", event, writer)
            return
        }
        val counts = event["reconciliation"] as ObjectNode
        if (counts.path("status").asString()=="consistent") NodeMetrics.measuredChat(counts.path("inputTokens").longValue(),counts.path("outputTokens").longValue())
        else NodeMetrics.measuredChat(null,null)
        val measured = RuntimeEvent("protocol", "attempt_finished", Instant.parse(event["timestamp"].toString()),
            event["requestId"].toString(), event["attemptId"].toString())
        measured["api"] = event["api"]
        measured["reconciliation"] = JsonNodeFactory.instance.objectNode().apply {
            for (name in tokenFields) counts.get(name)?.let { set(name,it) }
        }
        usageLog.writeObservation("usage", measured, writer)
    }
    private val tokenFields = listOf("status","inputTokens","cacheHitTokens","cacheMissTokens","cacheWriteTokens","cacheWrite1hTokens","outputTokens","totalTokens")
    fun trace(event: RuntimeEvent) {
        NodeMetrics.observe(event)
        if (TraceCapture.current.records(event)) traceLog.writeObservation("trace", event, writer)
    }
}
