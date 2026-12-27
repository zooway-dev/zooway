package org.zooway.control.observability

import tools.jackson.databind.ObjectMapper
import tools.jackson.databind.node.JsonNodeFactory
import tools.jackson.databind.node.ObjectNode

internal val auditFields = listOf("schemaVersion", "event", "timestamp", "service", "requestId", "attemptId",
    "startedAt", "durationMs", "upstreamHeadersMs", "httpStatus", "signal", "api", "streaming",
    "failureStage", "failureCode", "causeType", "controlHttpStatus",
    "publicModel", "endpointId", "providerId", "providerEndpointId", "outboundModel", "reportedModel",
    "providerRequestId", "providerResponseId", "teamId", "userId", "keyId", "businessId", "businessPoolId",
    "usageFinal", "result", "retries", "providerStatus", "operation", "nativeTaskId", "taskStatus",
    "sessionId", "upstreamResponseId", "resultCount")
internal val auditCounters = listOf("inputTokens", "cacheHitTokens", "cacheMissTokens", "cacheWriteTokens", "outputTokens", "totalTokens")
internal val traceHttpFields = listOf("httpMethod", "requestPath")
private val traceHttpMethods = setOf("GET", "HEAD", "POST", "PUT", "PATCH", "DELETE", "OPTIONS", "TRACE")

// Also validate old and externally collected events before exposing this projection to portal readers.
internal fun ObjectNode.httpRoute(): Map<String, String> {
    val method = textValue("httpMethod")?.takeIf { it in traceHttpMethods } ?: return emptyMap()
    val path = textValue("requestPath") ?: return emptyMap()
    if (path.length !in 2..256 || !path.startsWith('/') || path.startsWith("//") ||
        path.any { it !in 'a'..'z' && it !in 'A'..'Z' && it !in '0'..'9' && it !in "/-_.:{}" }) return emptyMap()
    return mapOf("httpMethod" to method, "requestPath" to path)
}
private val auditUsageStatuses = setOf("consistent", "inconsistent", "incomplete", "unknown")
private val deliveryStatuses = setOf("delivered", "undelivered", "unknown")
private val auditReasons = setOf("complete", "done", "eof", "missing_terminal", "non_sse", "incomplete",
    "cancelled", "queued", "in_progress", "shutdown", "deadline", "upstream_error", "http_error", "internal_error",
    "response_too_large", "unexpected_event_stream", "content_filter")

internal fun auditMetadata(event: ObjectNode): ObjectNode {
    val audit = JsonNodeFactory.instance.objectNode()
    for (name in auditFields) {
        event.get(name)?.takeIf { it.isValueNode }?.let { audit.set(name, it) }
    }
    if (event.textValue("service") == "gateway" &&
        (event.textValue("event") == "gateway_request_started" || event.textValue("event") == "gateway_request_finished")) {
        for ((name, value) in event.httpRoute()) audit.put(name, value)
        if (event.textValue("event") == "gateway_request_finished") {
            event.get("dispatched")?.takeIf { it.isBoolean }?.let { audit.set("dispatched", it) }
            event.textValue("delivery")?.takeIf { it in deliveryStatuses }?.let { audit.put("delivery", it) }
        }
    }
    event.get("ttftMs")?.takeIf { it.isNull || it.isIntegralNumber && it.canConvertToLong() && it.longValue() >= 0 }
        ?.let { audit.set("ttftMs", it) }
    event.textValue("reason")?.takeIf { it in auditReasons }?.let { audit.put("reason", it) }
    val usage = event.get("reconciliation") as? ObjectNode ?: return audit
    val counts = JsonNodeFactory.instance.objectNode()
    for (name in auditCounters) {
        usage.get(name)?.takeIf { it.isIntegralNumber || it.isNull }?.let { counts.set(name, it) }
    }
    usage.get("status")?.takeIf { it.asString() in auditUsageStatuses }
        ?.let { counts.set("status", it) }
    if (!counts.isEmpty) audit.set("reconciliation", counts)
    return audit
}

/** Project display values after storage and aggregation so missing samples never enter statistics. */
internal fun ObjectMapper.auditResponse(event: ObjectNode): ObjectNode {
    val audit = auditMetadata(event)
    for (name in listOf("durationMs", "httpStatus", "upstreamHeadersMs", "ttftMs", "providerStatus", "controlHttpStatus")) {
        if (audit.get(name)?.isNull == true) audit.put(name, -1)
    }
    if (audit.textValue("event") == "upstream_attempt_finished" && !audit.has("ttftMs")) audit.put("ttftMs", -1)
    val counts = audit.get("reconciliation") as? ObjectNode ?: return audit
    for (field in auditCounters) if (!counts.hasNonNull(field)) counts.put(field, -1)
    return audit
}
