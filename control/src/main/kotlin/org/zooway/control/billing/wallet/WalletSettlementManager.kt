package org.zooway.control.billing.wallet

import org.zooway.control.billing.ledger.BillingLedgerRepo
import org.zooway.control.billing.ledger.HoldRelease
import org.zooway.control.billing.ledger.ReceiptHoldChanges
import org.zooway.control.billing.ledger.WalletHold
import org.zooway.control.events.string
import org.zooway.control.pricing.Charge
import java.time.Instant
import java.util.UUID
import tools.jackson.databind.JsonNode

internal fun releaseWalletHold(ledger: BillingLedgerRepo, wallets: WalletRepo, hold: WalletHold, reason: String, changes: ReceiptHoldChanges? = null) {
    val release = HoldRelease(hold.request,reason,hold.week)
    if (changes == null) wallets.postReleased(ledger.releaseHolds(listOf(release))) else changes.releases.add(release)
}

internal fun reconcileWallet(ledger: BillingLedgerRepo, wallets: WalletRepo, hold: WalletHold, charge: Charge, outcome: JsonNode,
                                         team: UUID?, model: String?, accepted: Instant?, waiverConfirmed: Boolean, closeWithSale: Boolean,
                                         changes: ReceiptHoldChanges, dispatched: Boolean): Charge {
    if (hold.state == "settled") return charge
    if (hold.acceptedAt != null && (team != hold.team || model != hold.model || accepted != hold.acceptedAt)) {
        return walletReview(ledger, wallets, hold, "wallet_request_mismatch", charge,changes)
    }
    if (outcome.get("dispatched")?.takeIf { it.isBoolean }?.booleanValue() == false) {
        if (outcome.string("delivery") == "delivered" || dispatched) {
            return walletReview(ledger, wallets, hold, "wallet_dispatch_conflict", charge,changes)
        }
        releaseWalletHold(ledger, wallets, hold, "not_dispatched",changes)
        return Charge("not_billable")
    }
    if (charge.status == "not_billable") {
        if (hold.state == "released") return charge
        if (waiverConfirmed) {
            releaseWalletHold(ledger, wallets, hold, "not_billable",changes)
            return charge
        }
        return Charge("wallet_awaiting_confirmation")
    }
    return captureWallet(ledger, wallets, hold, charge, hold.request, closeWithSale,changes=changes)
}

internal fun captureWallet(ledger: BillingLedgerRepo, wallets: WalletRepo, hold: WalletHold, charge: Charge, billingId: String, closeWithSale: Boolean = false,billWeek: java.time.LocalDate = hold.week,
                                        changes: ReceiptHoldChanges? = null): Charge {
    if (hold.state == "settled") return charge
    if (charge.status.startsWith("wallet_")) return walletReview(ledger, wallets, hold, charge.status, charge,changes)
    if (charge.status != "priced" || charge.amount == null) return charge
    val reason = when {
        hold.state == "released" -> "wallet_charge_after_release"
        charge.currency != hold.currency -> "wallet_currency_mismatch"
        charge.amount > hold.amount -> "wallet_above_reservation"
        else -> null
    }
    if (reason != null) return walletReview(ledger, wallets, hold, reason, charge,changes)
    // Only this request's funds can be consumed. Other admitted requests keep their complete reservations.

    if (hold.walletBacked || hold.leaseQuoteAt != null) {
        if (!wallets.postSale(hold, billWeek, billingId, charge.amount))
            return walletReview(ledger, wallets, hold, "wallet_lease_late_insufficient", charge, changes)
    }
    if (!closeWithSale) ledger.markHoldSettled(hold.request)
    return charge
}

internal fun walletReview(ledger: BillingLedgerRepo, wallets: WalletRepo, hold: WalletHold, reason: String, charge: Charge, changes: ReceiptHoldChanges? = null): Charge {
    val writes = changes ?: ReceiptHoldChanges()
    writes.reviews.add(listOf(hold.week,hold.request,reason,charge.amount ?: -1,charge.currency.orEmpty()))
    if (changes == null) wallets.postReleased(ledger.writeHoldChanges(writes))
    return Charge(reason, charge.currency, detail = charge.detail)
}
