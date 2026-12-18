package org.zooway.control.billing.mq

import org.zooway.common.billing.mq.BillingMqMessage
import org.zooway.common.billing.mq.BillingMqRecord
import org.zooway.control.events.string
import org.slf4j.LoggerFactory
import org.springframework.transaction.support.TransactionTemplate
import org.springframework.web.server.ResponseStatusException
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper

internal class BillingQueueManager(
    private val repo: BillingOutboxRepo,
    private val tx: TransactionTemplate,
    private val mapper: ObjectMapper,
    private val acceptBatch: (List<JsonNode>) -> Boolean,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    fun consume(records: List<BillingMqRecord>) {
        try {
            apply(records)
            return
        } catch (failure: RuntimeException) {
            if (reason(failure) == null) throw failure
        }
        for (record in records) {
            try { apply(listOf(record)) } catch (failure: RuntimeException) {
                val why = reason(failure) ?: throw failure
                val p = record.position
                val request = record.requestId.ifEmpty { runCatching { mapper.receipt(record.value).requestId }.getOrDefault("") }
                log.warn("billing_mq_discarded topic={} partition={} offset={} eventId={} requestId={} reason={} sha256={}",
                    p.topic,p.partition,p.offset,record.eventId.takeIf { it.length == 64 && it.all { ch -> ch in '0'..'9' || ch in 'a'..'f' } } ?: "unknown",
                    request,why,BillingMqMessage.sha256(record.value))
            }
        }
    }

    // Infrastructure and unexpected SQL failures unwind the poll. They must remain replayable.
    private fun reason(e: RuntimeException): String? = when (e) {
        is InvalidReceipt -> e.message
        is IllegalArgumentException, is ArithmeticException, is java.time.DateTimeException -> "invalid_value"
        is ResponseStatusException -> "ledger_rejected".takeIf { e.statusCode.is4xxClientError }
        is org.springframework.dao.DataAccessException -> "invalid_value".takeIf {
            (e.mostSpecificCause as? java.sql.SQLException)?.sqlState?.startsWith("22") == true
        }
        else -> null
    }

    private fun verified(record: BillingMqRecord): JsonNode {
        val event = mapper.receipt(record.value)
        val m = BillingMqMessage.fromFields(record.value,event.data::string)
        if (record.key != m.partitionKey || record.stream != null) throw InvalidReceipt("identity_or_key_mismatch")
        if (record.eventId.isEmpty() && record.requestId.isEmpty() && record.attemptId.isEmpty() &&
            record.service.isEmpty() && record.eventType.isEmpty()) return event.data
        // Old producers sent redundant headers. Validate these during a rolling upgrade.
        if (record.eventId != m.eventId) throw InvalidReceipt("identity_or_key_mismatch")
        if (record.requestId != m.requestId || record.attemptId != m.attemptId ||
            record.service != m.service || record.eventType != m.eventType) throw InvalidReceipt("header_payload_mismatch")
        return event.data
    }

    private fun apply(records: List<BillingMqRecord>) {
        val events = records.map(::verified)
        tx.executeWithoutResult {
            repo.synchronousCommit()
            if (!acceptBatch(events)) throw InvalidReceipt("ledger_rejected")
        }
    }
}
