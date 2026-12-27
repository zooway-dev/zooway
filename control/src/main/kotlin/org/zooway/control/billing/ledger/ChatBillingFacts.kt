package org.zooway.control.billing.ledger

import org.zooway.control.events.ReportedEvent
import java.security.MessageDigest
import java.sql.ResultSet
import java.time.LocalDate
import java.util.Base64
import java.util.HexFormat
import java.util.UUID
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import tools.jackson.databind.ObjectWriter
import tools.jackson.databind.node.ObjectNode

private val leaseFields = listOf("prepaidLeaseId","prepaidLeaseAmount","prepaidLeaseUsedAt","gatewayInstance")
private val identityFields = mapOf(
    "attempt_started" to listOf("timestamp", "endpointId", "providerId", "publicModel", "model", "api"),
    "attempt_finished" to listOf("startedAt", "endpointId", "providerId", "publicModel", "model", "api",
        "reason", "usageFinal", "providerResponseId", "providerRequestId", "reconciliation"),
    "request_outcome" to listOf("startedAt", "teamId", "keyId", "publicModel", "api", "delivery",
        "deliveredAttemptId", "attemptId", "httpStatus", "dispatched", "affinity") + leaseFields,
)
// Exactly one attempt is required for the site expense exemption. Ordinary receipts keep their original identity.
private val trialOutcomeFields = identityFields.getValue("request_outcome") + listOf("siteTrial", "attemptCount")
private fun ReportedEvent.signatureFields() = if (kind == "request_outcome" && data.has("siteTrial"))
    trialOutcomeFields else identityFields.getValue(kind)
internal val chatEvidenceKinds = identityFields.keys

internal data class ChatBillingEvidence(val event: ReportedEvent, val fingerprint: String, val row: OpenChatRow)
internal data class AttemptFacts(val start: ObjectNode?, val finish: ObjectNode?, val bookedStart: ObjectNode?,
                                val usage: String, val purchase: String, val canCompact: Boolean, val deleted: Boolean)
internal data class RequestFacts(val outcome: ObjectNode?,val hasSale: Boolean,val hold: WalletHold?)
internal data class ChatSnapshot(val requests: Map<String,RequestFacts>, val attempts: Map<Pair<String,String>,AttemptFacts>) {
    fun attempt(request: String, id: String) = attempts[request to id]?.takeUnless { it.deleted }
}

// Keep the fields used for settlement, conflict detection, affinity and rate accounting after raw evidence expires.
private val settlementFields = mapOf(
    "attempt_started" to identityFields.getValue("attempt_started"),
    "attempt_finished" to listOf("startedAt","endpointId","providerId","publicModel","model","api","reason",
        "usageFinal","reconciliation","streaming","channelCompleted","providerResponseId","providerRequestId"),
    "request_outcome" to trialOutcomeFields + listOf("timestamp","streamBodyWritten","signal"),
)
private val meterFields = listOf("status","inputTokens","outputTokens","totalTokens","cacheHitTokens","cacheMissTokens",
    "cacheWriteTokens","cacheWrite1hTokens","searchCalls","providerId","serviceTier","requestedServiceTier","rejection")
private val nestedFields = mapOf("reconciliation" to meterFields, "affinity" to listOf("api","keyRevision","businessId"),
    "siteTrial" to listOf("requestId","authorizedAt","endpointId"))

internal fun billingFingerprint(event: ReportedEvent, mapper: ObjectMapper, canonical: ObjectWriter): String {
    val signature = mapper.createObjectNode()
    for (field in event.signatureFields()) {
        if (field in leaseFields && !event.data.has("prepaidLeaseId")) continue
        signature.set(field,event.data.get(field))
    }
    val bytes = canonical.writeValueAsString(signature).toByteArray(Charsets.UTF_8)
    return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))
}

internal class ChatBillingFacts(private val mapper: ObjectMapper) {
    private val reader = mapper.readerFor(JsonNode::class.java).with(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)

    private fun selectFields(input: JsonNode, names: List<String>): ObjectNode = mapper.createObjectNode().also { result ->
        for (key in names) input.get(key)?.let { result.set(key,it) }
    }

    private fun settlementData(event: ReportedEvent, data: JsonNode = event.data): ObjectNode {
        val result = selectFields(data,settlementFields.getValue(event.kind))
        // The optional rejection is part of the fingerprinted reconciliation. Preserve the matching attempt status.
        if (event.kind == "attempt_finished" && result.path("reconciliation").hasNonNull("rejection"))
            data.get("httpStatus")?.let { result.set("httpStatus",it) }
        // PG JSONB cannot represent NUL in a vendor's opaque ID. Keep that case reversible for a later conflict.
        for (name in listOf("providerRequestId","providerResponseId")) {
            val value = result.get(name)?.takeIf { it.isString }?.stringValue() ?: continue
            if (value.indexOf('\u0000') >= 0 || value.startsWith("base64:"))
                result.put(name,"base64:" + Base64.getEncoder().encodeToString(value.toByteArray(Charsets.UTF_8)))
        }
        for ((field, names) in nestedFields) {
            val original = result.get(field) ?: continue
            if (original.isObject) result.set(field,selectFields(original,names)) else result.remove(field)
        }
        return result
    }

    /** A reviewer can compare the first two conflicting financial reports even after their originals expire. */
    private fun firstConflict(first: ObjectNode, event: ReportedEvent, digest: String): ObjectNode {
        val next = settlementData(event)
        val detail = mapper.createObjectNode().put("firstFingerprint", first.path("_digest").asString())
            .put("conflictingFingerprint", digest)
        if (first.has("_booked")) {
            // The short evidence partition has expired. A digest proves inequality, not which old values differed.
            return detail.put("firstPayloadExpired",true).put("conflictingReportJson",mapper.writeValueAsString(event.data))
        }
        val differences = detail.putObject("differences")
        fun compare(name: String, a: JsonNode, b: JsonNode) {
            if (a == b || (a.isNumber && b.isNumber && a.decimalValue().compareTo(b.decimalValue()) == 0)) return
            val pair = differences.putObject(name)
            if (a.isValueNode && !a.isMissingNode) pair.set("first", a)
            if (b.isValueNode && !b.isMissingNode) pair.set("conflicting", b)
        }
        val fields = if (event.kind == "request_outcome" && first.has("siteTrial")) trialOutcomeFields else event.signatureFields()
        for (field in fields) {
            if (field !in settlementFields.getValue(event.kind)) continue
            val nested = nestedFields[field]
            if (nested == null) {
                compare(field, first.path(field), next.path(field))
            } else for (key in nested) {
                compare("$field.$key", first.path(field).path(key), next.path(field).path(key))
            }
        }
        return detail
    }

    private fun readFact(row: ResultSet, column: String, priced: Boolean, columns: () -> ObjectNode): ObjectNode? {
        val bytes = row.getBytes("${column}_fingerprint")
        if (bytes.isEmpty()) return null
        val fact = reader.readTree(row.getString("${column}_fact")) as ObjectNode
        if (fact.isEmpty && priced) return columns().put("_booked",true).put("_digest",HexFormat.of().formatHex(bytes))
        if (fact.path("_columns").asBoolean(false)) expandReceipt(fact,columns())
        return fact.put("_digest",HexFormat.of().formatHex(bytes))
    }

    private fun attemptColumns(row: ResultSet, start: Boolean) = mapper.attemptReceiptColumns(start,
        row.getTimestamp("started_at").toInstant(),row.getString("provider_id"),row.getString("endpoint_id"),
        row.getString("public_model"),row.getLong("cache_hit"),row.getLong("cache_miss"),row.getLong("output_tokens"),
        row.getLong("cache_write"),row.getLong("cache_write_1h"))

    fun attemptRow(r: ResultSet): AttemptFacts {
        val priced = r.getBigDecimal("purchase_amount").signum() >= 0
        val start = readFact(r,"start",priced) { attemptColumns(r,true) }
        val finish = readFact(r,"finish",priced) { attemptColumns(r,false) }
        return AttemptFacts(start,finish,if (start==null && priced) attemptColumns(r,true) else null,
            r.getString("usage_status"),r.getString("purchase_status"),
            start!=null && finish!=null && r.getString("finish_fact")!="{}",r.getBoolean("deleted"))
    }

    fun outcomeFact(row: ResultSet, paid: Boolean): ObjectNode? = readFact(row, "outcome", paid) {
        mapper.outcomeReceiptColumns(row.getTimestamp("accepted_at").toInstant(), row.getObject("team_id", UUID::class.java),
            row.getString("public_model"), row.getString("delivered_attempt_id"))
    }

    data class Change(val event: ReportedEvent,val week: LocalDate,val fact: ObjectNode,val digest: String,val ttft: Long?)

    /** The request is locked. Compare the first financial identity even when its short-lived raw evidence expired. */
    fun merge(evidence: ChatBillingEvidence, snapshot: ChatSnapshot, original: (String) -> JsonNode?): Change? {
        val (event,digest,row) = evidence
        val outcome = event.kind=="request_outcome"
        val attempt = snapshot.attempts[event.requestId to event.attemptId]
        if (!outcome && attempt?.deleted==true) return null
        val previous = when (event.kind) {
            "request_outcome" -> snapshot.requests[event.requestId]?.outcome
            "attempt_started" -> attempt?.start
            else -> attempt?.finish
        }
        if (previous?.path("_digest")?.asString()==digest) return null
        val old = previous?.path("_digest")?.asString()
        val first = if (previous?.has("_booked") == true && !previous.has("_conflict"))
            original(requireNotNull(old))?.let { settlementData(event,it).put("_digest",old) } ?: previous else previous
        val fact = when {
            first == null -> settlementData(event).put("_digest",digest)
            first.has("_booked") -> mapper.createObjectNode().put("_digest",old).also {
                if (outcome) it.set("teamId",first.get("teamId"))
            }
            else -> first.deepCopy()
        }
        if (previous != null) {
            fact.put("_conflict",true)
            if (!previous.has("_conflict")) fact.set("_review", firstConflict(requireNotNull(first), event, digest))
            if (outcome && previous.get("teamId") != event.data.get("teamId")) fact.put("_ownerConflict",true)
            if (outcome && event.data.path("dispatched").asBoolean(false)) fact.put("_everDispatched",true)
            if (fact == previous) return null
        }
        val identity = checkNotNull(fact.remove("_digest")?.takeIf { it.isString }?.stringValue())
        val ms = event.data.get("ttftMs")?.takeIf { previous==null && event.kind=="attempt_finished" &&
            event.data.path("channelCompleted").asBoolean(false) && it.isIntegralNumber && it.canConvertToLong() && it.longValue()>=0 }?.longValue()
        val stored = if (event.kind=="attempt_started" && attempt?.bookedStart!=null) compactReceipt(fact,attempt.bookedStart)!! else fact
        return Change(event,row.week,stored,identity,ms)
    }
}
