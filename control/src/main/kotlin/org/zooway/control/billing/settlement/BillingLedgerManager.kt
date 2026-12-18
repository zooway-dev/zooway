package org.zooway.control.billing.settlement

import org.zooway.control.accounts.store.TeamRepo
import org.zooway.control.audit.OperatorAuditRepo
import org.zooway.control.billing.Adjustment
import org.zooway.control.billing.ledger.BillingAdjustmentRepo
import org.zooway.control.billing.ledger.BillingLedgerRepo
import org.zooway.control.billing.requireFinancialWrites
import org.zooway.control.billing.wallet.WalletRepo
import org.zooway.control.http.badInput
import org.zooway.control.http.missing
import java.time.LocalDate
import java.util.UUID
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionTemplate

@Component
internal class BillingLedgerManager(
    private val tx: TransactionTemplate,
    private val teams: TeamRepo,
    private val ledger: BillingLedgerRepo,
    private val wallets: WalletRepo,
    private val adjustments: BillingAdjustmentRepo,
    private val audit: OperatorAuditRepo,
) {
    fun recheck(request: String, native: (String) -> Boolean, chat: (String, LocalDate) -> Unit) {
        tx.executeWithoutResult {
            val week = ledger.checkKnownBillingRequest(request)
            if (native(request)) return@executeWithoutResult
            if (!ledger.lockBillingRequest(request, week)) missing()
            chat(request, requireNotNull(week))
        }
    }

    fun adjust(requestId: String, id: UUID, input: Adjustment, actor: UUID) {
        requireFinancialWrites()
        val reason = input.reason.trim()
        val value = input.amount.stripTrailingZeros()
        if (reason.length !in 1..1000 || value.signum() == 0 || value.scale() > 36 || value.precision().toLong() - value.scale() > 30) {
            badInput("Expected a reason and a nonzero decimal adjustment")
        }
        tx.executeWithoutResult {
            ledger.checkKnownBillingRequest(requestId)
            val charges = if (input.attemptId == null) {
                teams.lockCreditForAdjustment(requestId)
                adjustments.saleCurrency(requestId)
            } else {
                adjustments.purchaseCurrency(requestId, input.attemptId)
            }
            val charge = charges.singleOrNull()?.takeIf { it.first == input.currency }
                ?: badInput("Adjustment requires an existing charge in the same currency")
            val added = adjustments.record(id, requestId, input, reason, actor)
            if (added == 1 && input.attemptId == null) wallets.postWalletAdjustment(requestId, id, input, actor)
            audit.auditChange("billing.adjusted", "billing_adjustment", id, charge.second, summary = mapOf("billingRequestId" to requestId,
                "amount" to value.toPlainString(), "currency" to input.currency, "applied" to (added == 1)))
        }
    }
}
