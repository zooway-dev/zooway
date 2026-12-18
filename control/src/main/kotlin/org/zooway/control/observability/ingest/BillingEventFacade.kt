package org.zooway.control.observability.ingest

import org.zooway.control.billing.ledger.nativeItem
import org.zooway.control.billing.settlement.BillingLedgerService
import org.zooway.control.events.ReportedEvent
import org.zooway.control.events.string
import org.springframework.stereotype.Service
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ObjectNode

@Service
internal class BillingEventFacade(private val receiver: BillingEventService, ledger: BillingLedgerService) {
    private val postChat = ledger::acceptChatBatch
    private val postNative = ledger::recordNativeUsage

    fun batchUsage(event: ObjectNode) = receiver.batchUsage(event)

    private val accountingModes = org.zooway.common.billing.BillingMode.entries.map { it.wire }.toSet()

    /** Joins the HTTP batch/cursor transaction, or opens one for a complete local JSONL record. */
    fun accept(data: JsonNode): Boolean = acceptBatch(listOf(data))

    fun acceptBatch(records: List<JsonNode>): Boolean {
        val events = records.map { data ->
            if (data.has("accountingMode") && data.string("accountingMode") !in accountingModes) return false
            ReportedEvent.read(data) ?: return false
        }
        // A poll changes request ID but still locks the same native item. Every reporter acquires these keys in the same order.
        val ordered = events.sortedBy { e -> nativeItem(e.data)?.let { "native\u0000${it.endpoint}\u0000${it.kind}\u0000${it.item}" } ?: "request\u0000${e.requestId}" }
        return receiver.accept(events, ordered, postChat, postNative)
    }
}
