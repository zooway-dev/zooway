package org.zooway.control.dashboard.billing

import org.zooway.common.i18n.uiText
import org.zooway.control.accounts.store.ACTIVE_KEY
import org.zooway.control.billing.reports.CUSTOMER_BILLING_ROW
import org.zooway.control.billing.reports.historyWeeks
import org.zooway.control.billing.wallet.TEAM_CREDIT_TOTALS
import org.zooway.control.billing.wallet.keyBudgetUsed
import org.zooway.control.config.BillingDashboardSettings
import org.zooway.control.config.DeploymentTime
import org.zooway.control.http.HistoryWindow
import org.zooway.control.http.conflict
import org.zooway.control.http.forbidden
import org.zooway.control.http.unauthorized
import java.math.BigDecimal
import java.sql.Timestamp
import java.time.Instant
import java.util.UUID
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional

private data class Terms(val team: UUID, val mode: String, val credit: BigDecimal?, val creditCurrency: String,
    val wallet: BigDecimal?, val walletCurrency: String?, val budget: BigDecimal?, val budgetCurrency: String,
    val budgetPeriod: String, val expires: Long, val diagnostic: Boolean) {
    val currency: String? get() = when {
        mode == "PREPAID" -> walletCurrency ?: conflict(uiText("dashboard.noWallet"))
        credit != null -> creditCurrency
        budget != null -> budgetCurrency
        else -> null
    }
}

@Component
internal class KeyDashboardQuery(private val db: JdbcTemplate,
    settings: BillingDashboardSettings) {
    private val rates = DashboardRates(settings.usdRates)

    // Read primary authorization, the posting manifest and balances from one bounded, read-only snapshot.
    @Transactional(readOnly=true, isolation=Isolation.REPEATABLE_READ, timeout=5)
    fun read(key: UUID, revision: Long, usage: Boolean, start: String?, end: String?): Map<String,Any> {
        val now = Instant.now()
        val window = dashboardWindow(start,end,now.atZone(DeploymentTime.zone).toLocalDate())
        val terms = terms(key,revision)
        val spent = spending(key,terms.team,window)
        val nativeCurrency = terms.currency
        val currency = (spent.keys + listOfNotNull(nativeCurrency)).singleOrNull() ?: "USD"
        val dollars = spent.entries.fold(BigDecimal.ZERO) { sum, (cur, value) -> sum + rates.usd(cur,value) }
        // Require even a zero-usage wallet's configured rate: zero usage must not hide an unpriced currency.
        if (nativeCurrency != null) rates.usd(nativeCurrency,BigDecimal.ZERO)
        // USD is the exact shared display unit when the historical currencies and current wallet differ.
        val amount = if (currency == "USD") dollars else spent[currency] ?: BigDecimal.ZERO
        val native = spent.mapValues { it.value.toPlainString() }
        if (usage) return mapOf("object" to "list", "total_usage" to dollars.movePointRight(2),
            "currency" to currency,"total_amount" to amount.toPlainString(),"used_by_currency" to native)
        val available = available(key,terms,now)
        val dollarsAvailable = available?.let { rates.usd(requireNotNull(nativeCurrency),it) }
        val shownAvailable = if (currency == "USD") dollarsAvailable else available
        val limit = dollarsAvailable?.plus(dollars) ?: BigDecimal("100000000")
        return mapOf("object" to "billing_subscription","has_payment_method" to true,"access_until" to terms.expires,
            "hard_limit_usd" to limit,"soft_limit_usd" to limit,"system_hard_limit_usd" to limit,
            "unlimited" to (available == null),"currency" to currency,"available_balance" to (shownAvailable?.toPlainString() ?: "-1"),
            "original_balance_currency" to nativeCurrency.orEmpty(),"original_available_balance" to (available?.toPlainString() ?: "-1"),
            "total_used" to amount.toPlainString(),"used_by_currency" to native,"billing_mode" to terms.mode)
    }

    private fun terms(key: UUID, revision: Long): Terms {
        val terms = db.query("""SELECT t.id,t.billing_mode,nullif(t.credit_limit,-1),t.credit_currency,w.balance-w.reserved,
            w.currency,nullif(k.budget_limit,-1),k.budget_currency,k.budget_period,
            coalesce(floor(extract(epoch FROM nullif(k.expires_at,'infinity')))::bigint,0),k.diagnostic
            FROM account_api_key k JOIN account_team t ON t.id=k.team_id AND NOT t.deleted
            LEFT JOIN billing_wallet w ON w.team_id=t.id AND NOT w.deleted
            WHERE k.id=? AND k.revision=? AND k.expires_at>now() AND $ACTIVE_KEY""", { r,_ ->
            Terms(r.getObject(1,UUID::class.java),r.getString(2),r.getBigDecimal(3),r.getString(4),r.getBigDecimal(5),
                r.getString(6),r.getBigDecimal(7),r.getString(8),r.getString(9),r.getLong(10),r.getBoolean(11))
        },key,revision).singleOrNull() ?: unauthorized(uiText("dashboard.revoked"))
        if (terms.diagnostic) forbidden(uiText("dashboard.diagnostic"))
        return terms
    }

    private fun spending(key: UUID, team: UUID, window: HistoryWindow): Map<String,BigDecimal> {
        val weeks = db.historyWeeks(window)
        return db.query("""SELECT r.sale_currency,sum(r.sale_amount+coalesce((SELECT sum(a.amount) FROM billing_adjustment a
            WHERE a.request_id=r.request_id AND a.attempt_id='' AND NOT a.deleted),0)) FROM billing_request r
            WHERE r.key_id=? AND r.team_id=? AND r.ledger_week IN $weeks AND r.accepted_at>=? AND r.accepted_at<?
            AND NOT r.deleted AND r.sale_status='priced' AND r.sale_amount>=0 AND $CUSTOMER_BILLING_ROW GROUP BY r.sale_currency""",
            { r,_ -> r.getString(1) to r.getBigDecimal(2) },key,team,window.fromSql,window.toSql).toMap()
    }

    private fun available(key: UUID, t: Terms, now: Instant): BigDecimal? {
        val wallet = if (t.mode == "PREPAID") t.wallet else t.credit?.let { credit ->
            val used = db.queryForObject("""WITH credit_scope(team_id,currency) AS (VALUES (?::uuid,?::text)), $TEAM_CREDIT_TOTALS
                SELECT coalesce((SELECT used FROM team_credit_totals),0)""",BigDecimal::class.java,t.team,t.creditCurrency)!!
            credit - used
        }
        val cap = t.budget ?: return wallet
        if (t.budgetCurrency != t.currency) return BigDecimal.ZERO
        val remaining = cap - db.keyBudgetUsed(key,t.budgetPeriod,t.budgetCurrency,Timestamp.from(now))
        return wallet?.min(remaining) ?: remaining
    }
}
