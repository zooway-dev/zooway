package org.zooway.control.reporting

import org.zooway.control.billing.reports.CUSTOMER_BILLING_ROW
import org.zooway.control.billing.reports.historyWeeks
import org.zooway.control.maintenance.ReportingDatabase
import org.zooway.control.db.billingPageOffset
import org.zooway.control.http.HistoryWindow
import java.util.UUID
import org.springframework.stereotype.Service
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper

@Service
internal class BillDirectoryQuery(
    private val reporting: ReportingDatabase,
    mapper: ObjectMapper,
) {
    private val purchasesReader = mapper.readerFor(JsonNode::class.java).with(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)

    fun bills(teamId: UUID?,window: HistoryWindow,status: String?,page: Int,size: Int): Map<String,Any?> = reporting.snapshot {
        val db = reporting.jdbc
        val skip = billingPageOffset(page,size)
        val weeks = db.historyWeeks(window)
        val where = mutableListOf("NOT r.deleted",CUSTOMER_BILLING_ROW,"r.ledger_week IN $weeks",
            "coalesce(nullif(r.accepted_at,TIMESTAMPTZ 'epoch'),r.first_seen_at)>=?",
            "coalesce(nullif(r.accepted_at,TIMESTAMPTZ 'epoch'),r.first_seen_at)<?")
        val args = mutableListOf<Any>(window.fromSql,window.toSql)
        if (teamId!=null) { where+="r.team_id=?";args+=teamId }
        if (status!=null) { where+="r.sale_status=?";args+=status }
        val source = "FROM billing_request r WHERE "+where.joinToString(" AND ")
        val count = db.queryForObject("SELECT count(*) $source",Long::class.java,*args.toTypedArray())
        val rows = db.queryForList("""WITH items AS (SELECT r.* $source ORDER BY coalesce(nullif(r.accepted_at,TIMESTAMPTZ 'epoch'),r.first_seen_at) DESC,r.request_id LIMIT ? OFFSET ?)
            SELECT r.request_id AS "requestId",r.team_id AS "teamId",r.public_model AS "publicModel",r.accepted_at AS "acceptedAt",
                r.sale_status AS "saleStatus",r.sale_currency AS "saleCurrency",r.sale_amount AS "saleAmount",
                (SELECT coalesce(sum(amount),0) FROM billing_adjustment x WHERE x.request_id=r.request_id AND x.attempt_id='' AND NOT x.deleted) AS "saleAdjustment",
                coalesce((SELECT jsonb_agg(to_jsonb(p) ORDER BY p.currency NULLS LAST) FROM (SELECT a.purchase_currency AS currency,
                    array_agg(DISTINCT a.purchase_status ORDER BY a.purchase_status) AS statuses,
                    count(*) AS attempts,count(*) FILTER (WHERE a.purchase_status NOT IN ('priced','not_billable')) AS "pendingAttempts",
                    sum(a.purchase_amount+coalesce((SELECT sum(x.amount) FROM billing_adjustment x WHERE x.request_id=a.request_id
                        AND x.attempt_id=a.attempt_id AND NOT x.deleted),0)) FILTER (WHERE a.purchase_status='priced' AND a.purchase_amount>=0) AS amount
                    FROM billing_attempt a WHERE a.ledger_week IN $weeks AND a.ledger_week=r.ledger_week AND a.request_id=r.request_id AND NOT a.deleted GROUP BY a.purchase_currency) p),'[]'::jsonb)::text AS purchases
            FROM items r ORDER BY coalesce(nullif(r.accepted_at,TIMESTAMPTZ 'epoch'),r.first_seen_at) DESC,r.request_id""",*(args+listOf(size,skip)).toTypedArray())
        mapOf("total" to count,"items" to rows.map { row -> row+("purchases" to purchasesReader.readTree(row["purchases"] as String)) })
    }
}
