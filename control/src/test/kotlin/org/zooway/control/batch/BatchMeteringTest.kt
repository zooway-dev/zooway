package org.zooway.control.batch

import org.zooway.common.billing.WalletReservation
import org.zooway.control.PostgresFixture
import org.zooway.control.accounts.AccountFixture
import org.zooway.control.api.internal.tasks.BatchMeteringController
import org.zooway.control.billing.ledger.recordRateTokens
import org.zooway.control.billing.ledger.utcWeek
import org.zooway.control.config.DeploymentTime
import org.zooway.control.customerrate.customerRateService
import java.time.Instant
import java.time.LocalDate
import java.util.UUID
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.mock.env.MockEnvironment
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.web.server.ResponseStatusException

internal class BatchMeteringTest {
    @Test fun `crashed late collection is reclaimed on expiry with a bounded budget`() {
        PostgresFixture.open().use { pg ->
            val team = UUID.randomUUID()
            pg.db.update("INSERT INTO account_team(id,name) VALUES (?,'late-test')", team)
            pg.db.update("""INSERT INTO async_task_resource(id,team_id,kind,endpoint_id,public_model,upstream_id,purpose,created_at_ms)
                VALUES ('file',?,'file','ep','model','remote-file','batch',1)""",team)
            pg.db.update("""INSERT INTO async_task_resource(id,team_id,kind,endpoint_id,public_model,upstream_id,input_file_id,purpose,
                created_at_ms,meter_status,timed_out_at,next_poll_at) VALUES ('job',?,'batch','ep','model','remote-job','file',
                'batch',1,'review',now(),now())""", team)
            val meter = batchMetering(pg.db,pg.tx,pg.mapper,pg.billingEvents())
            repeat(3) {
                assertEquals("job", meter.claim(setOf("ep")).single().id())
                assertEquals(emptyList<Any>(), meter.claim(setOf("ep")))
                pg.db.update("UPDATE async_task_resource SET next_poll_at=now() WHERE id='job'")
            }
            assertEquals(emptyList<Any>(), meter.claim(setOf("ep")))
            batchReconciliation(pg.db).recheck("job")
            assertEquals("job", meter.claim(setOf("ep")).single().id())
        }
    }

    @Test fun `ten thousand postpaid lines reconcile twice after the admission partition drops`() {
        PostgresFixture.open().retainingOnFailure { pg ->
            val team = UUID.randomUUID()
            val job = UUID.randomUUID()
            val at = LocalDate.now(DeploymentTime.zone).atStartOfDay(DeploymentTime.zone).toInstant().minusSeconds(1)
            pg.db.update("INSERT INTO account_team(id,name,billing_mode) VALUES (?,'batch-rate','POSTPAID')",team)
            val key = pg.apiKey(team)
            pg.db.update("""INSERT INTO async_task_resource(id,team_id,kind,endpoint_id,public_model,upstream_id,purpose,created_at_ms)
                VALUES ('file',?,'file','ep','model','original','batch',?)""",team,at.toEpochMilli())
            pg.db.update("""INSERT INTO async_task_resource(id,team_id,kind,endpoint_id,public_model,input_file_id,purpose,
                created_at_ms,submission_request_id,concurrency_key_id) VALUES (?,?,'batch','ep','model','file','batch',?,?,?)""",
                job.toString(),team,at.toEpochMilli(),job,key)
            pg.db.update("""INSERT INTO batch_file(endpoint_id,file_id,sha256,provider_id,outbound_model,row_count)
                VALUES ('ep','original',repeat('a',64),'provider','model',10000)""")
            pg.db.update("""INSERT INTO batch_file_row(endpoint_id,file_id,custom_hash,input_bound,output_bound)
                SELECT 'ep','original',lpad(to_hex(i),64,'0'),12,8 FROM generate_series(1,10000) i""")
            pg.tx.executeWithoutResult {
                val request = WalletReservation.Request(team,job.toString(),"model","openai-batch",listOf("ep"),at,"pod",key)
                pg.db.recordRateTokens(key,request.withRateEstimate(200000))
            }
            assertEquals(1,pg.db.queryForObject("SELECT count(*) FROM customer_rate_token_window",Int::class.java))
            val partition = pg.db.queryForObject("SELECT tableoid::regclass::text FROM customer_rate_token_window",String::class.java)
            seedReportedLines(pg,job,at)
            val rate = pg.customerRateService()
            val metering = batchMetering(pg.db,pg.tx,pg.mapper,pg.billingEvents())
            val ids = listOf(job.toString())
            pg.tx.executeWithoutResult { metering.finish(job.toString(),BatchCounts(10000,0,10000,"completed")) }
            assertEquals("review",pg.db.queryForObject("SELECT meter_status FROM async_task_resource WHERE id=?",String::class.java,job.toString()))
            pg.partitions().accounts(at.plusSeconds(3*86400))
            assertEquals(null,pg.db.queryForObject("SELECT to_regclass(?)::text",String::class.java,partition))
            assertEquals(-1L,rate.actual(ids)[job.toString()])
            fun item(n: Int, output: Int) = pg.mapper.createObjectNode().put("customId",n.toString())
                .put("customIdHash",n.toString(16).padStart(64,'0')).put("statusCode",200).also {
                    it.putObject("reconciliation").put("status","consistent").put("cacheHitTokens",1)
                        .put("cacheMissTokens",1).put("inputTokens",2).put("outputTokens",output).put("totalTokens",2+output)
                }
            val unmatched = assertThrows(ResponseStatusException::class.java) {
                metering.importItems(job.toString(),BatchRows("provider",listOf(item(10001,10))))
            }
            assertEquals(409,unmatched.statusCode.value())
            assertEquals(-1L,rate.actual(ids)[job.toString()])
            repeat(2) {
                metering.importItems(job.toString(),BatchRows("provider",listOf(item(1,1),item(10000,10))))
                pg.tx.executeWithoutResult { metering.finish(job.toString(),BatchCounts(10000,0,10000,"completed")) }
                assertEquals(9999L*3+12,rate.actual(ids)[job.toString()])
                assertEquals(10000,pg.db.queryForObject("SELECT count(*) FROM batch_meter_item WHERE batch_id=?",Int::class.java,job.toString()))
                assertEquals(10000,pg.db.queryForObject("SELECT count(*) FROM billing_request",Int::class.java))
                assertEquals(0,pg.db.queryForObject("SELECT count(*) FROM customer_rate_token_window",Int::class.java))
            }
            pg.db.update("""UPDATE billing_attempt SET output_tokens=? WHERE request_id=(
                SELECT min(request_id) FROM batch_meter_item WHERE batch_id=?)""",Long.MAX_VALUE,job.toString())
            assertEquals(-1L,rate.actual(ids)[job.toString()])
        }
    }

    private fun seedReportedLines(pg: PostgresFixture, job: UUID, submitted: Instant) {
        // The first of the 9,999 already-booked lines has the historical unfunded bill ID.
        // Replays use the submission week, even when the fixture runs in the following UTC week.
        pg.db.update("""WITH lines AS (SELECT 'batch-'||encode(sha256(convert_to(?,'UTF8')||
                CASE WHEN i=1 THEN decode('00','hex') ELSE convert_to(':','UTF8') END||
                convert_to(lpad(to_hex(i),64,'0'),'UTF8')),'hex') AS id FROM generate_series(1,9999) i),
            bills AS (INSERT INTO billing_request(ledger_week,request_id,first_seen_at)
                SELECT ?,id,? FROM lines RETURNING ledger_week,request_id),
            attempts AS (INSERT INTO billing_attempt(ledger_week,request_id,attempt_id,usage_status,cache_hit,cache_miss,output_tokens,purchase_status)
                SELECT ledger_week,request_id,request_id,'consistent',1,1,1,'review' FROM bills RETURNING request_id)
            INSERT INTO batch_meter_item(batch_id,request_id,delivered) SELECT ?,request_id,1 FROM attempts""",
            job.toString(),submitted.utcWeek(),java.sql.Timestamp.from(submitted),job.toString())
    }

    @Test fun `a failed item rolls back both billing receipts and replay books it once`() {
        PostgresFixture.open().retainingOnFailure { pg ->
            val team = UUID.randomUUID()
            pg.db.update("INSERT INTO account_team(id,name) VALUES (?,'studio')", team)
            pg.db.update("""INSERT INTO async_task_resource(id,team_id,kind,endpoint_id,public_model,upstream_id,purpose,created_at_ms)
                VALUES ('job',?,'batch','ep','model','provider-job','batch',(extract(epoch FROM now())*1000)::bigint)""", team)
            val item = pg.mapper.createObjectNode().put("customIdHash", "a".repeat(64)).put("customId", "one").put("statusCode", 200)
            val rows = BatchRows("provider", listOf(item))
            val metering = batchMetering(pg.db, pg.tx, pg.mapper, pg.billingEvents())

            pg.db.execute("ALTER TABLE batch_meter_item ADD CONSTRAINT reject_item CHECK (delivered <> 1)")
            assertThrows(DataIntegrityViolationException::class.java) { metering.importItems("job", rows) }
            assertEquals(0, pg.db.queryForObject("SELECT count(*) FROM billing_evidence", Int::class.java))
            assertEquals(0, pg.db.queryForObject("SELECT count(*) FROM billing_request", Int::class.java))
            pg.db.execute("ALTER TABLE batch_meter_item DROP CONSTRAINT reject_item")

            repeat(2) { metering.importItems("job", rows) }
            val id = pg.db.queryForObject("SELECT request_id FROM batch_meter_item WHERE batch_id='job'", String::class.java)
            assertEquals(listOf("attempt_started", "request_outcome"),
                pg.db.queryForList("SELECT event FROM billing_evidence WHERE request_id=? ORDER BY event", String::class.java, id))
            assertEquals(1, pg.db.queryForObject("SELECT count(*) FROM billing_request WHERE request_id=?", Int::class.java, id))
        }
    }

    @Test fun `a job without a submission never releases an unrelated chat hold`() {
        PostgresFixture.open().retainingOnFailure { pg ->
            val batchTeam = UUID.randomUUID()
            val chatTeam = UUID.randomUUID()
            pg.db.update("INSERT INTO account_team(id,name) VALUES (?, 'batch'), (?, 'chat')", batchTeam, chatTeam)
            pg.db.update("INSERT INTO billing_wallet(team_id,currency,balance,reserved) VALUES (?,'CNY',10,2)", chatTeam)
            pg.db.update("""INSERT INTO billing_request(request_id,first_seen_at,hold_team_id,hold_amount,hold_state)
                VALUES ('chat-request',now(),?,2,'held')""", chatTeam)
            pg.db.update("""INSERT INTO async_task_resource(id,team_id,kind,endpoint_id,public_model,upstream_id,purpose,created_at_ms)
                VALUES ('job',?,'batch','ep','model','provider-job','batch',(extract(epoch FROM now())*1000)::bigint)""", batchTeam)
            val key = UUID.randomUUID().toString()
            val env = MockEnvironment().withProperty("control.accounts.service-token", key)
                .withProperty("control.accounts.admin-token", UUID.randomUUID().toString())
            val credentials = AccountFixture(pg.db, pg.tx).credentials(env)
            val api = BatchMeteringController(credentials, batchMetering(pg.db, pg.tx, pg.mapper, pg.billingEvents()))
            val request = MockHttpServletRequest().apply { addHeader("Authorization", "Bearer $key") }
            repeat(2) { pg.tx.executeWithoutResult { api.finish(request, "job", BatchCounts(0, 0, 1, "cancelled")) } }
            assertEquals("collected", pg.db.queryForObject("SELECT meter_status FROM async_task_resource WHERE id='job'", String::class.java))
            assertEquals("held", pg.db.queryForObject("SELECT hold_state FROM billing_request WHERE request_id='chat-request'", String::class.java))
            assertEquals(2, pg.db.queryForObject("SELECT reserved FROM billing_wallet WHERE team_id=?", Int::class.java, chatTeam))
        }
    }
}
