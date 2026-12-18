package org.zooway.control.billing.mq

import org.zooway.common.billing.mq.BillingMqMessage
import org.zooway.common.observability.GatewayRequestId
import org.zooway.control.events.string
import java.time.Clock
import java.time.LocalDate
import java.time.ZoneOffset.UTC
import org.springframework.transaction.support.TransactionTemplate
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper

internal class BillingOutboxManager(
    private val repo: BillingOutboxRepo,
    private val tx: TransactionTemplate,
    private val mapper: ObjectMapper,
    private val acceptBatch: (List<JsonNode>) -> Boolean,
    val watermark: OutboxWatermark,
    private val retentionDays: Int,
    private val clock: Clock = Clock.systemUTC(),
) {
    fun refresh() {
        watermark.refresh(requireNotNull(tx.execute { repo.sample(watermark.freshFor) }))
    }

    fun enqueue(raw: ByteArray): Boolean {
        val event = mapper.receipt(raw)
        val m = BillingMqMessage.fromFields(raw,event.data::string)
        val today = LocalDate.now(clock)
        val origin = (GatewayRequestId.createdAt(m.requestId) ?: event.timestamp).atZone(UTC).toLocalDate()
        var addedDay: LocalDate? = null
        val accepted = tx.execute {
            repo.synchronousCommit()
            repo.lockPartition(m.partitionKey)
            val day = if (origin >= today.minusDays(retentionDays - 1L) && origin <= today.plusDays(3)) origin else
                repo.originalDay(m.eventId) ?: today
            val added = repo.insert(day, m, raw)
            if (added == 1) { addedDay = day; return@execute true }
            val prior = repo.prior(day, m.eventId)
            if (prior.first == m.digest && prior.second == m.partitionKey) return@execute true
            // The first payload may itself still be pending. Establish it before recording the competing business fact.
            if (!acceptBatch(listOf(mapper.receipt(prior.third).data,event.data))) throw InvalidReceipt("ledger_rejected")
            false
        } == true
        addedDay?.let { watermark.changed(it, 1) }
        return accepted
    }

    fun claim(token: String, timeoutMs: Long, limit: Int) = repo.claim(token, timeoutMs, limit)

    fun confirm(token: String, acknowledged: List<OutboxClaim>) {
        val counts = tx.execute {
            acknowledged.groupBy { it.day }.mapValues { (day, group) ->
                repo.confirm(day,group.map { it.seq }.toTypedArray(),token)
            }
        }.orEmpty()
        counts.forEach { (day,count) -> watermark.changed(day,-count.toLong()) }
    }
}
