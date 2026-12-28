package org.zooway.control.reporting

import org.zooway.common.i18n.uiText
import org.zooway.control.billing.reports.CUSTOMER_BILLING_ROW
import org.zooway.control.billing.reports.NON_TEST_ORDER
import org.zooway.control.billing.reports.PERSONAL_CREDITS
import org.zooway.control.billing.reports.historyWeeks
import org.zooway.control.db.ControlListPage
import org.zooway.control.db.controlRow
import org.zooway.control.http.HistoryWindow
import org.zooway.control.http.badInput
import org.zooway.control.maintenance.ReportingDatabase
import org.springframework.stereotype.Component

// Keep historical Key ownership after revocation. Neither the site trial nor
// diagnostics can establish a paying customer's failure or operating loss.
internal const val PERSONAL_REQUEST = """$CUSTOMER_BILLING_ROW AND NOT r.deleted AND r.public_model<>''
    AND NOT k.diagnostic AND EXISTS (SELECT FROM referral_profile p
        WHERE p.personal_team_id=r.team_id AND p.user_id=k.user_id AND NOT p.deleted)
    AND NOT EXISTS (SELECT FROM operator_system_state s WHERE s.singleton AND s.diagnostic_team_id=r.team_id AND NOT s.deleted)"""

// Native media has a separate delivery record. A missing callback alone is not a failure.
private const val UNDELIVERED = """(r.outcome_fact->>'delivery'='undelivered' OR
    r.outcome_fact->>'delivery' IS NULL AND EXISTS (
        SELECT FROM billing_native_usage n WHERE n.billing_id=r.request_id AND NOT n.deleted AND n.conflict_payload='{}'
          AND (n.delivery->>'delivery'='undelivered' OR n.payload->>'taskStatus' IN ('FAILED','CANCELED'))))"""

// BookedQuote compacts ordinary chat into the attempt columns. Use its exact historical
// version (even if retired), never today's binding. Unused buckets need no price.
private const val KNOWN_PURCHASE = """CASE
    WHEN a.purchase_quote->>'reason'='rejected_before_execution' THEN true
    WHEN card.version_id IS NULL OR card.currency<>a.purchase_currency THEN false
    WHEN a.purchase_quote->>'tokenRow'='true' AND tier.name='default' THEN
        (a.cache_hit=0 OR a.cache_hit>0 AND card.cache_hit>=0)
        AND (a.cache_miss=0 OR a.cache_miss>0 AND card.cache_miss>=0)
        AND (a.output_tokens=0 OR a.output_tokens>0 AND card.output>=0)
    WHEN a.purchase_quote->>'tokenRow'='true' OR a.purchase_quote->'quantities' IS NOT NULL THEN NOT EXISTS (
        SELECT FROM jsonb_each_text(CASE WHEN a.purchase_quote->>'tokenRow'='true'
            THEN jsonb_build_object('cacheHit',a.cache_hit,'cacheMiss',a.cache_miss,'output',a.output_tokens)
            ELSE a.purchase_quote->'quantities' END) q
        WHERE q.value::numeric<0 OR q.value::numeric>0 AND coalesce(CASE
            WHEN a.purchase_quote->>'unit'='NATIVE'
                THEN (card.native_rates->>coalesce(a.purchase_quote->'combinedRates'->q.key->>0,q.key))::numeric
            WHEN tier.name<>'default' THEN (card.native_rates->>(tier.name||'.'||q.key))::numeric
            WHEN q.key='cacheHit' THEN card.cache_hit
            WHEN q.key='cacheMiss' THEN card.cache_miss
            WHEN q.key='cacheWrite' THEN card.cache_write
            WHEN q.key='cacheWrite1h' THEN card.cache_write_1h
            WHEN q.key='output' THEN card.output
            WHEN q.key='searchCall' THEN (card.native_rates->>'searchCall')::numeric END,-1)<0
    ) ELSE false END"""

@Component
internal class RetailExceptionsQuery(private val reporting: ReportingDatabase) {
    fun page(issue: String, window: HistoryWindow, number: Int, size: Int): Map<String, Any> = reporting.snapshot {
        val page = ControlListPage(number, size)
        val db = reporting.jdbc
        val query = when (issue) {
            "uncredited" -> uncredited
            "failedCall" -> failedCalls(db.historyWeeks(window))
            "loss" -> losses(db.historyWeeks(window))
            else -> badInput(uiText("recharge.issue"))
        }
        // Compute each cohort once, including the total for a page beyond the last result.
        val rows = db.queryForList("""WITH items AS MATERIALIZED (${query.first})
            SELECT n.total,i.* FROM (SELECT count(*) AS total FROM items) n
            LEFT JOIN (SELECT * FROM items ORDER BY ${query.second} LIMIT ? OFFSET ?) i ON true
            ORDER BY ${query.second}""", window.fromSql, window.toSql, page.size, page.offset)
        val total = rows.first()["total"] as Long
        val items = if (page.offset >= total) emptyList() else rows.map { controlRow(it - "total") }
        page.result(items, total)
    }

    private val uncredited = """
        SELECT o.id AS order_id,o.team_id,o.channel,o.status,o.currency,o.amount,o.create_time
        FROM recharge_order o JOIN referral_profile p ON p.user_id=o.payer_id AND p.personal_team_id=o.team_id AND NOT p.deleted
        WHERE o.create_time>=? AND o.create_time<? AND NOT o.deleted AND $NON_TEST_ORDER
          AND NOT EXISTS (SELECT FROM billing_wallet_entry c
            JOIN billing_wallet w ON w.team_id=c.team_id AND w.currency=o.currency AND NOT w.deleted
            WHERE c.team_id=o.team_id AND c.kind='recharge' AND c.reference=o.id::text AND c.amount=o.amount AND NOT c.deleted)
        """ to "create_time DESC,order_id"

    private fun failedCalls(weeks: String) = """
        WITH latest AS (
            SELECT DISTINCT ON (r.team_id,k.user_id,r.public_model)
                r.team_id,k.user_id,r.public_model,r.request_id,r.accepted_at,r.sale_status,
                $UNDELIVERED AS undelivered
            FROM billing_request r JOIN account_api_key k ON k.id=r.key_id AND k.team_id=r.team_id
            WHERE r.ledger_week IN $weeks AND r.accepted_at>=? AND r.accepted_at<? AND $PERSONAL_REQUEST
            ORDER BY r.team_id,k.user_id,r.public_model,r.accepted_at DESC,r.request_id DESC
        )
        SELECT l.team_id,l.public_model,l.request_id,l.accepted_at,c.id AS order_id,c.channel,c.create_time AS credited_at
        FROM latest l CROSS JOIN LATERAL (
            SELECT id,channel,create_time FROM $PERSONAL_CREDITS credit
            WHERE credit.team_id=l.team_id AND credit.payer_id=l.user_id AND credit.create_time<l.accepted_at
            ORDER BY create_time DESC,id DESC LIMIT 1
        ) c
        WHERE l.undelivered AND l.sale_status IN ('not_billable','review_undelivered','waived')
        """ to "accepted_at DESC,request_id"

    // Attribute a sale once, to its delivered attempt. Each paid retry belongs to
    // its own route. Never net currencies, estimate missing costs or multiply adjustments.
    private fun losses(weeks: String) = """
        WITH legs AS (
            SELECT r.public_model,a.endpoint_id,a.purchase_currency AS currency,
                CASE WHEN a.attempt_id=r.delivered_attempt_id AND r.sale_status='priced'
                    THEN r.sale_amount+coalesce((SELECT sum(x.amount) FROM billing_adjustment x
                        WHERE x.request_id=r.request_id AND x.attempt_id='' AND NOT x.deleted),0) ELSE 0 END AS revenue,
                a.purchase_amount+coalesce((SELECT sum(x.amount) FROM billing_adjustment x
                    WHERE x.request_id=a.request_id AND x.attempt_id=a.attempt_id AND NOT x.deleted),0) AS cost,
                a.purchase_status='priced' AND a.purchase_amount>=0 AND ($KNOWN_PURCHASE)
                    AND (r.sale_status='priced' AND r.sale_amount>=0 AND r.sale_currency=a.purchase_currency
                        AND r.delivered_attempt_id<>'' OR r.sale_status IN ('not_billable','waived')
                        AND $UNDELIVERED) AS confirmed
            FROM billing_request r JOIN account_api_key k ON k.id=r.key_id AND k.team_id=r.team_id
            JOIN billing_attempt a ON a.ledger_week=r.ledger_week AND a.request_id=r.request_id AND NOT a.deleted
            LEFT JOIN pricing_card_version card ON card.version_id=(a.purchase_quote->>'cardVersion')::uuid
            CROSS JOIN LATERAL (SELECT CASE WHEN a.purchase_quote->>'serviceTier'='auto' THEN 'scale'
                ELSE coalesce(a.purchase_quote->>'serviceTier','default') END AS name) tier
            WHERE r.ledger_week IN $weeks AND a.ledger_week IN $weeks AND r.accepted_at>=? AND r.accepted_at<?
                AND $PERSONAL_REQUEST AND a.endpoint_id<>''
        )
        SELECT public_model,endpoint_id,currency,sum(revenue) AS revenue,sum(cost) AS cost,sum(cost-revenue) AS loss
        FROM legs GROUP BY public_model,endpoint_id,currency
        HAVING currency<>'' AND bool_and(coalesce(confirmed,false)) AND sum(cost)>sum(revenue)
        """ to "currency,loss DESC,public_model,endpoint_id"
}
