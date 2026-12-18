package org.zooway.control.observability.ingest

import org.zooway.common.slots.SlotGrant
import org.zooway.control.observability.sha256
import org.springframework.stereotype.Service
import tools.jackson.databind.node.ObjectNode

@Service
internal class ReportCommitService(
    private val transactions: ReportCommitManager,
    private val cursors: ReportSourceRepo,
    private val requests: ReportSummaryManager,
) {
    fun receive(role: String, instance: String, stream: String, segment: String, offset: Long, body: ByteArray?,
                observed: Long?, fence: String?, external: Boolean, decode: (ByteArray) -> DecodedReport): ReportReceipt {
        fun receiveBytes(): ReportReceipt {
            val key = arrayOf(role, instance, stream, segment)
            if (body == null) return cursors.offset(key, observed)
            val range = ReportRange(key, offset, Math.addExact(offset, body.size.toLong()), sha256(body), observed)
            if (external && body.isNotEmpty()) return publish(range, decode)
            // Parsing, billing, task receipts and the acknowledged cursor share one transaction.
            return transactions.commit(range, null) { pending -> decode(pending).chunk }
        }

        if (!org.zooway.control.slots.slotSource(instance)) {
            if (fence != null) return ReportReceipt(403)
            return receiveBytes()
        }
        val grant = SlotGrant.parse(instance, fence) ?: return ReportReceipt(403)
        if (grant.pool.role != role || stream != "billing") return ReportReceipt(403)
        return transactions.fenced(grant, ::receiveBytes)
    }

    private fun publish(range: ReportRange, decode: (ByteArray) -> DecodedReport): ReportReceipt {
        lateinit var source: ReportSourceCursor
        lateinit var decoded: DecodedReport
        transactions.reserve(range) {
            source = it
            decoded = decode(it.pending)
        }?.let { return it }
        // Never hold the range lock or a PG connection across the external publish.
        val writes = decoded.external
        val batch = decoded.chunk.copy(expired = decoded.chunk.expired + (writes?.publish?.invoke() ?: 0))
        return transactions.commit(range, source.id) {
            writes?.project?.invoke()
            batch
        }
    }

    fun prepareTrace(events: List<ObjectNode>) = requests.prepare(events, externalTrace = true)

    fun projectCollected(events: List<ObjectNode>) = transactions.project(sync = true) {
        requests.store(events, externalTrace = true)
    }

    fun storeTrace(events: List<ObjectNode>) = requests.store(events, externalTrace = false)

    fun storeUsage(events: List<ObjectNode>, finishes: List<ObjectNode>) = requests.storeUsage(events, finishes)

    fun projectMessages(apply: () -> Unit) = transactions.project(sync = false, apply)
}
