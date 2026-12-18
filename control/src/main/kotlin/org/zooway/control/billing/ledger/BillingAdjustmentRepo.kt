package org.zooway.control.billing.ledger

import org.zooway.control.billing.Adjustment
import org.zooway.control.billing.ledgerRequest
import org.zooway.control.http.conflict
import java.util.UUID
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Repository

@Repository
internal class BillingAdjustmentRepo(private val db: JdbcTemplate) {
    fun saleCurrency(requestId: String) =
        db.query("SELECT sale_currency,team_id FROM billing_request WHERE ${ledgerRequest()} AND NOT deleted AND sale_amount>=0",
            { row, _ -> row.getString(1) to row.getObject(2, UUID::class.java) }, requestId)

    fun purchaseCurrency(requestId: String, attemptId: String) =
        db.query("""SELECT a.purchase_currency,r.team_id FROM billing_attempt a
            JOIN billing_request r ON r.request_id=a.request_id AND NOT r.deleted
            WHERE ${ledgerRequest("a")} AND a.attempt_id=? AND NOT a.deleted AND a.purchase_amount>=0""",
            { row, _ -> row.getString(1) to row.getObject(2, UUID::class.java) }, requestId, attemptId)

    fun record(id: UUID, requestId: String, input: Adjustment, reason: String, actor: UUID): Int {
        val added = db.update("""INSERT INTO billing_adjustment(id,request_id,attempt_id,currency,amount,reason,operator_id)
            VALUES (?,?,?,?,?,?,?) ON CONFLICT DO NOTHING""", id, requestId, input.attemptId.orEmpty(), input.currency, input.amount, reason, actor)
        if (added == 0 && !db.queryForObject("""SELECT EXISTS(SELECT FROM billing_adjustment WHERE id=? AND request_id=?
            AND attempt_id=? AND currency=? AND amount=? AND reason=?)""", Boolean::class.java,
                id, requestId, input.attemptId.orEmpty(), input.currency, input.amount, reason)!!) {
            conflict("Adjustment ID already belongs to a different correction")
        }
        return added
    }
}
