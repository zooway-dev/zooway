package org.zooway.control.taskconcurrency

import org.zooway.common.concurrency.CustomerConcurrency
import org.zooway.common.concurrency.ProviderConcurrency
import org.zooway.control.PostgresFixture
import org.zooway.control.api.admin.routing.TaskConcurrencyAdminController
import org.zooway.control.customerconcurrency.CustomerConcurrencyLimitConfig
import org.zooway.control.customerconcurrency.CustomerConcurrencyTest
import org.zooway.control.providerconcurrency.ProviderConcurrencyAllocatorTest
import org.zooway.control.providerconcurrency.noteTaskConcurrencyDemand
import org.zooway.control.taskconcurrency.permit.acquireTaskConcurrency
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.web.server.ResponseStatusException
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

internal class TaskConcurrencyTest {
    private class Jobs(val pg: PostgresFixture) {
        val customer = CustomerConcurrencyTest.Control(pg)

        fun admin() = TaskConcurrencyAdminController(customer.credentials,
            TaskPermitReviewService(TaskPermitReviewManager(TaskPermitRepo(pg.db), pg.tx)))

        fun take(request: UUID, endpoint: String = "ds-flash", key: UUID = customer.key) {
            noteTaskConcurrencyDemand(pg.db, endpoint)
            pg.tx.executeWithoutResult {
                pg.db.update("""INSERT INTO async_task_resource(id,team_id,kind,endpoint_id,public_model,purpose,created_at_ms,submission_request_id)
                    VALUES (?,?,'media',?,'studio-chat','media_task',?,?) ON CONFLICT DO NOTHING""",
                    request.toString(), customer.team, endpoint, System.currentTimeMillis(), request)
                acquireTaskConcurrency(pg.db, request, customer.team, key, "studio-chat", endpoint)
            }
        }

        fun end(request: UUID) = pg.tx.executeWithoutResult { releaseTaskConcurrency(pg.db, request) }
    }

    @Test fun `long jobs and short hot or cold permits spend the same four customer limits through the actual terminal state`() {
        PostgresFixture.open().use { pg ->
            val jobs = Jobs(pg)
            val c = jobs.customer
            val team = c.save(CustomerConcurrencyLimitConfig("team", c.team, limit=1, preallocatePercent=100))
            val key = c.save(CustomerConcurrencyLimitConfig("api_key", c.team, c.key.toString(), 1))
            val model = c.save(CustomerConcurrencyLimitConfig("public_model", c.team, "studio-chat", 1))
            val endpoint = c.save(CustomerConcurrencyLimitConfig("endpoint", c.team, "ds-flash", 1))
            val hot = c.take(c.request("pod-a", team)).leases().single()
            assertTrue(hot.reusable())
            val id = UUID.randomUUID()
            assertEquals("CUSTOMER_REQUEST", assertThrows(TaskConcurrencyDenied::class.java) { jobs.take(id) }.scope)
            c.release("pod-a", CustomerConcurrency.Return(hot.leaseId(), 0))

            val short = c.take(c.request("pod-b", endpoint)).leases().single()
            assertEquals("CUSTOMER_ENDPOINT", assertThrows(TaskConcurrencyDenied::class.java) { jobs.take(id) }.scope)
            c.release("pod-b", CustomerConcurrency.Return(short.leaseId(), 0))
            repeat(2) { jobs.take(id) }
            pg.db.update("UPDATE async_task_resource SET created_at_ms=created_at_ms-3600000 WHERE submission_request_id=?", id)
            pg.partitions().accounts(java.time.Instant.now())
            fun taskPartition() = pg.db.queryForList("""SELECT DISTINCT tableoid::regclass::text FROM customer_concurrency_lease
                WHERE operation_id=(SELECT concurrency_customer_operation_id FROM async_task_resource WHERE submission_request_id=?)""",String::class.java,id).single()!!
            assertEquals("customer_concurrency_lease_open",taskPartition())
            for (dimension in listOf(team, key, model, endpoint)) {
                assertEquals("exhausted", c.secondReplica.acquire(c.internal(), c.request("replacement-pod", dimension)).status())
            }
            assertEquals(4L, pg.db.queryForObject("SELECT count(*) FROM customer_concurrency_lease WHERE remaining>0 AND expires_at_ms>?",
                Long::class.java, System.currentTimeMillis()+86_400_000L))
            repeat(2) { jobs.end(id) }
            assertTrue(taskPartition().startsWith("customer_lease_d_"))
            assertEquals(409, assertThrows(ResponseStatusException::class.java) { jobs.take(id) }.statusCode.value())
            assertEquals("granted", c.take(c.request("replacement-pod", team, key, model, endpoint)).status())
        }
    }

    @Test fun `a durable provider job and short Pod burst leases share the original 80 plus 20 including after refresh`() {
        PostgresFixture.open().use { pg ->
            val jobs = Jobs(pg)
            ProviderConcurrencyAllocatorTest.Control(pg).use { p ->
                p.refresh("gw-a")
                p.refresh("gw-b")
                p.save(100, 80, 100)
                val start = p.refresh("gw-a")
                assertEquals(40, start.resources().getValue("supplier-account").base())
                val first = UUID.randomUUID()
                repeat(2) { jobs.take(first) }
                val burst = p.grant("gw-b", start.round()).share().leases().single()
                assertEquals(19, burst.remaining())
                val second = UUID.randomUUID()
                assertEquals("PROVIDER", assertThrows(TaskConcurrencyDenied::class.java) { jobs.take(second, "ds-pro") }.scope)
                assertEquals(0, pg.db.queryForObject("SELECT count(*) FROM async_task_resource WHERE submission_request_id=?", Int::class.java, second))

                p.reopenMinute()
                val next = p.refresh("gw-a")
                val bases = next.resources().getValue("supplier-account").base() + p.refresh("gw-b").resources().getValue("supplier-account").base()
                assertEquals(79, bases)
                assertEquals("PROVIDER", assertThrows(TaskConcurrencyDenied::class.java) { jobs.take(second, "ds-pro") }.scope)
                assertEquals("exhausted", p.grant("gw-a", next.round()).status())
                pg.db.update("UPDATE provider_concurrency SET base_drain_until_ms=0")
                jobs.take(second, "ds-pro")
                assertEquals("exhausted", p.grant("gw-a", next.round()).status())
                pg.db.update("UPDATE async_task_resource SET deleted=true WHERE submission_request_id=?", first)
                assertEquals(2, pg.db.providerTaskCount("supplier-account").toInt())
                repeat(2) { jobs.end(first) }
                assertEquals("granted", p.grant("gw-a", next.round()).status())
                assertEquals("exhausted", p.grant("gw-a", next.round()).status())
                jobs.end(second)
                assertEquals(0, pg.db.providerTaskCount("supplier-account").toInt())
            }
        }
    }

    @Test fun `a job obtains a fully preallocated provider slot after the former short calls expire and retains it across Pod replacement`() {
        PostgresFixture.open().use { pg ->
            val jobs = Jobs(pg)
            ProviderConcurrencyAllocatorTest.Control(pg).use { p ->
                p.save(1, 100, 1)
                assertEquals(1, p.refresh("old-pod").resources().getValue("supplier-account").base())
                val id = UUID.randomUUID()
                assertEquals(503, assertThrows(TaskConcurrencyDenied::class.java) { jobs.take(id) }.statusCode.value())
                assertEquals(1, p.refresh("old-pod").resources().getValue("supplier-account").base())
                p.reopenMinute()
                assertEquals(0, p.refresh("old-pod").resources().getValue("supplier-account").base())
                assertEquals("PROVIDER", assertThrows(TaskConcurrencyDenied::class.java) { jobs.take(id) }.scope)
                pg.db.update("UPDATE provider_concurrency SET base_drain_until_ms=0")
                jobs.take(id)
                pg.db.update("UPDATE provider_concurrency_pod SET seen_round=0 WHERE pod_id='old-pod'")
                p.reopenMinute()
                val restart = p.refresh("replacement")
                assertEquals(0, restart.resources().getValue("supplier-account").target())
                assertEquals("exhausted", p.grant("replacement", restart.round()).status())
                jobs.end(id)
                assertEquals("granted", p.grant("replacement", restart.round()).status())
            }
        }
    }

    private fun useOnlyAsyncEndpoints(pg: PostgresFixture) {
        pg.db.update("UPDATE catalog_endpoint SET protocols=ARRAY['openai-batch'] WHERE id='ds-flash'")
        pg.db.update("UPDATE catalog_endpoint SET protocols=ARRAY['ark-video','dashscope-video','dashscope-image-async'] WHERE id='ds-pro'")
    }

    @Test fun `an async only provider admits its entire total immediately at the default 80 percent base setting`() {
        PostgresFixture.open().use { pg ->
            val jobs = Jobs(pg)
            useOnlyAsyncEndpoints(pg)
            ProviderConcurrencyAllocatorTest.Control(pg).use { p ->
                p.save(5)
                val round = p.refresh("gw-a")
                assertEquals(0, round.resources().getValue("supplier-account").base())
                val tasks = List(5) { UUID.randomUUID() }
                tasks.forEach { jobs.take(it) }
                val next = UUID.randomUUID()
                assertEquals("PROVIDER", assertThrows(TaskConcurrencyDenied::class.java) { jobs.take(next, "ds-pro") }.scope)
                assertEquals("exhausted", p.grant("gw-a", round.round()).status())
                jobs.end(tasks.first())
                jobs.take(next, "ds-pro")
                assertEquals(5L, pg.db.providerTaskCount("supplier-account"))
            }
        }
    }

    @Test fun `removing the last synchronous protocol retains the published base and existing burst leases until safe to reuse`() {
        PostgresFixture.open().use { pg ->
            val jobs = Jobs(pg)
            ProviderConcurrencyAllocatorTest.Control(pg).use { p ->
                p.save(5)
                val mixed = p.refresh("gw-a")
                assertEquals(4, mixed.resources().getValue("supplier-account").base())
                val burst = p.grant("gw-a", mixed.round()).share().leases().single()
                useOnlyAsyncEndpoints(pg)
                val newTask = UUID.randomUUID()
                assertEquals("PROVIDER", assertThrows(TaskConcurrencyDenied::class.java) { jobs.take(newTask) }.scope)
                p.reopenMinute()
                val pure = p.refresh("gw-a").resources().getValue("supplier-account")
                assertEquals(0, pure.base())
                assertEquals(listOf(burst), pure.leases())
                assertEquals("PROVIDER", assertThrows(TaskConcurrencyDenied::class.java) { jobs.take(newTask) }.scope)
                p.refresh("gw-a", ProviderConcurrency.Return("supplier-account", burst.requestId(), 0))
                jobs.take(newTask)
                assertEquals("PROVIDER", assertThrows(TaskConcurrencyDenied::class.java) { jobs.take(UUID.randomUUID()) }.scope)
                val until = pg.db.queryForObject("SELECT base_drain_until_ms FROM provider_concurrency WHERE provider_concurrency_key='supplier-account'", Long::class.java)!!
                assertTrue(until > System.currentTimeMillis() + 300_000L)
                pg.db.update("UPDATE provider_concurrency SET base_drain_until_ms=0")
                repeat(4) { jobs.take(UUID.randomUUID()) }
                assertEquals(5L, pg.db.providerTaskCount("supplier-account"))
            }
        }
    }

    @Test fun `a task and another Control replica racing for the final shared provider slot admit exactly one`() {
        PostgresFixture.open().retainingOnFailure { pg ->
            val jobs = Jobs(pg)
            ProviderConcurrencyAllocatorTest.Control(pg).use { p -> raceProvider(jobs, p) }
        }
    }

    @Test fun `capacity lent to a different Pod after jobs end cannot be issued again as next minute's base`() {
        PostgresFixture.open().use { pg ->
            val jobs = Jobs(pg)
            ProviderConcurrencyAllocatorTest.Control(pg).use { p ->
                p.refresh("first")
                p.refresh("second")
                p.save(10, 80, 100)
                val tasks = List(5) { UUID.randomUUID() }
                tasks.forEach { jobs.take(it) }
                val current = p.refresh("first")
                assertEquals(2, current.resources().getValue("supplier-account").base())
                tasks.forEach(jobs::end)
                val loan = p.grant("second", current.round()).share().leases().single()
                assertEquals(6, loan.remaining())
                p.reopenMinute()
                assertEquals(2, p.refresh("first").resources().getValue("supplier-account").base())
                assertEquals(8, p.refresh("second").resources().getValue("supplier-account").target())
                assertEquals("PROVIDER", assertThrows(TaskConcurrencyDenied::class.java) { jobs.take(UUID.randomUUID()) }.scope)
                p.refresh("second", ProviderConcurrency.Return("supplier-account", loan.requestId(), 0))
                p.reopenMinute()
                assertEquals(4, p.refresh("first").resources().getValue("supplier-account").base())
            }
        }
    }

    @Test fun `80 live short slots and 20 jobs prevent spending the 16 retired base slots on new short or long work`() {
        PostgresFixture.open().use { pg ->
            val jobs = Jobs(pg)
            ProviderConcurrencyAllocatorTest.Control(pg).use { p ->
                p.refresh("first")
                p.refresh("second")
                p.save(100, 80, 50)
                assertEquals(40, p.refresh("first").resources().getValue("supplier-account").base())
                assertEquals(40, p.refresh("second").resources().getValue("supplier-account").base())
                repeat(20) { jobs.take(UUID.randomUUID()) }
                repeat(2) {
                    p.reopenMinute()
                    val next = p.refresh("first")
                    assertEquals(32, next.resources().getValue("supplier-account").base())
                    assertEquals(32, p.refresh("second").resources().getValue("supplier-account").base())
                    assertEquals(16, pg.db.queryForObject("SELECT draining_base FROM provider_concurrency", Int::class.java))
                    assertEquals("exhausted", p.grant("first", next.round()).status())
                    assertEquals("PROVIDER", assertThrows(TaskConcurrencyDenied::class.java) { jobs.take(UUID.randomUUID()) }.scope)
                }
                pg.db.update("UPDATE provider_concurrency SET base_drain_until_ms=0")
                val now = p.refresh("second")
                assertEquals(8, p.grant("second", now.round()).share().leases().single().remaining())
                repeat(8) { jobs.take(UUID.randomUUID()) }
                assertEquals("PROVIDER", assertThrows(TaskConcurrencyDenied::class.java) { jobs.take(UUID.randomUUID()) }.scope)
                assertEquals("exhausted", p.grant("first", now.round()).status())
            }
        }
    }

    @Test fun `an administrator may release a verified unknown job once without changing its task status or frozen money`() {
        PostgresFixture.open().use { pg ->
            val jobs = Jobs(pg)
            val c = jobs.customer
            val teamRule = c.save(CustomerConcurrencyLimitConfig("team", c.team, limit=1))
            val admin = jobs.admin()
            val id = UUID.randomUUID()
            jobs.take(id)
            pg.db.update("INSERT INTO billing_request(request_id,first_seen_at,team_id,sale_status,hold_team_id,hold_amount,hold_state) VALUES (?,now(),?,'awaiting_usage',?,2,'held')", id.toString(), c.team,c.team)
            pg.db.update("INSERT INTO billing_wallet(team_id,currency,balance,reserved) VALUES (?,'CNY',10,2)", c.team)
            val review = TaskConcurrencyReview("Supplier support confirmed no running job, ticket 174")
            fun rejected(status: Int, action: () -> Unit) = assertEquals(status, assertThrows(ResponseStatusException::class.java, action).statusCode.value())
            rejected(401) { admin.release(c.internal(), id, review) }
            rejected(400) { admin.release(c.operator(), id, TaskConcurrencyReview(" ")) }
            rejected(409) { admin.release(c.operator(), id, review) }
            pg.db.update("UPDATE async_task_resource SET task_status='acceptance_unknown',submission_body=? WHERE submission_request_id=?", byteArrayOf(1), id)
            rejected(409) { admin.release(c.operator(), id, review) }
            pg.db.update("UPDATE async_task_resource SET submission_body=''::bytea WHERE submission_request_id=?", id)
            admin.release(c.operator(), id, review)
            val receipt = pg.db.queryForMap("SELECT task_status,concurrency_released_at,concurrency_release_reason FROM async_task_resource WHERE submission_request_id=?", id)
            assertEquals("acceptance_unknown", receipt["task_status"])
            assertEquals(review.reason, receipt["concurrency_release_reason"])
            assertNotNull(receipt["concurrency_released_at"])
            admin.release(c.operator(), id, review)
            jobs.end(id)
            pg.db.update("UPDATE async_task_resource SET deleted=true WHERE submission_request_id=?", id)
            admin.release(c.operator(), id, review)
            rejected(409) { admin.release(c.operator(), id, TaskConcurrencyReview("a different decision")) }
            assertEquals(receipt, pg.db.queryForMap("SELECT task_status,concurrency_released_at,concurrency_release_reason FROM async_task_resource WHERE submission_request_id=?", id))
            assertEquals("granted", c.take(c.request("gw-b", teamRule)).status())
            assertEquals("held", pg.db.queryForObject("SELECT hold_state FROM billing_request WHERE request_id=?", String::class.java, id.toString()))
            assertEquals(2, pg.db.queryForObject("SELECT reserved FROM billing_wallet WHERE team_id=?", Int::class.java, c.team))
        }
    }

    @Test fun `two different supplier job receipts retain the original slot through the canonical completion until reviewed`() {
        PostgresFixture.open().use { pg ->
            val jobs = Jobs(pg)
            val c = jobs.customer
            val teamRule = c.save(CustomerConcurrencyLimitConfig("team", c.team, limit=1))
            val admin = jobs.admin()
            val id = UUID.randomUUID()
            jobs.take(id)
            pg.db.update("UPDATE async_task_resource SET upstream_id='job-a',conflicting_provider_task_id='job-b',task_status='running' WHERE submission_request_id=?", id)
            val review = TaskConcurrencyReview("Ticket 311 confirmed both provider jobs ended")
            assertEquals(409, assertThrows(ResponseStatusException::class.java) { admin.release(c.operator(), id, review) }.statusCode.value())
            pg.db.update("UPDATE async_task_resource SET task_status='succeeded' WHERE submission_request_id=?", id)
            jobs.end(id)
            assertEquals("exhausted", c.take(c.request("gw-a", teamRule)).status())
            repeat(2) { admin.release(c.operator(), id, review) }
            assertEquals("granted", c.take(c.request("gw-a", teamRule)).status())
        }
    }

    private fun raceProvider(jobs: Jobs, p: ProviderConcurrencyAllocatorTest.Control) {
        p.save(1, 0, 1)
        val round = p.refresh("pod-a").round()
        val id = UUID.randomUUID()
        val grantId = UUID.randomUUID().toString()
        val start = CountDownLatch(1)
        Executors.newFixedThreadPool(2).use { workers ->
            val task = workers.submit<Boolean> {
                check(start.await(5, TimeUnit.SECONDS))
                try {
                    jobs.take(id)
                    true
                } catch (denied: TaskConcurrencyDenied) {
                    assertEquals("PROVIDER", denied.scope)
                    false
                }
            }
            val short = workers.submit<ProviderConcurrency.Reply?> {
                check(start.await(5, TimeUnit.SECONDS))
                try {
                    p.grant("pod-a", round, grantId)
                } catch (busy: ResponseStatusException) {
                    assertEquals(503, busy.statusCode.value())
                    assertEquals("Provider concurrency pool busy", busy.reason)
                    null
                }
            }
            start.countDown()
            val acceptedTask = task.get(8, TimeUnit.SECONDS)
            // NOWAIT can report busy while the job is committing. The same grant ID sees the settled pool.
            val shortResult = short.get(8, TimeUnit.SECONDS) ?: p.grant("pod-a", round, grantId)
            assertEquals(if (acceptedTask) "exhausted" else "granted", shortResult.status())
            assertEquals(if (acceptedTask) 1L else 0L, jobs.pg.db.providerTaskCount("supplier-account"))
        }
    }
}
