package org.zooway.control.billing.lease

import org.zooway.common.billing.PrepaidLease
import org.zooway.control.billing.ledger.BillingLedgerRepo
import org.zooway.control.billing.wallet.ClosingLease
import org.zooway.control.billing.wallet.WalletRepo
import org.zooway.control.http.badInput
import org.zooway.control.http.conflict
import org.zooway.control.slots.slotHolder
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionTemplate

@Component
internal class LeaseReturnManager(
    private val tx: TransactionTemplate,
    private val wallets: WalletRepo,
    private val ledger: BillingLedgerRepo,
) {
    fun close(week: LocalDate, ids: List<UUID>, holder: String, epoch: Long, unusedById: Map<UUID, BigDecimal>,
              input: PrepaidLease.Heartbeat) {
        tx.executeWithoutResult {
            wallets.checkLeaseSlot(holder, epoch, input.slotFence())
            closeLocked(week, ids, holder, epoch, unusedById)
        }
    }

    fun recalls(holder: String, epoch: Long, input: PrepaidLease.Heartbeat): List<UUID?> {
        if (!slotHolder(holder) && epoch == 0L && input.slotFence().isNullOrEmpty()) {
            return wallets.recalledLeases(holder, epoch)
        }
        return requireNotNull(tx.execute {
            wallets.checkLeaseSlot(holder, epoch, input.slotFence())
            wallets.recalledLeases(holder, epoch)
        })
    }

    private fun closeLocked(week: LocalDate, ids: List<UUID>, holder: String, epoch: Long, unusedById: Map<UUID, BigDecimal>) {
        // Acquire all affected leases by ID before touching any wallet, as in terminal receipt batches.
        val locked = wallets.lockReturningLeases(week, holder, epoch, ids)
        if (locked.size != ids.size) {
            ledger.requireOpenBillingWeek(week)
            badInput("Unknown lease for this Gateway")
        }
        val releases = mutableListOf<Array<Any>>()
        wallets.collectInReceipt(emptySet())
        for (lease in locked) {
            val unused = unusedById.getValue(lease.id)
            if (lease.returned.signum() >= 0) {
                if (lease.returned.compareTo(unused) != 0) conflict("Contradictory final unused lease amount")
                continue
            }
            if (unused > lease.returnable) conflict("Returned lease amount includes an admitted request")
            val release = if (lease.forced) BigDecimal.ZERO else unused
            releases.add(arrayOf(unused, release, week, lease.id))
            if (release.signum() > 0) wallets.postLeaseRelease(lease.team, release)
        }
        if (releases.isNotEmpty()) wallets.returnLeases(releases)
    }

    fun expire(): List<ClosingLease> = tx.execute {
        // Control may have been down across a week boundary. Search all online recovery indexes.
        // Concurrent collectors skip locked rows. The update and the wallet release commit together.
        val due = wallets.lockExpiredLeases()
        if (due.isNotEmpty()) {
            wallets.forceLeaseRelease(due)
            wallets.collectInReceipt(emptySet())
            for (lease in due) wallets.postLeaseRelease(lease.team, lease.remaining)
        }
        due
    }.orEmpty()
}
