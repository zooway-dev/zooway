package org.zooway.control.providerconcurrency

import com.zaxxer.hikari.HikariDataSource
import org.zooway.common.concurrency.ProviderConcurrency.*
import org.zooway.common.metrics.BusinessMetrics
import org.zooway.control.PostgresFixture
import org.zooway.control.accounts.AccountFixture
import org.zooway.control.api.admin.routing.ProviderConcurrencyAdminController
import org.zooway.control.api.internal.routing.ProviderConcurrencyController
import org.zooway.control.asTestOperator
import org.zooway.control.billing.prepaidLeases
import org.zooway.control.billing.wallet.WalletReserveGate
import org.zooway.control.config.PrepaidLeaseSettings
import org.zooway.control.observability.traffic.GrantMetrics
import org.zooway.control.pricing.PricingQuery
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.sql.DataSource
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.mock.env.MockEnvironment
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.transaction.support.TransactionSynchronizationManager
import org.springframework.web.server.ResponseStatusException

internal class ProviderConcurrencyAllocatorTest {
    internal class Control(val pg: PostgresFixture, private val clock: (() -> java.time.Instant)? = null) : AutoCloseable {
        private val limits = ProviderLimitRepo(pg.db)
        val pool = object : ProviderGrantManager(pg.db.dataSource as HikariDataSource) {
            override fun time() = clock?.invoke()?.toEpochMilli() ?: super.time()
        }
        private val adminKey = UUID.randomUUID().toString()
        private val service = UUID.randomUUID().toString()
        private val credentials = AccountFixture(pg.db, pg.tx).credentials(MockEnvironment().withProperty("control.accounts.admin-token", adminKey)
            .withProperty("control.accounts.service-token", service))
        private val manager = object : ProviderConcurrencyManager(limits, pg.tx, pg.mapper) {
            override fun time() = clock?.invoke()?.toEpochMilli() ?: super.time()
        }
        private val api = ProviderConcurrencyController(credentials, ProviderConcurrencyService(manager, pool))
        val admin = ProviderConcurrencyAdminController(credentials, pg.providerPools(limits))
        init {
            pg.partitions().providerGrants(clock?.invoke() ?: java.time.Instant.now())
            // Only real-time races can cross a UTC minute boundary outside the test's control.
            if (clock == null) {
                val left = pg.db.queryForObject("SELECT 60000-mod(floor(extract(epoch FROM clock_timestamp())*1000)::bigint,60000)", Long::class.java)!!
                if (left < 4000) Thread.sleep(left + 5)
            }
        }

        fun withReplica(test: (Control) -> Unit) {
            // Two real pools share a production name in this JVM. Hikari reads the ObjectName
            // format both on registration and on close, so keep it switched for the replica's lifetime.
            val key = "hikaricp.jmx.register2.0"
            val prior = System.getProperty(key)
            System.setProperty(key, (prior != "true").toString())
            try {
                Control(pg, clock).use(test)
            } finally {
                if (prior == null) System.clearProperty(key) else System.setProperty(key, prior)
            }
        }

        private fun request(key: String) = MockHttpServletRequest().apply { addHeader("Authorization", "Bearer $key") }
        fun save(total: Int = 100, base: Int = 80, grantPercent: Int = 1, key: String = "supplier-account",
                 endpoints: List<String> = listOf("ds-flash", "ds-pro")) = edit(key, ProviderConcurrencyConfig(total, base, grantPercent, endpoints))
        fun edit(key: String, patch: ProviderConcurrencyConfig) = pg.tx.executeWithoutResult { admin.save(request(adminKey).asTestOperator(), key, patch) }
        fun remove(key: String) = pg.tx.executeWithoutResult { admin.remove(request(adminKey).asTestOperator(), key) }
        fun refresh(pod: String, vararg returns: Return) = api.refresh(request(service), Refresh(pod, returns.toList()))
        fun report(pod: String, count: Int) = api.refresh(request(service), Refresh(pod, emptyList(), mapOf("supplier-account" to count)))
        fun grant(pod: String, round: Long, id: String = UUID.randomUUID().toString(),
                  key: String = "supplier-account"): Reply = api.grant(request(service), Grant(pod, key, round, id))
        fun reopenMinute() = pg.db.update("UPDATE provider_concurrency SET allocation_round=allocation_round-1,last_update_time=clock_timestamp()")
        override fun close() = pool.close()
    }

    @Test fun `a live SSE grant crosses a minute and target-based partial returns never mint extra slots`() {
        PostgresFixture.open().retainingOnFailure { pg ->
            Control(pg).use { control ->
                for (pod in listOf("p1", "p2", "p3", "p4")) assertTrue(control.refresh(pod).endpoints().isEmpty())
                control.save(grantPercent = 25)
                val initial = control.refresh("p1")
                assertEquals(mapOf("ds-flash" to "supplier-account", "ds-pro" to "supplier-account"), initial.endpoints())
                assertEquals(20, initial.resources().getValue("supplier-account").base())
                val round = initial.round()
                val id = UUID.randomUUID().toString()
                val award = control.grant("p1", round, id)
                val lease = award.share().leases().single()
                assertEquals(25, award.share().target())
                assertEquals(305_000L, lease.expiresAtMs() - lease.grantedAtMs())
                assertEquals(lease, control.grant("p1", round, id).share().leases().single())
                for ((pod, slots) in listOf("p2" to 4, "p3" to 3, "p4" to 2, "p2" to 2, "p2" to 1, "p2" to 1, "p2" to 1, "p2" to 1)) {
                    val requestId = UUID.randomUUID().toString()
                    assertEquals(slots, control.grant(pod, round, requestId).share().leases().single { it.requestId() == requestId }.remaining())
                }
                val denied = UUID.randomUUID().toString()
                assertEquals("exhausted", control.grant("p3", round, denied).status())

                control.reopenMinute()
                val current = control.refresh("p1")
                assertTrue(current.version() > award.version())
                assertEquals(lease, current.resources().getValue("supplier-account").leases().single())
                val returned = Return("supplier-account", id, 3)
                repeat(2) { assertEquals(23, control.refresh("p1", returned).resources().getValue("supplier-account").target()) }
                assertEquals("exhausted", control.grant("p3", current.round(), denied).status())
                val more = control.grant("p4", current.round()).share().leases()
                assertEquals(3, more.sumOf { it.remaining() })

                pg.db.update("UPDATE provider_concurrency_grant SET expires_at_ms=0,last_update_time=clock_timestamp() WHERE request_id=?", UUID.fromString(id))
                val expired = control.refresh("p1", returned)
                assertEquals(20, expired.resources().getValue("supplier-account").target())
                assertEquals("stale", control.grant("p1", current.round(), id).status())
                assertEquals(21, control.grant("p1", current.round()).share().target())
            }
        }
    }

    @Test fun `new members wait for the next base allocation and a larger base absorbs live grants`() {
        PostgresFixture.open().use { pg ->
            Control(pg).use { control ->
                control.save(10, 50, 100)
                val first = control.refresh("a")
                assertEquals(5, first.resources().getValue("supplier-account").base())
                assertEquals(0, control.refresh("b").resources().getValue("supplier-account").base())
                val id = UUID.randomUUID().toString()
                control.grant("b", first.round(), id)
                control.reopenMinute()
                val second = control.refresh("b").resources().getValue("supplier-account")
                assertTrue(second.base() in 2..3)
                assertEquals(5, second.target())
                assertEquals(5 - second.base(), second.leases().single().remaining())
                assertEquals("stale", control.grant("b", first.round() - 1).status())
                assertEquals(409, assertThrows(ResponseStatusException::class.java) { control.grant("a", first.round(), id) }.statusCode.value())
            }
        }
    }

    @Test fun `each new approval uses the current available percentage and even the largest pool cannot overflow`() {
        PostgresFixture.open().retainingOnFailure { pg -> Control(pg).use(::verifyPercentLimits) }
    }

    @Test fun `a pool rollover consumes each Pod's oldest grants and repeated returns take the smallest remainder`() {
        PostgresFixture.open().retainingOnFailure { pg -> Control(pg).use { c ->
            val pool = "supplier-account"
            c.save(total=30,base=0,grantPercent=25)
            c.refresh("a")
            c.refresh("b")
            c.reopenMinute()
            val round = c.refresh("a").round()
            val ids = (1L..4L).map { UUID(0,it).toString() }
            c.grant("a",round,ids[0])
            c.grant("b",round,ids[1])
            c.grant("a",round,ids[2])
            c.grant("b",round,ids[3])
            val a = c.refresh("a",Return(pool,ids[0],5),Return(pool,ids[0],2),Return(pool,ids[0],4))
            assertEquals(2,a.resources().getValue(pool).leases().first { it.requestId()==ids[0] }.remaining())
            c.refresh("b",Return(pool,ids[1],1))
            c.edit(pool,ProviderConcurrencyConfig(basePercent=27))
            c.reopenMinute()
            val newA = c.refresh("a").resources().getValue(pool)
            val newB = c.refresh("b").resources().getValue(pool)
            assertEquals(4,newA.base())
            assertEquals(4,newB.base())
            assertEquals(mapOf(ids[2] to 2),newA.leases().associate { it.requestId() to it.remaining() })
            assertTrue(newB.leases().isEmpty())
        } }
    }

    @Test fun `a failed pool replacement keeps every original binding and deleting a pool frees its endpoints`() {
        PostgresFixture.open().retainingOnFailure { pg -> Control(pg).use(::verifyBindings) }
    }

    private fun verifyBindings(control: Control) {
        control.save(key = "a", endpoints = listOf("ds-flash"))
        control.save(key = "b", endpoints = listOf("ds-pro"))
        fun replace(vararg endpoints: String) = control.save(total = 8, key = "b", endpoints = endpoints.toList())
        assertEquals(409, assertThrows(ResponseStatusException::class.java) { replace("ds-flash") }.statusCode.value())
        assertEquals(400, assertThrows(ResponseStatusException::class.java) { replace("ds-pro", "absent") }.statusCode.value())
        assertEquals(100, control.pg.db.queryForObject("SELECT total FROM provider_concurrency WHERE provider_concurrency_key='b'", Int::class.java))
        assertEquals(mapOf("ds-flash" to "a", "ds-pro" to "b"), control.refresh("pod").endpoints())
        control.remove("a")
        replace("ds-pro", "ds-flash")
        assertEquals(mapOf("ds-flash" to "b", "ds-pro" to "b"), control.refresh("pod").endpoints())
        replace("ds-flash")
        assertEquals("", control.pg.db.queryForObject("SELECT provider_concurrency_key FROM catalog_endpoint WHERE id='ds-pro'", String::class.java))
    }

    @Test fun `capacity and binding edits keep all other settings and a new pool requires endpoints`() {
        PostgresFixture.open().retainingOnFailure { pg -> Control(pg).use { control ->
            fun config() = pg.db.queryForObject("SELECT ARRAY[total,base_percent,grant_percent]::text FROM provider_concurrency WHERE provider_concurrency_key='a'", String::class.java)
            val patch = ProviderConcurrencyConfig(grantPercent = 25)
            assertEquals(400, assertThrows(ResponseStatusException::class.java) { control.edit("a", patch) }.statusCode.value())
            control.edit("a", ProviderConcurrencyConfig(endpoints = listOf("ds-flash")))
            assertEquals("{100,80,1}", config())
            control.edit("a", patch)
            control.edit("a", ProviderConcurrencyConfig(total = 77, basePercent = 40))
            control.edit("a", ProviderConcurrencyConfig(endpoints = listOf("ds-pro")))
            assertEquals("{77,40,25}", config())
            assertEquals(mapOf("ds-pro" to "a"), control.refresh("pod").endpoints())
            control.remove("a")
            assertEquals(400, assertThrows(ResponseStatusException::class.java) { control.edit("a", patch) }.statusCode.value())
            control.edit("a", ProviderConcurrencyConfig(endpoints = listOf("ds-flash")))
            assertEquals("{100,80,1}", config())
        } }
    }

    @Test fun `a locked pool defers its return and rollover while an independent pool publishes and grants`() {
        PostgresFixture.open().retainingOnFailure { pg -> Control(pg).use(::verifyIndependentPools) }
    }

    private fun verifyIndependentPools(control: Control) {
        control.save(key = "a", endpoints = listOf("ds-flash"))
        control.save(key = "b", endpoints = listOf("ds-pro"))
        val round = control.refresh("pod").round()
        val approved = control.grant("pod", round, key = "a").share().leases().single()
        val giveBack = Return("a", approved.requestId(), 0)
        control.reopenMinute()
        Executors.newSingleThreadExecutor().use { worker ->
            control.pg.tx.executeWithoutResult {
                control.pg.db.queryForObject("SELECT total FROM provider_concurrency WHERE provider_concurrency_key='a' FOR UPDATE", Int::class.java)
                worker.submit { verifySkippedPool(control, round, giveBack, approved) }.get(3, TimeUnit.SECONDS)
            }
        }
        val recovered = control.refresh("pod", giveBack).resources().getValue("a")
        assertTrue(recovered.leases().isEmpty())
        assertEquals((round + 2) * 60_000, recovered.baseValidUntilMs())
    }

    private fun verifySkippedPool(control: Control, round: Long, giveBack: Return, approved: Lease) {
        val snapshot = control.refresh("pod", giveBack)
        val a = snapshot.resources().getValue("a")
        assertEquals("a", snapshot.endpoints()["ds-flash"])
        assertEquals(80, a.base())
        assertEquals((round + 1) * 60_000, a.baseValidUntilMs())
        assertEquals(listOf(approved), a.leases())
        assertEquals((round + 2) * 60_000, snapshot.resources().getValue("b").baseValidUntilMs())
        assertEquals(503, assertThrows(ResponseStatusException::class.java) { control.grant("pod", round, key = "a") }.statusCode.value())
        assertEquals("granted", control.grant("pod", round, key = "b").status())
    }

    private fun verifyPercentLimits(control: Control) {
        for (invalid in listOf(-1, 0, 101)) {
            assertEquals(400, assertThrows(ResponseStatusException::class.java) { control.save(grantPercent = invalid) }.statusCode.value())
        }
        control.save(201, 0)
        val initial = control.refresh("solo")
        val id = UUID.randomUUID().toString()
        val first = control.grant("solo", initial.round(), id).share().leases().single()
        assertEquals(3, first.remaining())
        assertEquals(5, control.grant("solo", initial.round()).share().target())
        control.save(201, 0, 50)
        assertEquals(first, control.grant("solo", initial.round(), id).share().leases().single { it.requestId() == id })
        assertEquals(103, control.grant("solo", initial.round()).share().target())

        control.save(Int.MAX_VALUE, 80, 100)
        control.reopenMinute()
        val expanded = control.refresh("solo")
        val base = expanded.resources().getValue("supplier-account").base()
        assertEquals(1_717_986_917, base)
        val max = control.grant("solo", expanded.round())
        assertEquals(Int.MAX_VALUE - base, max.share().leases().single().remaining())
        assertEquals(Int.MAX_VALUE, max.share().target())
        assertEquals("exhausted", control.grant("solo", expanded.round()).status())
    }

    @Test fun `the fourth supplement gets an immediate busy response while the normal pool still serves snapshots`() {
        PostgresFixture.open().retainingOnFailure { pg ->
            val leases = prepaidLeases(pg.db, pg.tx, PricingQuery(pg.db), PrepaidLeaseSettings())
            val metrics = GrantMetrics(WalletReserveGate(1, 0, java.time.Duration.ofSeconds(1)), leases)
            try {
                assertEquals(0L, BusinessMetrics.snapshot().getValue("control").getValue("prepaid_lease_strict_team_cap_total"))
                fun rejected() = BusinessMetrics.snapshot().getValue("control").getValue("provider_grants_busy_total")
                val before = rejected()
                Control(pg).use(::verifyBusyPool)
                assertEquals(before+1,rejected())
            } finally {
                metrics.stop()
            }
        }
    }

    private fun verifyBusyPool(control: Control) {
        val threeInDb = CountDownLatch(3)
        val release = CountDownLatch(1)
        Executors.newFixedThreadPool(3).use { workers ->
            val issued = List(3) { workers.submit { holdConnection(control.pool, threeInDb, release) } }
            try {
                assertTrue(threeInDb.await(5, TimeUnit.SECONDS))
                val snapshot = control.refresh("independent")
                val busy = assertThrows(ResponseStatusException::class.java) { control.grant("independent", snapshot.round()) }
                assertEquals(503, busy.statusCode.value())
            } finally { release.countDown() }
            issued.forEach { it.get(5, TimeUnit.SECONDS) }
        }
    }

    @Test fun `two Control replicas cannot overspend the last slots or duplicate a replayed approval`() {
        PostgresFixture.open().use { pg ->
            Control(pg).use { a -> a.withReplica { b -> verifyReplicaGrants(a, b) } }
        }
    }

    private fun verifyReplicaGrants(a: Control, b: Control) {
        a.save(1, 0)
        val round = a.refresh("pod").round()
        val firstId = UUID.randomUUID().toString()
        val secondId = UUID.randomUUID().toString()
        val competing = race({ a.grant("pod", round, firstId) }, { b.grant("pod", round, secondId) })
        assertEquals(listOf("exhausted", "granted"), competing.map { it.status() }.sorted())
        val first = competing.single { it.status()=="granted" }.share().leases().single()
        a.refresh("pod", Return("supplier-account", first.requestId(), 0))
        val duplicate = UUID.randomUUID().toString()
        val retried = race({ a.grant("pod", round, duplicate) }, { b.grant("pod", round, duplicate) })
        assertTrue(retried.all { it.status()=="granted" && it.share().target()==1 })
        assertEquals(retried.first().share().leases(), retried.last().share().leases())
    }

    private fun race(first: () -> Reply, second: () -> Reply): List<Reply> = Executors.newFixedThreadPool(2).use { workers ->
        val gate = CountDownLatch(1)
        val operations = listOf(first, second)
        val results = operations.map { operation -> workers.submit<Reply?> {
            check(gate.await(5, TimeUnit.SECONDS))
            try {
                operation()
            } catch (busy: ResponseStatusException) {
                assertEquals(503, busy.statusCode.value())
                null
            }
        } }
        gate.countDown()
        val replies = results.map { it.get(5, TimeUnit.SECONDS) }
        assertTrue(replies.any { it != null })
        // NOWAIT contenders retry the same ID once the winning transaction has committed.
        replies.mapIndexed { i, reply -> reply ?: operations[i]() }
    }

    private fun holdConnection(pool: ProviderGrantManager, inDb: CountDownLatch, release: CountDownLatch) = pool.transact {
        // This worker has only the grant transaction. Run the probe on its bound connection.
        val source = TransactionSynchronizationManager.getResourceMap().keys.filterIsInstance<DataSource>().single()
        JdbcTemplate(source).queryForObject("SELECT 1", Int::class.java)
        inDb.countDown()
        check(release.await(7, TimeUnit.SECONDS))
    }
}
