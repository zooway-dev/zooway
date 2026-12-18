package org.zooway.control.billing.reports

import org.zooway.control.db.UNASSIGNED_UUID
import java.math.BigDecimal
import java.util.UUID
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Component

internal data class PostpaidBalance(
    val currency: String, val receivable: BigDecimal, val adjustment: BigDecimal,
    val received: BigDecimal, val outstanding: BigDecimal, val pendingCount: Long,
    val archivedNet: BigDecimal,
)

@Component
internal class PostpaidQuery(private val db: JdbcTemplate) {
    fun totals(team: UUID): List<PostpaidBalance> = db.postpaidBalances(team)
}

// Receipts have no invoice mapping. Keep the team lifetime balance in each original currency.
// Historical prepaid entries and holds stay prepaid after a team changes its billing mode.
internal fun JdbcTemplate.postpaidBalances(team: UUID): List<PostpaidBalance> = query("""
    WITH subject AS (
        SELECT id,credit_currency FROM account_team WHERE id=? AND NOT deleted
    ), prepaid AS (
        SELECT e.reference AS request_id FROM subject s JOIN billing_wallet_entry e ON e.team_id=s.id
        WHERE e.kind='sale' AND NOT e.deleted
        UNION ALL
        SELECT coalesce(nullif(h.hold_native_billing_id,''),h.request_id)
        FROM subject s JOIN billing_request h ON h.hold_team_id=s.id
        WHERE h.hold_state<>'none' AND (h.hold_wallet_backed OR h.hold_lease_id<>'$UNASSIGNED_UUID')
            AND NOT h.deleted AND NOT h.hold_deleted
    ), entries(currency,base,correction,receipt,pending,archived) AS (
        SELECT credit_currency,0,0,0,0,0 FROM subject WHERE credit_currency<>''
        UNION ALL
        SELECT r.sale_currency,
            CASE WHEN r.sale_amount>=0 THEN r.sale_amount ELSE 0 END,
            CASE WHEN r.sale_amount>=0 THEN coalesce((SELECT sum(a.amount) FROM billing_adjustment a
                WHERE a.request_id=r.request_id AND a.attempt_id='' AND NOT a.deleted),0) ELSE 0 END,
            0,CASE WHEN r.sale_status='priced' THEN 0 ELSE 1 END,0
        FROM subject s JOIN billing_request r ON r.team_id=s.id
        WHERE NOT r.deleted AND r.sale_status<>'not_billable' AND $CUSTOMER_BILLING_ROW
            AND NOT EXISTS (SELECT FROM prepaid p WHERE p.request_id=r.request_id)
        UNION ALL
        SELECT a.currency,a.amount,0,0,0,a.amount FROM subject s JOIN billing_archived_receivable a
            ON a.team_id=s.id WHERE NOT a.deleted
        UNION ALL
        SELECT c.currency,0,0,c.amount,0,0 FROM subject s JOIN billing_credit_receipt c
            ON c.team_id=s.id WHERE NOT c.deleted
    )
    SELECT currency,sum(base),sum(correction),sum(receipt),greatest(0,sum(base+correction-receipt)),
        sum(pending),sum(archived)
    FROM entries GROUP BY currency ORDER BY currency""", { row,_ ->
    PostpaidBalance(row.getString(1),row.getBigDecimal(2),row.getBigDecimal(3),row.getBigDecimal(4),
        row.getBigDecimal(5),row.getLong(6),row.getBigDecimal(7))
}, team)
