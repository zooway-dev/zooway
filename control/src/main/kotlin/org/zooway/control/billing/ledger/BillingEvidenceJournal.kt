package org.zooway.control.billing.ledger

import org.zooway.common.observability.GatewayRequestId
import org.zooway.control.config.BillingEvidenceRetention
import org.zooway.control.events.ReportedEvent
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset.UTC
import org.springframework.http.HttpStatusCode
import org.springframework.stereotype.Component
import org.springframework.web.server.ResponseStatusException
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import tools.jackson.databind.cfg.JsonNodeFeature

@Component
internal class BillingEvidenceJournal(
    private val mapper: ObjectMapper,
    private val retention: BillingEvidenceRetention = BillingEvidenceRetention(Duration.ofDays(3)),
    private val clock: Clock = Clock.systemUTC(),
) {
    private val canonical = mapper.writer().with(JsonNodeFeature.WRITE_PROPERTIES_SORTED)
    private val reader = mapper.readerFor(JsonNode::class.java).with(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)

    fun fingerprint(event: ReportedEvent) = billingFingerprint(event,mapper,canonical)

    fun recordsInWindow(records: List<ChatBillingEvidence>): List<List<Any>> {
        val today = clock.instant().atZone(UTC).toLocalDate()
        val oldest = retention.oldestDay(today)
        return records.mapNotNull { (event, fingerprint, row) ->
            val day = (GatewayRequestId.createdAt(event.requestId) ?: row.firstSeen).atZone(UTC).toLocalDate()
            if (day < oldest) return@mapNotNull null
            if (day > today.plusDays(2))
                throw ResponseStatusException(HttpStatusCode.valueOf(422), "Request ID exceeds the prepared partition window")
            listOf(day,event.requestId,event.kind,if (event.kind == "request_outcome") "" else event.attemptId,
                fingerprint,mapper.writeValueAsString(event.data))
        }
    }

    data class Page(val records: List<JsonNode>, val expired: Boolean)

    fun oldestDay(): LocalDate = retention.oldestDay(clock.instant().atZone(UTC).toLocalDate())

    fun activeDay(request: String, firstSeen: Instant): LocalDate? {
        val day = (GatewayRequestId.createdAt(request) ?: firstSeen).atZone(UTC).toLocalDate()
        return if (day < oldestDay()) null else day
    }

    fun decode(payload: String): JsonNode = reader.readTree(payload)
}
