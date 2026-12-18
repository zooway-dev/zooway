package org.zooway.control.batch

import org.zooway.control.alerts.queueBatchTimeouts
import org.zooway.control.billing.ledger.reviewTimedOutBatches
import org.zooway.control.billing.wallet.releaseUnprocessedBatch
import org.zooway.control.taskconcurrency.releaseTaskConcurrency
import org.zooway.control.tasks.observeTask
import org.zooway.control.tasks.store.claimBatchMeterJobs
import org.zooway.control.tasks.store.deferBatchMetering
import org.zooway.control.tasks.store.expireDueBatches
import org.zooway.control.tasks.store.finishBatchMetering
import org.zooway.control.tasks.store.lockBatchForImport
import org.zooway.control.tasks.store.lockBatchForSettlement
import org.zooway.control.tasks.store.markBatchMeterReview
import org.zooway.control.tasks.store.requestBatchRecheck
import java.util.UUID
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.RowMapper
import org.springframework.stereotype.Repository

@Repository
internal class BatchMeterRepo(private val db: JdbcTemplate) {
    fun <T : Any> claim(endpoints: Set<String>, row: RowMapper<T>) = db.claimBatchMeterJobs(endpoints, row)
    fun requestRecheck(id: String) = db.requestBatchRecheck(id)
    fun markReview(id: String) = db.markBatchMeterReview(id)
    fun lockBatchForImport(job: String) = db.lockBatchForImport(job)
    fun lockBatchForSettlement(id: String) = db.lockBatchForSettlement(id)
    fun observe(id: String, status: String?) = observeTask(db, id, status)
    fun batchMeterTotals(id: String) = db.batchMeterTotals(id)
    fun expectedBatchRows(id: String, parent: UUID?) = db.expectedBatchRows(id, parent)
    fun finishBatchMetering(id: String, accounted: Boolean) = db.finishBatchMetering(id, accounted)
    fun deferBatchMetering(id: String) = db.deferBatchMetering(id)
    fun releaseUnprocessedBatch(parent: UUID, id: String, status: String) = db.releaseUnprocessedBatch(parent, id, status)

    fun record(rows: List<Array<Any>>) {
        db.batchUpdate("""INSERT INTO batch_meter_item AS m(batch_id,request_id,delivered,usage_tokens) VALUES (?,?,?,?)
            ON CONFLICT (batch_id,request_id) DO UPDATE SET
                delivered=CASE WHEN m.delivered=-1 THEN excluded.delivered ELSE m.delivered END,
                usage_tokens=CASE WHEN excluded.usage_tokens=-1 OR m.deleted THEN m.usage_tokens
                    WHEN m.usage_tokens=-1 OR m.usage_tokens=excluded.usage_tokens THEN excluded.usage_tokens ELSE -2 END,
                last_update_time=clock_timestamp()
            WHERE (m.delivered=-1 AND excluded.delivered<>-1) OR
                (NOT m.deleted AND m.usage_tokens<>-2 AND excluded.usage_tokens<>-1 AND m.usage_tokens<>excluded.usage_tokens)""",rows)
    }

    fun <T : Any> expireDueBatches(row: RowMapper<T>) = db.expireDueBatches(row)
    fun reviewTimedOutBatches(requests: List<UUID>) = db.reviewTimedOutBatches(requests)
    fun releaseTimedOut(requests: List<UUID>) = releaseTaskConcurrency(db, requests, "batch_result_timeout")
    fun queueBatchTimeouts(events: Array<String>, messages: Array<String>) = db.queueBatchTimeouts(events, messages)
}
