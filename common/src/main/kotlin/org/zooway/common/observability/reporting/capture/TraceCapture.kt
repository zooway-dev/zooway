package org.zooway.common.observability.reporting.capture

import org.zooway.common.billing.BillingMode
import org.zooway.common.observability.RuntimeEvent
import tools.jackson.databind.JsonNode

/** Controls diagnostic persistence. Live meters observe events before this decision. */
enum class TraceCapture(val wire: String) {
    FULL("full"), ERRORS_ONLY("errors-only"), NONE("none");

    fun records(event: RuntimeEvent): Boolean = when (this) {
        FULL -> true
        NONE -> false
        ERRORS_ONLY -> (event["httpStatus"] as? Number)?.toInt() in 400..599 ||
            (event["providerStatus"] as? Number)?.toInt() in 400..599 ||
            event["channelCompleted"] == false || event["signal"] in errorSignals ||
            event["event"] in errorEvents || event["taskStatus"] in errorTaskStates ||
            event["result"] in errorResults || event["reason"] in failureReasons ||
            (event["reconciliation"] as? JsonNode)?.path("status")?.asString("") == "inconsistent"
    }

    companion object {
        private val errorSignals = setOf("onError", "cancel")
        private val errorEvents = setOf("sse_downstream_detached", "gateway_request_error")
        private val errorTaskStates = setOf("FAILED", "CANCELED", "UNKNOWN")
        private val errorResults = setOf("lookup_miss", "rejected", "unknown")
        private val failureReasons = setOf("incomplete", "upstream_error", "cancelled", "timeout", "missing_terminal")
        private val setting = System.getProperty("control.trace.capture") ?: System.getenv("CONTROL_TRACE_CAPTURE")
        val current = if (setting == null) when (BillingMode.current) {
            BillingMode.FULL -> FULL
            BillingMode.USAGE_ONLY -> ERRORS_ONLY
            BillingMode.OFF -> NONE
        } else entries.firstOrNull { it.wire == setting }
            ?: throw IllegalArgumentException("CONTROL_TRACE_CAPTURE must be full, errors-only or none")
    }
}
