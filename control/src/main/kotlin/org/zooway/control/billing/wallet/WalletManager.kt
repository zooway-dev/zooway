package org.zooway.control.billing.wallet

import org.zooway.common.i18n.uiText
import org.zooway.control.accounts.store.TeamRepo
import org.zooway.control.audit.OperatorAuditRepo
import org.zooway.control.billing.ledger.BillingLedgerRepo
import org.zooway.control.http.badInput
import org.zooway.control.http.conflict
import org.zooway.control.http.missing
import java.math.BigDecimal
import java.util.UUID
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionTemplate

internal fun TransactionTemplate.configureWallet(
    teams: TeamRepo, wallets: WalletRepo, audit: OperatorAuditRepo,
    team: UUID, mode: String?, currency: String? = null, creditLimit: BigDecimal? = null,
    prepaidReserveMode: String? = null, newTeam: Boolean = false,
) {
    if (prepaidReserveMode != null && prepaidReserveMode !in setOf("strict","inherit")) badInput("Expected prepaidReserveMode strict or inherit")
    if (mode != null && mode !in setOf("PREPAID", "POSTPAID")) badInput("Expected billingMode PREPAID or POSTPAID")
    val cap = creditLimit?.takeUnless { it.compareTo(BigDecimal.ONE.negate()) == 0 }
    if (cap != null && (cap.signum()<0 || cap.scale()>36 || cap.precision()-cap.scale()>30))
        badInput("Expected a nonnegative credit limit, or -1 to remove it")
    if (currency != null && (currency.length != 3 || currency.any { it !in 'A'..'Z' })) badInput("Expected a three-letter uppercase currency")
    executeWithoutResult {
        val previous = teams.lockBillingTerms(team) ?: missing()
        if (previous["internal_use"] == true) conflict(uiText("team.internalTerms"))
        val billingMode = mode ?: previous["billing_mode"] as String
        val previousCurrency = previous["credit_currency"] as String?
        val creditCurrency = if (cap != null) currency ?: previousCurrency else null
        if (cap != null && (billingMode != "POSTPAID" || creditCurrency == null)) badInput("Specify the postpaid credit settlement currency")
        if (cap != null && previousCurrency != null && creditCurrency != previousCurrency) conflict("This team already has a credit settlement currency")
        if (cap != null && previousCurrency == null) {
            val otherExposure = wallets.hasOtherExposure(team, requireNotNull(creditCurrency))
            if (otherExposure == true) conflict("Settle outstanding credit in other currencies before setting this limit")
        }
        val changedAt = teams.applyBillingTerms(team, billingMode, creditLimit, creditCurrency, prepaidReserveMode,
            newTeam || previous["billing_mode"] != billingMode)
        if (!newTeam) {
            val before = previous.getValue("credit_limit") as BigDecimal
            val changed = creditLimit != null && before.compareTo(creditLimit) != 0
            audit.auditChange("wallet.terms_updated", "team", team, team, summary = mapOf(
                "billingMode" to billingMode, "currency" to (if (creditLimit == null) currency else creditCurrency ?: previousCurrency),
                "creditLimit" to creditLimit?.toPlainString(),
                "previousCreditLimit" to if (creditLimit != null) before.toPlainString() else null,
                "creditChangedAt" to if (changed) changedAt.toString() else null,
                "prepaidReserveMode" to prepaidReserveMode).filterValues { it != null })
        }
        if (billingMode == "POSTPAID") return@executeWithoutResult
        wallets.openWallet(team, currency)
        val actual = wallets.view(team).currency ?: conflict("This wallet is archived")
        if (currency != null && actual != currency) conflict("This team already settles in another currency")
    }
}

@Component
internal class WalletManager(
    private val tx: TransactionTemplate,
    private val teams: TeamRepo,
    private val wallets: WalletRepo,
    private val ledger: BillingLedgerRepo,
    private val audit: OperatorAuditRepo,
) {
    fun configure(team: UUID, mode: String?, currency: String?, creditLimit: BigDecimal?,
                  prepaidReserveMode: String?, newTeam: Boolean) {
        tx.configureWallet(teams, wallets, audit, team, mode, currency, creditLimit, prepaidReserveMode, newTeam)
    }

    fun creditReceipt(team: UUID, reference: UUID, input: WalletFunding, actor: UUID, reason: String) {
        tx.executeWithoutResult {
            val terms = teams.lockReceiptCurrency(team) ?: missing()
            if (terms["internal_use"] == true) conflict(uiText("team.internalTerms"))
            if (input.currency.length != 3 || input.currency.any { it !in 'A'..'Z' }) badInput("Invalid receipt currency")
            if (terms["credit_currency"] != null && input.currency != terms["credit_currency"])
                badInput("Receipt must match the credit currency")
            val added = ledger.bookCreditReceipt(team, reference, input.currency, input.amount, reason, actor)
            audit.auditChange("wallet.credit_receipt_booked", "credit_receipt", reference, team, summary = mapOf(
                "amount" to input.amount.toPlainString(), "currency" to input.currency, "applied" to (added == 1)))
        }
    }

    fun bookFunding(team: UUID, kind: String, entry: UUID, input: WalletFunding, actor: UUID?, reason: String, amount: BigDecimal) {
        tx.executeWithoutResult {
            if (wallets.view(team).currency != input.currency) badInput("Funding must use the team's prepaid currency")
            val added = wallets.bookFunding(team, kind, entry, amount, reason, actor)
            if (actor != null) audit.auditChange("wallet.funding_booked", "wallet_entry", entry, team, summary = mapOf(
                "amount" to amount.toPlainString(), "currency" to input.currency, "applied" to (added == 1)))
        }
    }
}
