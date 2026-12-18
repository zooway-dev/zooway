package org.zooway.common.observability.reporting

import org.zooway.common.billing.NativeUsageItem
import org.zooway.common.config.LogReportingSettings.Companion.MAX_BILLING_SHARDS
import org.zooway.common.billing.mq.BillingMqMessage
import org.zooway.common.billing.mq.BillingMqNode
import org.slf4j.LoggerFactory

object BillingShards {
    private val logger = LoggerFactory.getLogger("org.zooway.events.billing")
    internal const val ROUTE = "billingRouteHash"
    private val stems = (0 until MAX_BILLING_SHARDS).map { "billing-$it" }
    private val byStem = stems.withIndex().associate { it.value to it.index }
    internal fun shard(stem: String): Int? = byStem[stem]
    fun isBilling(stem: String): Boolean = stem == "billing" || stem in byStem

    /** A retired physical lane has exactly one active sender, even after reducing the configured count. */
    internal fun stemsFor(lane: Int, count: Int): Set<String> = buildSet {
        if (lane == 0) add("billing")
        for (i in lane until MAX_BILLING_SHARDS step count) add(stems[i])
    }

    internal fun route(event: Map<String, Any?>): Int {
        val lease = event["prepaidLeaseId"]?.toString()
        if (!lease.isNullOrBlank()) return lease.hashCode()
        val kind = event["event"] as? String
        if (kind in NativeUsageItem.events) {
            val item = NativeUsageItem.identify(kind, event["endpointId"] as? String, event["attemptId"] as? String,
                event["api"] as? String, event["upstreamResponseId"] as? String, event["nativeTaskId"] as? String)
            if (item != null) return item.hashCode()
        }
        return event.getValue("requestId").toString().hashCode()
    }

    val localWriterActive: Boolean get() = LocalBillingSpool.active.get() != null

    fun reserve(records: Int): BillingReservation? {
        val spool = LocalBillingSpool.active.get() ?: return null
        spool.acquire(records)
        return BillingReservation(spool, records)
    }

    fun reserveStream(): BillingStream? {
        val spool = LocalBillingSpool.active.get() ?: return null
        spool.acquire(1)
        return BillingStream(spool) { event, writer -> spool.write(route(event), writer.writeValueAsString(event)) }
    }

    fun write(event: Map<String, Any?>, writer: tools.jackson.databind.ObjectWriter, reservation: BillingReservation? = null) {
        val mq = BillingMqNode.active
        if (mq != null) {
            mq.write(BillingMqMessage.queued(event, writer))
            return
        }
        // Some callers reuse their event map for tracing as soon as this method returns.
        val json = writer.writeValueAsString(event)
        if (reservation != null) reservation.submit(route(event), json)
        else {
            check(LocalBillingSpool.active.get() == null) { "Local billing receipt has no reservation" }
            write(event, json)
        }
    }

    internal fun write(event: Map<String, Any?>, json: String) =
        logger.atInfo().addKeyValue(ROUTE, route(event)).log(json)
}
