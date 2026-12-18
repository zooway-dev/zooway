package org.zooway.control.billing.wallet

import org.zooway.control.billing.ledger.BillingLedgerRepo
import org.zooway.control.billing.ledger.NativeFacts
import org.zooway.control.billing.ledger.NativeItem
import org.zooway.control.billing.ledger.WalletHold
import org.zooway.control.events.string
import org.zooway.control.pricing.Charge
import org.zooway.control.pricing.prepaidMediaUsageExceeds
import java.time.Instant
import java.util.UUID

/** Called after the task and its last attempt have both transitioned to rejected in this transaction. */
internal fun rejectMediaWallet(ledger: BillingLedgerRepo, wallets: WalletRepo, request: UUID, ambiguous: Boolean, undeliveredPolicy: (String, Instant) -> String) {
    val hold = ledger.lockWalletHold(request.toString()) ?: return
    if (hold.mediaLimits == null || hold.state !in setOf("held", "review") || hold.nativeBillingId != null) return
    val accepted = requireNotNull(hold.acceptedAt)
    val reason = when {
        ambiguous -> "wallet_awaiting_confirmation"
        undeliveredPolicy(requireNotNull(hold.model), accepted) == "REVIEW" -> "review_undelivered"
        else -> "not_billable"
    }
    if (reason == "not_billable") releaseWalletHold(ledger, wallets, hold, "task_rejected")
    else walletReview(ledger, wallets, hold, reason, Charge(reason))
    ledger.bookRejectedTask(hold, accepted, reason)
}

/** The native item, its booked price and the original request's hold are in the same receipt transaction. */
internal fun settleMediaWallet(ledger: BillingLedgerRepo, wallets: WalletRepo, hold: WalletHold, key: NativeItem, facts: NativeFacts, sale: Charge,billWeek: java.time.LocalDate) {
    val id = facts.billingId
    val booked = ledger.mediaSaleStatus(id) ?: return
    val match = hold.mediaLimits != null && hold.team == facts.team && key.endpoint in hold.endpoints &&
        hold.model == facts.model && hold.api == facts.payload.string("api") && facts.accepted?.toEpochMilli() == hold.acceptedAt?.toEpochMilli()
    if (booked == "conflicting_records") {
        if (match && hold.state in setOf("held","review")) walletReview(ledger, wallets, hold, booked, sale)
        return
    }
    if (hold.nativeBillingId == id && hold.state == "settled") return
    val checked = when {
        !match -> walletReview(ledger, wallets, hold, "wallet_request_mismatch", sale)
        hold.nativeBillingId != null && hold.nativeBillingId != id -> Charge("wallet_multiple_native_items")
        else -> {
            if (hold.nativeBillingId == null) {
                ledger.bindMediaItem(id, hold.request)
            }
            if (booked != sale.status) return
            reconcileMediaCharge(ledger, wallets, hold,key,facts,sale,billWeek)
        }
    }
    if (checked.status != booked) {
        ledger.changeMediaSaleStatus(id, checked.status)
    }
}

private fun reconcileMediaCharge(ledger: BillingLedgerRepo, wallets: WalletRepo, hold: WalletHold, key: NativeItem, facts: NativeFacts, sale: Charge,billWeek: java.time.LocalDate): Charge {
    if (facts.notDispatched) {
        if (ledger.hasWalletDispatchEvidence(hold.request) || facts.delivery.string("delivery") == "delivered") {
            return walletReview(ledger, wallets, hold, "wallet_dispatch_conflict", sale)
        }
        releaseWalletHold(ledger, wallets, hold, "not_dispatched")
        return Charge("not_billable")
    }
    if (sale.status == "missing_usage" && hold.mediaLimits?.inference() != null && facts.delivery.string("delivery") == "delivered")
        return walletReview(ledger, wallets, hold, "missing_usage", sale)
    if (sale.status != "priced" && sale.status != "not_billable") return sale
    if (sale.status == "not_billable") {
        val taskEnded = key.taskId != null && facts.payload.string("taskStatus") in setOf("FAILED","CANCELED")
        val status = facts.payload.path("httpStatus").asInt()
        val confirmed = facts.rank == 2 || (facts.payload.string("reason") == "upstream_error" &&
            status in 400..499 && status != 408 && status != 409)
        if (!taskEnded && !confirmed) return Charge("wallet_awaiting_confirmation")
    }
    val limits = requireNotNull(hold.mediaLimits)
    val target = limits.target()
    val providerModel = facts.payload.string("providerModel")
    val outboundModel = facts.payload.string("outboundModel")
    if (target == null || facts.provider == null || providerModel == null || outboundModel == null) {
        return walletReview(ledger, wallets, hold, "wallet_missing_provider_target", sale)
    }
    if (facts.provider != target.providerId() || providerModel != target.providerModel() || outboundModel != target.outboundModel()) {
        return walletReview(ledger, wallets, hold, "wallet_provider_target_mismatch", sale)
    }
    if (sale.status == "not_billable") {
        releaseWalletHold(ledger, wallets, hold, "not_billable")
        return sale
    }
    if (prepaidMediaUsageExceeds(facts.payload, requireNotNull(hold.api), limits)) {
        return walletReview(ledger, wallets, hold, "wallet_quantity_above_limit", sale)
    }
    return captureWallet(ledger, wallets, hold,sale,facts.billingId,billWeek=billWeek)
}
