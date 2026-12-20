package org.zooway.control.batch

import org.zooway.common.media.MediaSubmission
import org.zooway.common.tasks.BatchResource
import org.zooway.common.tasks.SubmissionResult
import org.zooway.control.PostgresFixture
import org.zooway.control.accounts.AccountFixture
import org.zooway.control.api.admin.observability.TaskQueryController
import org.zooway.control.api.internal.tasks.TaskSubmissionsController
import org.zooway.control.asTestOperator
import org.zooway.control.billing.WalletFixture
import org.zooway.control.pricing.PricingQuery
import org.zooway.control.tasks.TaskQuery
import org.zooway.control.tasks.bindSubmission
import org.zooway.control.tasks.observeTask
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.mock.env.MockEnvironment
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.web.server.ResponseStatusException

internal class TaskSubmissionsTest {
    private class Task(val pg: PostgresFixture) {
        val requestId = UUID.randomUUID()
        val first = UUID.randomUUID()
        val team = UUID.randomUUID()
        val key: UUID
        val bytes = "{\"prompt\":\"example\"}".toByteArray()
        private val admin = UUID.randomUUID().toString()
        private val service = UUID.randomUUID().toString()
        private val env = MockEnvironment().withProperty("control.accounts.admin-token",admin).withProperty("control.accounts.service-token",service)
        private val pricing = PricingQuery(pg.db)
        private val credentials = AccountFixture(pg.db, pg.tx).credentials(env)
        private val api = TaskSubmissionsController(credentials, taskSubmissions(pg.db,pg.mapper,pg.tx,WalletFixture(pg.db,pg.tx,pricing).admission))
        private val queries = TaskQueryController(credentials, TaskQuery(pg.db))
        private fun http(key: String) = MockHttpServletRequest().apply { addHeader("Authorization", "Bearer $key") }

        init {
            pg.db.update("INSERT INTO account_team(id,name,billing_mode) VALUES (?,'studio','POSTPAID')",team)
            key = pg.apiKey(team)
            api.prepare(http(service),requestId,first,team,"dashscope-video","supplier-video","video",null,System.currentTimeMillis(),bytes,
                key,"gateway-a")
        }

        fun due() = api.claim(http(service),setOf("supplier-video"))
        fun send(expected: UUID, next: UUID) = api.dispatch(http(service),requestId,expected,next)
        fun result(attempt: UUID, state: String, code: Int? = null, message: String? = null) =
            api.result(http(service),requestId,SubmissionResult(attempt.toString(),state,code,message))
        fun row() = queries.tasks(http(admin).asTestOperator(),team,null,10,Instant.now().minusSeconds(3600),Instant.now().plusSeconds(3600)).single()
        fun attempts() = queries.attempts(http(admin).asTestOperator(),requestId)
        fun body() = api.body(http(service),requestId)
        fun metering() = pg.db.queryForObject("SELECT meter_status FROM async_task_resource WHERE submission_request_id=?",
            String::class.java, requestId)
        fun age() = pg.db.update("""UPDATE async_task_resource SET next_recovery_at=now(),status_observed_at=now()-interval '5 minutes'
            WHERE submission_request_id=?""",requestId)
        fun bind(attempt: UUID, native: String): Int {
            val start = Instant.now()
            val evidence = MediaSubmission("dashscope-video", requestId.toString(), attempt.toString(), start, start, null, null)
            val publicId = BatchResource.publicId(team.toString(), "media", "supplier-video", native)
            val resource = BatchResource(publicId, "media", "supplier-video", "video", native, "media_task", null, start.toEpochMilli(), evidence)
            return bindSubmission(pg.db, requestId.toString(), attempt.toString(), team, resource, pg.mapper.writeValueAsString(evidence))
        }
    }

    private fun <T> race(work: () -> T): List<T> = Executors.newFixedThreadPool(2).use { pool ->
        val start = CountDownLatch(1)
        val futures = List(2) {
            pool.submit<T> {
                check(start.await(5, TimeUnit.SECONDS))
                work()
            }
        }
        start.countDown()
        futures.map { it.get(10,TimeUnit.SECONDS) }
    }

    @Test
    fun `a rejected media submission needs no usage unless a receipt later proves acceptance`() {
        PostgresFixture.dml().retainingOnFailure { pg ->
            val task = Task(pg)
            assertTrue(task.send(task.first, task.first))
            task.result(task.first, "rejected", 400, "invalid input")
            assertEquals("not_billable", task.metering())
            assertEquals(1, task.bind(task.first, "late-receipt"))
            assertEquals("pending", task.metering())
        }
    }

    @Test
    fun `a final rejection cannot dismiss an earlier ambiguous attempt`() {
        PostgresFixture.dml().retainingOnFailure { pg ->
            val task = Task(pg)
            assertTrue(task.send(task.first, task.first))
            task.result(task.first, "retry_pending", 503, "no acknowledgement")
            task.age()
            val next = UUID.randomUUID()
            assertTrue(task.send(task.first, next))
            task.result(next, "rejected", 429, "quota exhausted")
            assertEquals("acceptance_unknown", task.row()["task_status"])
            assertEquals("pending", task.metering())
            assertEquals(java.sql.Timestamp(0), task.row()["concurrency_released_at"])
        }
    }

    @Test
    fun `archived submission cannot be recovered or dispatched again`() {
        PostgresFixture.dml().use { pg ->
            val task = Task(pg)
            assertTrue(task.send(task.first, task.first))
            task.result(task.first, "retry_pending", 429, "quota exhausted")
            task.age()
            pg.db.update("UPDATE async_task_resource SET deleted=true WHERE submission_request_id=?", task.requestId)

            assertTrue(task.due().isEmpty())
            assertFalse(task.send(task.first, UUID.randomUUID()))
            assertEquals(404, assertThrows(ResponseStatusException::class.java) { task.body() }.statusCode.value())
            assertTrue(task.attempts().isEmpty())
            assertEquals(1, pg.db.queryForObject("SELECT count(*) FROM async_task_attempt WHERE request_id=?", Int::class.java, task.requestId))
        }
    }

    @Test
    fun `two pods share one retry and a missing response stops all further posts`() {
        PostgresFixture.dml().use { pg ->
            val task = Task(pg)
            val first = task.first
            assertTrue(task.due().isEmpty())
            assertTrue(task.send(first,first))
            assertFalse(task.send(first,first))
            task.result(first,"retry_pending",429,"quota exhausted")
            assertEquals(java.sql.Timestamp(0), task.row()["concurrency_released_at"])
            assertEquals("", task.row()["concurrency_release_reason"])
            val next = UUID.randomUUID()
            assertTrue(task.due().isEmpty())
            assertFalse(task.send(first,next))
            assertArrayEquals(task.bytes,task.body())
            val scheduled = task.row()["next_recovery_at"]
            task.result(first,"retry_pending",429,"quota exhausted")
            assertEquals(scheduled,task.row()["next_recovery_at"])

            task.age()
            val claimed = race { task.due() }.flatten().single()
            assertEquals(task.key, claimed.keyId())
            assertEquals(first.toString(),claimed.attemptId())
            assertTrue(claimed.retryPending())
            assertEquals("quota exhausted",claimed.providerMessage())
            assertEquals(1,race { task.send(first,next) }.count { it })
            task.result(first,"rejected",429,"stale")
            task.result(first,"lookup_miss")
            assertEquals("pending_submission",task.row()["task_status"])
            task.result(next,"acceptance_unknown")
            assertEquals("acceptance_unknown",task.row()["task_status"])
            assertEquals(java.sql.Timestamp(0), task.row()["concurrency_released_at"])
            assertEquals(java.sql.Timestamp(0), task.row()["next_recovery_at"])
            assertFalse(task.send(next,UUID.randomUUID()))
            assertTrue(task.due().isEmpty())
            val history = task.attempts()
            assertEquals(listOf(first,next),history.map { it["attempt_id"] })
            assertEquals(listOf(0,1),history.map { it["retry_number"] })
            assertEquals(listOf(429,-1),history.map { it["provider_status"] })
            assertEquals(1, task.bind(next, "recovered-task"))
            val publicId = task.row()["id"] as String
            pg.tx.executeWithoutResult { observeTask(pg.db, publicId, "UNKNOWN") }
            assertEquals(java.sql.Timestamp(0), task.row()["concurrency_released_at"])
            pg.tx.executeWithoutResult { observeTask(pg.db, publicId, "SUCCEEDED") }
            val released = task.row()["concurrency_released_at"]
            assertNotNull(released)
            pg.tx.executeWithoutResult {
                observeTask(pg.db, publicId, "RUNNING")
                observeTask(pg.db, publicId, "SUCCEEDED")
            }
            assertEquals(released, task.row()["concurrency_released_at"])
        }
    }

    @Test
    fun `a callback racing a lookup can schedule a retry and policy withdrawal removes it`() {
        PostgresFixture.dml().use { pg ->
            val task = Task(pg)
            assertTrue(task.send(task.first,task.first))
            task.age()
            assertNotNull(task.due().single().dispatchedAt())
            repeat(2) { task.result(task.first,"lookup_miss") }
            assertArrayEquals(task.bytes,task.body())
            task.result(task.first,"retry_pending",504,"temporarily unavailable")
            assertEquals("retry_pending",task.row()["task_status"])
            task.result(task.first,"acceptance_unknown",503,"stale status")
            assertEquals("retry_pending",task.row()["task_status"])
            task.result(task.first,"acceptance_unknown",504,"temporarily unavailable")
            assertEquals("acceptance_unknown",task.row()["task_status"])
            assertEquals(java.sql.Timestamp(0), task.row()["next_recovery_at"])
        }
    }

    @Test
    fun `late receipts for two distinct supplier tasks retain both attempts and bind one customer task`() {
        PostgresFixture.dml().use { pg ->
            val task = Task(pg)
            val next = UUID.randomUUID()
            assertTrue(task.send(task.first,task.first))
            task.result(task.first,"retry_pending",503,"busy")
            task.age()
            assertTrue(task.send(task.first,next))
            assertEquals(0,task.bind(UUID.randomUUID(),"unknown-attempt"))
            assertEquals(1,task.bind(task.first,"late-original"))
            assertEquals(0,task.bind(next,"second-provider-task"))
            task.result(next,"retry_pending",503,"stale")
            assertEquals("accepted",task.row()["task_status"])
            assertEquals(task.first,task.row()["submission_attempt_id"])
            assertEquals(listOf("late-original","second-provider-task"),task.attempts().map { it["provider_task_id"] })
            assertEquals("second-provider-task", task.row()["conflicting_provider_task_id"])
            pg.tx.executeWithoutResult { observeTask(pg.db, task.row()["id"] as String, "SUCCEEDED") }
            assertEquals(java.sql.Timestamp(0), task.row()["concurrency_released_at"])
        }
    }
}
