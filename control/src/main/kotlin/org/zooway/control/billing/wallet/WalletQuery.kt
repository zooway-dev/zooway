package org.zooway.control.billing.wallet

import org.zooway.control.batch.manifest.batchFileTotals
import org.zooway.control.billing.task.quotedBatchFile
import org.zooway.control.config.DeploymentTime
import org.zooway.control.http.missing
import java.math.BigDecimal
import java.sql.Timestamp
import java.util.UUID
import org.springframework.http.HttpStatus
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Repository
import org.springframework.web.server.ResponseStatusException

private const val ADJUSTED_SALE = """r.sale_amount + coalesce((SELECT sum(a.amount) FROM billing_adjustment a
    WHERE a.request_id=r.request_id AND a.attempt_id='' AND NOT a.deleted), 0)"""

/** budget_scope(key_id, period, currency, at_time) contains the locked admission Key or the visible listing. */
internal const val KEY_BUDGET_TOTALS = """
    budget_starts AS (
        SELECT key_id,currency,zone,date_trunc(CASE period WHEN 'daily' THEN 'day' ELSE 'month' END,
            at_time AT TIME ZONE zone) AS local_start,
            CASE period WHEN 'daily' THEN interval '1 day' ELSE interval '1 month' END AS length
            FROM budget_scope CROSS JOIN (VALUES (?::text)) clock(zone)
    ), budget_windows AS (
        SELECT key_id,currency,local_start AT TIME ZONE zone AS start_at,
            (local_start + length) AT TIME ZONE zone AS end_at FROM budget_starts
    ), key_budget_totals AS (
        SELECT key_id,sum(amount) AS used FROM (
            SELECT h.hold_key_id AS key_id,h.hold_amount AS amount FROM budget_windows b JOIN billing_request h
                ON h.hold_key_id=b.key_id AND h.hold_currency=b.currency AND h.hold_accepted_at>=b.start_at AND h.hold_accepted_at<b.end_at
                WHERE h.hold_state IN ('held','review') AND NOT h.deleted AND NOT h.hold_deleted
            UNION ALL
            SELECT r.key_id,$ADJUSTED_SALE FROM budget_windows b JOIN billing_request r
                ON r.key_id=b.key_id AND r.sale_currency=b.currency AND r.accepted_at>=b.start_at AND r.accepted_at<b.end_at
                WHERE r.sale_amount>=0 AND NOT r.deleted
        ) entries GROUP BY key_id
    )"""

internal fun JdbcTemplate.keyBudgetUsed(key: UUID, period: String, currency: String, at: Timestamp): BigDecimal =
    queryForObject("""WITH budget_scope(key_id,period,currency,at_time) AS (VALUES (?::uuid,?::text,?::text,?::timestamptz)),
        $KEY_BUDGET_TOTALS SELECT coalesce((SELECT used FROM key_budget_totals),0)""",
        BigDecimal::class.java, key, period, currency, at, DeploymentTime.postgresZone)!!

/** credit_scope(team_id,currency) contains the teams and currencies whose unpaid exposure is being checked. */
internal const val TEAM_CREDIT_TOTALS = """
    team_credit_totals AS (
        SELECT team_id,currency,sum(amount) AS used FROM (
            SELECT s.team_id,s.currency,h.hold_amount AS amount FROM credit_scope s JOIN billing_request h
                ON h.hold_team_id=s.team_id AND h.hold_currency=s.currency
                WHERE NOT h.hold_wallet_backed AND h.hold_state IN ('held','review') AND NOT h.deleted AND NOT h.hold_deleted
            UNION ALL
            SELECT s.team_id,s.currency,$ADJUSTED_SALE FROM credit_scope s JOIN billing_request r
                ON r.team_id=s.team_id AND r.sale_currency=s.currency
                WHERE r.sale_amount>=0 AND NOT r.deleted AND NOT EXISTS (
                    SELECT FROM billing_wallet_entry e WHERE e.team_id=s.team_id AND e.kind='sale' AND e.reference=r.request_id AND NOT e.deleted)
            UNION ALL
            SELECT s.team_id,s.currency,a.amount FROM credit_scope s JOIN billing_archived_receivable a
                ON a.team_id=s.team_id AND a.currency=s.currency WHERE NOT a.deleted
            UNION ALL
            SELECT s.team_id,s.currency,-c.amount FROM credit_scope s JOIN billing_credit_receipt c
                ON c.team_id=s.team_id AND c.currency=s.currency WHERE NOT c.deleted
        ) entries GROUP BY team_id,currency
    )"""

internal fun JdbcTemplate.walletView(team: UUID): WalletView = query("""WITH wallet_team AS (
        SELECT id,billing_mode,credit_limit,credit_currency,prepaid_reserve_mode FROM account_team WHERE id=? AND NOT deleted
    ), credit_scope(team_id,currency) AS (
        SELECT id,credit_currency FROM wallet_team WHERE billing_mode='POSTPAID' AND credit_limit>=0
    ), $TEAM_CREDIT_TOTALS
    SELECT t.billing_mode,w.currency,w.balance,w.reserved,w.balance-w.reserved,
    CASE WHEN t.billing_mode='POSTPAID' THEN nullif(t.credit_limit,-1) END, nullif(t.credit_currency,''),
    CASE WHEN t.billing_mode='POSTPAID' AND t.credit_limit>=0 THEN coalesce(c.used,0) END, t.prepaid_reserve_mode
    FROM wallet_team t LEFT JOIN billing_wallet w ON w.team_id=t.id AND NOT w.deleted
    LEFT JOIN team_credit_totals c ON c.team_id=t.id AND c.currency=t.credit_currency""", { r, _ ->
    WalletView(r.getString(1), r.getString(2), r.getBigDecimal(3), r.getBigDecimal(4), r.getBigDecimal(5),r.getBigDecimal(6),r.getString(7),r.getBigDecimal(8),r.getString(9))
}, team).singleOrNull() ?: missing()

internal fun JdbcTemplate.hasOtherExposure(team: UUID, creditCurrency: String) =
    queryForObject("""WITH credit_scope(team_id,currency) AS (
        SELECT team_id,sale_currency FROM billing_request WHERE team_id=? AND sale_currency<>? AND NOT deleted AND sale_amount>=0
        UNION SELECT team_id,currency FROM billing_archived_receivable WHERE team_id=? AND currency<>? AND NOT deleted
        UNION SELECT hold_team_id,hold_currency FROM billing_request WHERE hold_team_id=? AND hold_currency<>'' AND hold_currency<>?
            AND NOT hold_wallet_backed AND hold_state IN ('held','review') AND NOT hold_deleted AND NOT deleted
        ), $TEAM_CREDIT_TOTALS SELECT EXISTS(SELECT FROM team_credit_totals WHERE used>0)""",
        Boolean::class.java, team, creditCurrency, team, creditCurrency, team, creditCurrency)

internal fun JdbcTemplate.admissionTerms(team: UUID) =
    query("""SELECT t.billing_mode,w.currency,CASE WHEN t.billing_mode='POSTPAID' THEN nullif(t.credit_limit,-1) END
        FROM account_team t LEFT JOIN billing_wallet w ON w.team_id=t.id AND NOT w.deleted WHERE t.id=? AND NOT t.deleted""",
        { row,_ -> WalletView(row.getString(1),row.getString(2),null,null,null,row.getBigDecimal(3)) },team)
        .singleOrNull() ?: missing()

internal fun JdbcTemplate.walletKeyPolicy(key: UUID, team: UUID) =
    queryForList("""SELECT nullif(budget_limit,-1) AS budget_limit,nullif(expires_at,'infinity') AS expires_at,
                allowed_models
                FROM account_api_key k
                WHERE id=? AND team_id=? AND NOT deleted""", key,team).singleOrNull()
                ?: throw ResponseStatusException(HttpStatus.UNAUTHORIZED, "API key unavailable")

internal fun JdbcTemplate.hasBudget(team: UUID) = queryForObject(
    "SELECT EXISTS(SELECT FROM account_api_key WHERE team_id=? AND budget_limit>0 AND NOT deleted)",Boolean::class.java,team)

@Repository
internal class WalletQuery(private val db: JdbcTemplate) {
    fun view(team: UUID) = db.walletView(team)

    fun quotedBatchFile(request: UUID, team: UUID, endpoint: String, publicModel: String) =
        db.quotedBatchFile(request, team, endpoint, publicModel)

    fun batchFileTotals(endpoint: String, file: String, limit: Long, window: Long,
                        inputPrice: BigDecimal, outputPrice: BigDecimal) =
        db.batchFileTotals(endpoint, file, limit, window, inputPrice, outputPrice)
}
