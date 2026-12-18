package org.zooway.control.observability.ingest

import org.zooway.common.slots.SlotGrant
import org.zooway.control.slots.SlotRepo
import org.springframework.stereotype.Service
import org.springframework.transaction.support.TransactionTemplate

@Service
internal class ReportCommitManager(
    private val tx: TransactionTemplate, private val cursors: ReportSourceRepo, private val slots: SlotRepo,
) {
    fun fenced(grant: SlotGrant, receive: () -> ReportReceipt): ReportReceipt = requireNotNull(tx.execute {
        slots.checkWriter(grant)
        receive()
    })

    // A committed cursor, including a partial UTF-8 line, must survive a primary restart. Both
    // transactions around external I/O recheck the same locked range before changing any state.
    private fun locked(range: ReportRange, apply: (ReportSourceCursor) -> ReportReceipt?): ReportReceipt? = tx.execute {
        cursors.synchronousCommit()
        val source = cursors.lockSource(range.key, range.offset) ?: return@execute ReportReceipt(409, 0)
        cursors.checkRange(source, range.offset, range.end, range.digest) ?: apply(source)
    }

    fun reserve(range: ReportRange, prepare: (ReportSourceCursor) -> Unit): ReportReceipt? = locked(range) { source ->
        // A rejected range must never bind its bytes. First validate all events, including mixed archives and frames.
        prepare(source)
        cursors.reserve(source, range.end, range.digest)
        null
    }

    fun commit(range: ReportRange, reservedId: Long?, apply: (ByteArray) -> ReportChunk): ReportReceipt =
        requireNotNull(locked(range) { source ->
            if (reservedId != null && (source.id != reservedId || source.externalEnd != range.end ||
                    !source.externalDigest.contentEquals(range.digest))) return@locked ReportReceipt(409, source.confirmed)
            val batch = apply(source.pending)
            cursors.acknowledge(source, range.offset, range.end, range.digest, batch, range.observed)
        })

    fun project(sync: Boolean, apply: () -> Unit) = tx.executeWithoutResult {
        if (sync) cursors.synchronousCommit()
        apply()
    }
}
