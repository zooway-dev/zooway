package org.zooway.control.reporting

import org.zooway.control.billing.reports.CUSTOMER_BILLING_ROW
import org.zooway.control.billing.reports.MISSING_PURCHASE_PRICE
import org.zooway.control.billing.reports.historyWeeks
import org.zooway.control.http.HistoryWindow
import java.time.Instant
import org.springframework.jdbc.core.JdbcTemplate

internal fun JdbcTemplate.quotaReportingGateways(round: Long) =
    queryForList("""SELECT pod_id FROM provider_concurrency_latest_pod
        WHERE seen_round BETWEEN ? AND ? ORDER BY pod_id""", String::class.java, round - 1, round)

/** Group each side at its own grain so a retry cannot multiply revenue. Adjustments follow the original booking. */
internal fun JdbcTemplate.operatingAmounts(from: Instant, to: Instant): List<Map<String, Any?>> {
    val window = HistoryWindow.require(from,to)
    val weeks = historyWeeks(window)
    val start = window.fromSql
    val end = window.toSql
    return queryForList("""WITH entries AS (
        SELECT r.sale_currency AS currency,'sale' AS side,r.sale_amount+coalesce(x.amount,0) AS amount,false AS missing_price
        FROM billing_request r LEFT JOIN LATERAL (SELECT sum(amount) AS amount FROM billing_adjustment
            WHERE request_id=r.request_id AND attempt_id='' AND NOT deleted) x ON true
        WHERE NOT r.deleted AND r.ledger_week IN $weeks AND r.sale_status='priced' AND r.sale_amount>=0 AND r.accepted_at>=? AND r.accepted_at<? AND $CUSTOMER_BILLING_ROW
        UNION ALL
        SELECT a.purchase_currency,'purchase',a.purchase_amount+coalesce(x.amount,0),($MISSING_PURCHASE_PRICE)
        FROM billing_attempt a JOIN billing_request r ON r.ledger_week=a.ledger_week AND r.request_id=a.request_id AND NOT r.deleted
        LEFT JOIN LATERAL (SELECT sum(amount) AS amount FROM billing_adjustment
            WHERE request_id=a.request_id AND attempt_id=a.attempt_id AND NOT deleted) x ON true
        WHERE NOT a.deleted AND a.ledger_week IN $weeks AND r.ledger_week IN $weeks AND a.purchase_status='priced' AND a.purchase_amount>=0 AND a.started_at>=? AND a.started_at<?)
        SELECT totals.*, CASE WHEN "defaultZeroAttempts"=0 THEN (revenue-cost)/nullif(revenue,0) END AS "grossMarginRate" FROM (
            SELECT currency,sum(amount) FILTER (WHERE side='sale') AS revenue,
                sum(amount) FILTER (WHERE side='purchase') AS cost,
                count(*) FILTER (WHERE missing_price) AS "defaultZeroAttempts" FROM entries GROUP BY currency
        ) totals ORDER BY currency""",
        start, end, start, end)
}
