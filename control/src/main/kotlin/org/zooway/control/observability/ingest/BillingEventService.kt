package org.zooway.control.observability.ingest

import org.zooway.control.billing.ledger.NativeItem
import org.zooway.control.billing.ledger.nativeEvents
import org.zooway.control.billing.ledger.nativeItem
import org.zooway.control.events.ReportedEvent
import org.zooway.control.events.string
import org.zooway.control.tasks.MediaBatchRepo
import org.zooway.control.tasks.TaskReceiptRepo
import org.zooway.control.tasks.store.AsyncTaskQuery
import org.zooway.control.tasks.store.AsyncTaskRepo
import org.springframework.stereotype.Service
import tools.jackson.databind.node.ObjectNode

@Service
internal class BillingEventService(
    private val receipts: BillingReceiptManager,
    private val tasks: TaskReceiptRepo,
    private val batches: MediaBatchRepo,
    private val resources: AsyncTaskRepo,
    private val owners: AsyncTaskQuery,
    private val usage: ReportSummaryManager,
) {
    /** A completed file already has the owned identity and counts inside the collection transaction. */
    fun batchUsage(event: ObjectNode) = usage.storeUsage(listOf(event))

    fun accept(
        events: List<ReportedEvent>, ordered: List<ReportedEvent>,
        postChat: (List<ReportedEvent>) -> List<ReportedEvent>,
        postNative: (NativeItem, ReportedEvent) -> Unit,
    ) = receipts.accept(events, ordered, postChat) { event ->
        when (event.kind) {
                "batch_task_accepted" -> tasks.batch(event)
                "media_create_trace" -> tasks.trace(event)
                in nativeEvents -> acceptNative(event, postNative)
                else -> false
            }
    }

    private fun acceptNative(event: ReportedEvent, postNative: (NativeItem, ReportedEvent) -> Unit): Boolean {
        val data = event.data
        val item = nativeItem(data) ?: return false
        val task = item.taskId?.let { tasks.media(event, item.endpoint, it) }
        val owner = item.taskId?.let { taskId ->
            owners.reportedMediaOwner(item.endpoint, taskId, data.path("teamId").asString(""))
        }
        val batchMode = if (data.path("mediaBatchItem").asBoolean(false)) batches.mediaItemReceipt(event) else null
        val mode = owner?.get("accounting_mode")?.toString() ?: batchMode ?: data.string("accountingMode") ?: "full"
        if (mode != "full") {
            if (batchMode == "usage-only" || mode=="usage-only" && event.kind=="native_delivery") usage.storeUsage(listOf(data))
            if (task != null && owner != null) {
                if (mode == "usage-only") {
                    val meter = (data as ObjectNode).deepCopy()
                        .put("originalTaskMeter",true).put("requestId",owner["submission_request_id"].toString())
                        .put("attemptId",owner["submission_attempt_id"].toString()).put("keyId",owner["concurrency_key_id"].toString())
                    usage.storeUsage(listOf(meter), taskAdmissionMs = owner.getValue("created_at_ms") as Long)
                }
                resources.markMediaMeterCollected(task)
            }
            return true
        }
        postNative(item, event)
        if (task != null) tasks.confirm(task,item.endpoint,requireNotNull(item.taskId))
        return true
    }
}
