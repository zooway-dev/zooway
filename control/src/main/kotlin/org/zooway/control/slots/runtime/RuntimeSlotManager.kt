package org.zooway.control.slots.runtime

import org.zooway.common.slots.SlotBoot
import org.zooway.common.slots.SlotFile
import org.zooway.common.slots.SlotGrant
import org.zooway.common.slots.SlotManifest
import org.zooway.control.http.conflict
import org.zooway.control.observability.ingest.ReportSourceRepo
import org.zooway.control.slots.SlotRepo
import org.zooway.control.slots.slotRejected
import org.springframework.stereotype.Service
import org.springframework.transaction.support.TransactionTemplate
import tools.jackson.databind.ObjectMapper

@Service
internal class RuntimeSlotManager(
    private val slots: SlotRepo, private val cursors: ReportSourceRepo,
    private val tx: TransactionTemplate, private val mapper: ObjectMapper,
) {
    /** Acknowledged epochs must survive a primary restart even when the connection defaults to asynchronous commits. */
    private fun <T> durable(action: () -> T): T? = tx.execute {
        cursors.synchronousCommit()
        action()
    }

    fun acquire(b: SlotBoot, count: Int, ttl: Long, grace: Long, archiveMs: Long): SlotGrant? = durable {
        val (start, size) = slots.lockPool(b, count)
        if (size != count) conflict("Slot count differs from the existing deployment pool")
        val previous = slots.lockWriter(b, ttl)
        if (previous != null) {
            if (previous.podUid != b.podUid) slotRejected()
            return@durable renew(previous, ttl, grace)
        }
        slots.assignWriter(b, start, count, ttl, archiveMs)
    }

    fun bound(g: SlotGrant) = durable {
        if (g.kind != "writer") slotRejected()
        slots.lock(g)
        slots.bind(g)
    }

    fun renew(g: SlotGrant, ttl: Long, grace: Long): SlotGrant = requireNotNull(durable {
        slots.lock(g)
        slots.renew(g, ttl)
        g.copy(ttlMs = ttl, tailReady = g.kind != "writer" && slots.tailReady(g, grace))
    })

    fun claim(b: SlotBoot, ttl: Long, grace: Long, archiveMs: Long): SlotGrant? = durable {
        slots.claimRecovery(b, ttl, grace, archiveMs) ?: slots.claimAudit(b, ttl, archiveMs)
    }

    fun prepare(input: SlotManifest, grace: Long) = durable {
        val g = input.grant
        slots.lock(g)
        if (g.kind == "recovery" && !slots.tailReady(g, grace)) {
            val uid = slots.currentPod(g)
            if (input.terminatedPodUid.isEmpty() || input.terminatedPodUid != uid) slotRejected()
        }
        val prior = slots.priorManifest(g)
        val submitted = input.files.associateBy { it.name to it.segment }
        for (old in prior) {
            val current = submitted[old.name to old.segment] ?: conflict("Previously declared slot file missing")
            if (current.length < old.length || current.complete < old.complete || current.length == old.length && current.sha256 != old.sha256)
                conflict("Previously declared slot file changed")
        }
        checkReceipts(g,input.files)
        slots.observe(g, input.files)
        val json = mapper.writeValueAsString(input.files)
        if (g.kind == "audit") slots.updateManifest(g, json)
        else slots.prepareWriter(g, json)
    }

    private fun checkReceipts(g: SlotGrant, files: List<SlotFile>) {
        require(files.distinctBy { it.name to it.segment }.size == files.size)
        for (f in files) {
            if (f.complete == 0L) continue
            val ack = cursors.confirmedBillingOffset(g.pool.role, g.instance(), f.segment)
            if (ack == null || ack < f.complete) conflict("Unconfirmed slot segment ${f.name}")
        }
        val pending = cursors.pendingBilling(g.pool.role, g.instance())
        for ((segment,confirmed,observed) in pending) {
            // A live HEAD can announce an incomplete line. Only its separately retained snapshot can discharge this backlog.
            val f = files.firstOrNull { it.segment == segment && it.complete == confirmed && it.length >= observed }
                ?: conflict("Slot billing backlog is outstanding")
            if (f.complete == f.length) conflict("Slot segment is incomplete")
            cursors.clearPendingBilling(g.pool.role, g.instance(), segment)
        }
    }

    fun finish(input: SlotManifest, auditDelay: Long) = durable<Unit> {
        val g = input.grant
        slots.lock(g)
        val json = mapper.writeValueAsString(input.files)
        val terminal = input.directoryClean && (g.kind == "writer" ||
            input.terminatedPodUid.isNotEmpty() && input.terminatedPodUid == slots.holder(g))
        if (g.kind == "audit") {
            slots.finishAudit(g, json, g.purge && input.directoryClean, terminal, auditDelay)
            return@durable
        }
        checkReceipts(g, input.files)
        slots.finishWriter(g, json, terminal, auditDelay)
        slots.clearWriter(g)
    }
}
