package org.zooway.control.batch

import org.zooway.common.tasks.SubmissionResult
import org.zooway.control.PostgresFixture
import org.zooway.control.billing.BillingLedgerTest
import org.zooway.control.billing.WalletFixture
import org.zooway.control.catalog.CatalogEndpoint
import org.zooway.control.catalog.CatalogFixture
import org.zooway.control.config.BatchSettings
import org.zooway.control.pricing.PricingQuery
import org.zooway.control.tasks.observeTask
import org.zooway.control.tasks.store.batchMeterPending
import java.sql.Timestamp
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

internal class BatchTimeoutsTest {
    private class Fixture(val pg: PostgresFixture) {
        val account = BillingLedgerTest.Accounts(pg)
        val key = pg.apiKey(account.team)
        val catalog = CatalogFixture(pg.db,pg.tx).items
        val meter = batchMetering(pg.db,pg.tx,pg.mapper,account.events)
        val review = batchReconciliation(pg.db)
        val timeouts = batchTimeouts(pg.db,pg.tx)
        val pricing = PricingQuery(pg.db)
        val started = Instant.ofEpochMilli(System.currentTimeMillis())

        init {
            pg.db.update("UPDATE account_team SET billing_mode='POSTPAID' WHERE id=?",account.team)
            pg.db.update("INSERT INTO provider_concurrency(provider_concurrency_key,total) VALUES ('slots',8)")
            pg.db.update("UPDATE catalog_endpoint SET provider_concurrency_key='slots' WHERE id IN ('A','B')")
            pg.db.update("""INSERT INTO alert_channel(id,name,kind,encrypted_target,display_target,enabled)
                VALUES ('ops','ops','webhook',''::bytea,'test',true)""")
            pg.db.update("UPDATE alert_rule SET enabled=true,channel_ids=ARRAY['ops'] WHERE id='rule-batch-timeout'")
        }

        fun job(ep: String, window: String, settings: BatchSettings = BatchSettings(), bind: Boolean = true): UUID {
            val request = UUID.randomUUID()
            val file = "file-$ep"
            pg.db.update("""INSERT INTO async_task_resource(id,team_id,kind,endpoint_id,public_model,upstream_id,purpose,created_at_ms)
                VALUES (?,?,'file',?,?,'provider-file','batch',?)""",file,account.team,ep,account.customer,started.toEpochMilli())
            val tasks = taskSubmissions(pg.db,pg.mapper,pg.tx,WalletFixture(pg.db,pg.tx,pricing).admission,settings)
            tasks.prepare(request,UUID.randomUUID(),account.team,"openai-batch",ep,account.customer,file,started.toEpochMilli(),
                """{"completion_window":"$window"}""".toByteArray(),key,"gateway")
            if (bind) pg.db.update("UPDATE async_task_resource SET upstream_id=?,task_status='running',submission_body=DEFAULT WHERE id=?", "provider-$ep",request.toString())
            return request
        }

        fun deadline(id: UUID) = pg.db.queryForObject("SELECT poll_deadline FROM async_task_resource WHERE id=?",Timestamp::class.java,id.toString())!!.toInstant()
    }

    @Test fun `only an unbound definite rejection stops protecting outputs for a reused input`() {
        PostgresFixture.dml().retainingOnFailure { pg ->
            val f = Fixture(pg)
            val job = f.job("A", "12h", bind = false)
            val attempt = requireNotNull(pg.db.queryForObject(
                "SELECT submission_attempt_id FROM async_task_resource WHERE id=?", UUID::class.java, job.toString()))
            val tasks = taskSubmissions(pg.db, pg.mapper, pg.tx, WalletFixture(pg.db, pg.tx, f.pricing).admission)
            fun pending() = pg.db.batchMeterPending(f.account.team, "file-A")
            assertTrue(tasks.dispatch(job, attempt, attempt))
            assertEquals(true, pending())
            tasks.result(job, SubmissionResult(attempt.toString(), "rejected", 400, "invalid input"))
            assertEquals("not_billable", pg.db.queryForObject(
                "SELECT meter_status FROM async_task_resource WHERE id=? AND task_status='rejected'", String::class.java, job.toString()))
            assertEquals(false, pending())
            // Prior versions left the default marker on rejected submissions.
            pg.db.update("UPDATE async_task_resource SET meter_status='pending' WHERE id=?", job.toString())
            assertEquals(false, pending())
            pg.db.update("UPDATE async_task_resource SET meter_status='review' WHERE id=?", job.toString())
            assertEquals(true, pending())
            pg.db.update("UPDATE async_task_resource SET meter_status='pending',upstream_id='late-receipt' WHERE id=?", job.toString())
            assertEquals(true, pending())
        }
    }

    @Test fun `late retry disposition for an unbound task cannot restart submission or polling`() {
        PostgresFixture.dml().retainingOnFailure { pg ->
            val f = Fixture(pg)
            val job = f.job("A","12h",bind=false)
            val attempt = pg.db.queryForObject("SELECT submission_attempt_id FROM async_task_resource WHERE id=?",UUID::class.java,job.toString())!!
            val tasks = taskSubmissions(pg.db,pg.mapper,pg.tx,WalletFixture(pg.db,pg.tx,f.pricing).admission)
            assertTrue(tasks.dispatch(job,attempt,attempt))
            pg.db.update("UPDATE async_task_resource SET poll_deadline=now() WHERE id=?",job.toString())
            f.timeouts.expire()
            tasks.result(job,SubmissionResult(attempt.toString(),"retry_pending",503,"provider busy"))
            f.review.recheck(job.toString())
            assertTrue(tasks.claim(setOf("A")).isEmpty())
            assertTrue(f.meter.claim(setOf("A")).isEmpty())
            assertFalse(tasks.dispatch(job,attempt,UUID.randomUUID()))
            assertTrue(pg.db.queryForObject("""SELECT task_status='acceptance_unknown' AND meter_status='review'
                AND next_recovery_at=TIMESTAMPTZ 'epoch' AND next_poll_at=TIMESTAMPTZ 'epoch'
                FROM async_task_resource WHERE id=?""",Boolean::class.java,job.toString())!!)
        }
    }

    @Test fun `cutoff is frozen at creation and concurrent sweepers alert once per task with endpoint specific release`() {
        PostgresFixture.dml().retainingOnFailure { pg ->
            val f = Fixture(pg)
            val keep = f.job("A","1d")
            val release = f.job("B","12h",BatchSettings(Duration.ofHours(3)))
            assertEquals(f.started.plus(Duration.ofHours(96)),f.deadline(keep))
            assertEquals(f.started.plus(Duration.ofHours(15)),f.deadline(release))
            assertTrue(f.catalog.endpoint("A",CatalogEndpoint(batchTimeoutReleaseConcurrency=false)))
            assertTrue(f.catalog.endpoint("A",CatalogEndpoint()))
            assertTrue(f.catalog.endpoint("B",CatalogEndpoint()))
            pg.db.update("UPDATE async_task_resource SET poll_deadline=now()-interval '1 second' WHERE kind='batch'")
            assertTrue(f.meter.claim(setOf("A","B")).isEmpty())
            Executors.newFixedThreadPool(2).use { workers ->
                val runs = List(2) { workers.submit(batchTimeouts(pg.db,pg.tx)::expire) }
                runs.forEach { it.get(10,TimeUnit.SECONDS) }
            }
            f.timeouts.expire()
            assertEquals(2,pg.db.queryForObject("SELECT count(*) FROM alert_delivery WHERE rule_id='rule-batch-timeout'",Int::class.java))
            assertEquals("review",f.review.lookup(keep.toString())["meter_status"])
            assertEquals("",f.review.lookup(keep.toString())["concurrency_release_reason"])
            assertEquals("batch_result_timeout",f.review.lookup(release.toString())["concurrency_release_reason"])
            assertEquals(1,pg.db.queryForObject("SELECT count(*) FROM async_task_resource WHERE concurrency_provider_key='slots' AND concurrency_released_at=TIMESTAMPTZ 'epoch'",Int::class.java))
            f.review.recheck(keep.toString())
            assertEquals(keep.toString(),f.meter.claim(setOf("A")).single().id())
            f.meter.later(keep.toString(),"in_progress")
            assertTrue(f.meter.claim(setOf("A")).isEmpty())
        }
    }

    @Test fun `a delivered row without usage receives its final tokens after timeout and duplicate evidence settles once`() {
        PostgresFixture.dml().retainingOnFailure { pg ->
            val f = Fixture(pg)
            val job = f.job("A","7d").toString()
            pg.db.update("UPDATE async_task_resource SET poll_deadline=now() WHERE id=?",job)
            f.timeouts.expire()
            val item = pg.mapper.createObjectNode().put("customId","line-1").put("customIdHash","a".repeat(64))
            fun receive() = f.meter.importItems(job,BatchRows("provider",listOf(item)))
            fun finish() = pg.tx.executeWithoutResult { f.meter.finish(job,BatchCounts(1,0,1,"completed")) }
            receive()
            finish()
            assertEquals(-1,pg.db.queryForObject("SELECT delivered FROM batch_meter_item WHERE batch_id=?",Int::class.java,job))
            item.put("statusCode",200)
            receive()
            finish()
            assertEquals("review",f.review.lookup(job)["meter_status"])
            val fact = f.account.finish("unused","unused","A",4,6,5)
            item.set("reconciliation",fact.get("reconciliation"))
            repeat(2) { receive(); finish() }
            assertEquals("collected",f.review.lookup(job)["meter_status"])
            assertEquals(1,pg.db.queryForObject("""SELECT count(*) FROM batch_meter_item i JOIN billing_request r USING(request_id)
                WHERE i.batch_id=? AND r.sale_amount>0""",Int::class.java,job))
            f.review.recheck(job)
            assertTrue(f.meter.claim(setOf("A")).isEmpty())
        }
    }

    @Test fun `incomplete evidence from a previous poll cannot clear a newer unclaimed recheck`() {
        PostgresFixture.dml().retainingOnFailure { pg ->
            val f = Fixture(pg)
            val job = f.job("A","12h").toString()
            pg.db.update("UPDATE async_task_resource SET poll_deadline=clock_timestamp() WHERE id=?",job)
            f.timeouts.expire()
            f.review.recheck(job)
            assertEquals(job,f.meter.claim(setOf("A")).single().id())
            f.review.recheck(job)
            pg.tx.executeWithoutResult { f.meter.finish(job,BatchCounts(0,0,1,"completed")) }
            assertEquals("review",f.review.lookup(job)["meter_status"])
            assertEquals(listOf(job),f.meter.claim(setOf("A")).map { it.id() })
            assertTrue(f.meter.claim(setOf("A")).isEmpty())
            pg.tx.executeWithoutResult { f.meter.finish(job,BatchCounts(0,0,1,"expired")) }
            assertEquals("collected",f.review.lookup(job)["meter_status"])
        }
    }

    @Test fun `terminal receipt and manual recheck between cutoff and the next sweep each survive as one fetch`() {
        PostgresFixture.dml().retainingOnFailure { pg ->
            val f = Fixture(pg)
            val terminal = f.job("A","12h").toString()
            val manual = f.job("B","12h").toString()
            pg.db.update("UPDATE async_task_resource SET poll_deadline=clock_timestamp() WHERE kind='batch'")
            observeTask(pg.db,terminal,"completed",f.account.team,"batch")
            f.review.recheck(manual)
            assertTrue(f.meter.claim(setOf("A","B")).isEmpty())
            f.timeouts.expire()
            assertEquals(setOf(terminal,manual),f.meter.claim(setOf("A","B")).map { it.id() }.toSet())
            f.timeouts.expire()
            assertTrue(f.meter.claim(setOf("A","B")).isEmpty())
        }
    }
}
