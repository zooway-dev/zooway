package org.zooway.control.customerconcurrency

import org.zooway.common.concurrency.CustomerConcurrency.*
import org.zooway.control.PostgresFixture
import org.zooway.control.accounts.AccountFixture
import org.zooway.control.accounts.credentialDigest
import org.zooway.control.accounts.operations.teamConcurrency
import org.zooway.control.api.admin.routing.CustomerConcurrencyLimitAdminController
import org.zooway.control.api.internal.access.GatewayAccessController
import org.zooway.control.api.internal.routing.CustomerConcurrencyController
import org.zooway.control.asTestOperator
import org.zooway.control.config.DeploymentTime
import org.zooway.control.customerconcurrency.store.CustomerLimitRepo
import org.zooway.control.customerconcurrency.store.customerConcurrencyLimits
import java.time.Instant
import java.time.LocalDate
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.mock.env.MockEnvironment
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.support.TransactionTemplate
import org.springframework.web.server.ResponseStatusException

internal class CustomerConcurrencyTest {
    internal class Control(val pg: PostgresFixture, val clock: (() -> Long)? = null) {
        val team = UUID.randomUUID()
        val key = UUID.randomUUID()
        private val adminToken = UUID.randomUUID().toString()
        private val serviceToken = UUID.randomUUID().toString()
        val credentials = AccountFixture(pg.db, pg.tx).credentials(MockEnvironment().withProperty("control.accounts.admin-token", adminToken)
            .withProperty("control.accounts.service-token", serviceToken))
        private val limits = CustomerLimitRepo(pg.db)
        val admin = CustomerConcurrencyLimitAdminController(credentials, CustomerLimitService(limits, CustomerLimitManager(limits)))
        val allocation = replica(pg.tx)
        val allocator = CustomerConcurrencyController(credentials, allocation)
        // A deployment may default other account transactions to repeatable-read. Admission must still
        // observe grants committed by a replica it waited for at the rule's row lock.
        val secondReplica = CustomerConcurrencyController(credentials, replica(TransactionTemplate(pg.tx.transactionManager!!).apply {
            isolationLevel = TransactionDefinition.ISOLATION_REPEATABLE_READ
        }))
        private fun replica(tx: TransactionTemplate) = CustomerConcurrencyService(
            object : CustomerConcurrencyManager(CustomerLimitRepo(pg.db), tx) {
                override fun databaseNow() = clock?.invoke() ?: super.databaseNow()
            }
        )
        val access = GatewayAccessController(credentials, AccountFixture(pg.db, pg.tx).gatewayAccess)
        private fun auth(token: String) = MockHttpServletRequest().also { it.addHeader("Authorization", "Bearer $token") }
        fun operator() = auth(adminToken).asTestOperator()
        fun internal() = auth(serviceToken)
        init {
            val user = UUID.randomUUID()
            pg.db.update("INSERT INTO account_user(id,login,password_hash) VALUES (?,?,?)", user, "tenant", "test")
            pg.db.update("INSERT INTO account_team(id,name) VALUES (?,?)", team, "studio")
            pg.db.update("INSERT INTO account_member(user_id,team_id) VALUES (?,?)", user, team)
            pg.db.update("INSERT INTO account_api_key(id,digest,name,user_id,team_id) VALUES (?,?,?,?,?)",
                key, credentialDigest(key.toString()), "jobs", user, team)
            pg.db.update("UPDATE account_team SET granted_models=ARRAY['studio-chat'] WHERE id=?", team)
        }
        fun save(config: CustomerConcurrencyLimitConfig, id: UUID = UUID.randomUUID()): Need {
            pg.tx.executeWithoutResult { admin.save(operator(), id, config) }
            return pg.db.customerConcurrencyLimits().single { it.ruleId() == id }.let { Need(id, it.revision()) }
        }
        fun request(pod: String, vararg rules: Need) =
            Acquire(pod, UUID.randomUUID(), System.currentTimeMillis() + 280_000, rules.toList())
        fun take(request: Acquire) = allocator.acquire(internal(), request)
        fun release(pod: String, vararg leases: Return) = allocator.release(internal(), Release(pod, leases.toList()))
        fun storedLeases() = pg.db.queryForObject("SELECT count(*) FROM customer_concurrency_lease", Int::class.java)
    }

    @Test fun `operator rules identify exact team scopes and reach the runtime access snapshot`() {
        PostgresFixture.open().use { pg ->
            val c = Control(pg)
            val teamConfig = CustomerConcurrencyLimitConfig("team", c.team, limit=9)
            val teamRule = c.save(teamConfig)
            assertEquals(teamRule, c.save(teamConfig, teamRule.ruleId()))
            val key = c.save(teamConfig.copy(scope="api_key", target=c.key.toString()))
            val model = c.save(teamConfig.copy(scope="public_model", target="studio-chat"))
            val endpoint = c.save(teamConfig.copy(scope="endpoint", target="ds-flash"))
            val rules = c.access.access(c.internal()).body!!.customerConcurrencyLimits()
            assertEquals(c.admin.list(c.operator()), rules)
            assertEquals(setOf(teamRule,key,model,endpoint), rules.map { Need(it.ruleId(), it.revision()) }.toSet())
            assertEquals(null, rules.single { it.scope() == "team" }.target())
            assertTrue(rules.all { it.preallocatePercent() == 0 && it.batchSize() == 5 && it.teamId() == c.team })
            assertStatus(401) { c.admin.list(c.internal()) }
            assertStatus(400) { c.save(teamConfig.copy(scope="api_key", target=UUID.randomUUID().toString())) }
            assertStatus(400) { c.save(teamConfig.copy(scope="endpoint", target="missing-endpoint")) }
            assertStatus(400) { c.save(teamConfig.copy(preallocatePercent=101)) }
            assertStatus(409) { c.save(teamConfig) }
            assertStatus(409) { c.save(teamConfig.copy(scope="endpoint", target="ds-pro"), teamRule.ruleId()) }
            c.admin.remove(c.operator(), key.ruleId())
            assertFalse(c.access.access(c.internal()).body!!.customerConcurrencyLimits().any { it.ruleId() == key.ruleId() })
            assertEquals("stale", c.take(c.request("one", key)).status())
        }
    }

    @Test fun `hot batches and cold on-demand rights share the same limit without stranding a full group`() {
        PostgresFixture.open().use { pg ->
            val c = Control(pg)
            val team = c.save(CustomerConcurrencyLimitConfig("team", c.team, limit=5, preallocatePercent=40, batchSize=10))
            val key = c.save(CustomerConcurrencyLimitConfig("api_key", c.team, c.key.toString(), 1))
            val original = c.request("pod-a", team, key)
            val grant = c.take(original)
            assertEquals(grant, c.secondReplica.acquire(c.internal(), original))
            assertStatus(409) { c.take(Acquire("pod-b", original.operationId(), original.deadlineMs(), original.rules())) }
            assertStatus(409) { c.take(Acquire("pod-a", original.operationId(), original.deadlineMs(), listOf(team))) }
            val hot = grant.leases().single { it.ruleId() == team.ruleId() }
            val cold = grant.leases().single { it.ruleId() == key.ruleId() }
            assertTrue(hot.reusable())
            assertEquals(2, hot.slots())
            assertEquals(305_000, hot.expiresAtMs() - hot.availableUntilMs())
            assertFalse(cold.reusable())
            assertEquals(original.deadlineMs(), cold.expiresAtMs())
            val rejected = c.take(c.request("pod-b", team, key))
            assertEquals("exhausted", rejected.status())
            assertEquals(key.ruleId(), rejected.blockedRuleId())
            assertEquals(2, c.storedLeases())
            c.release("pod-b", Return(cold.leaseId(), 0))
            assertEquals("exhausted", c.take(c.request("pod-b", key)).status())
            repeat(2) { c.release("pod-a", Return(cold.leaseId(), 0)) }
            assertEquals("stale", c.take(original).status())
            assertEquals("granted", c.take(c.request("pod-b", key)).status())
            repeat(3) {
                val unit = c.take(c.request("new-pod-$it", team)).leases().single()
                assertFalse(unit.reusable())
                assertEquals(1, unit.slots())
            }
            assertEquals("exhausted", c.take(c.request("overflow", team)).status())
            c.release("pod-a", Return(hot.leaseId(), 1))
            c.release("pod-a", Return(hot.leaseId(), 2))
            val replacement = c.take(c.request("pod-b", team)).leases().single()
            assertTrue(replacement.reusable())
            assertEquals(1, replacement.slots())
            assertEquals("exhausted", c.take(c.request("overflow", team)).status())
        }
    }

    @Test fun `portal counts actual hot use plus one-use and job leases and preserves unknown observations`() {
        PostgresFixture.open().use { pg ->
            val c = Control(pg)
            val rule = c.save(CustomerConcurrencyLimitConfig("team", c.team, limit=8, preallocatePercent=50, batchSize=2))
            fun row() = pg.db.teamConcurrency(c.team).single()
            fun read() = row()["currentInFlight"] as Long?
            assertEquals(0L, read())
            assertTrue(pg.db.teamConcurrency(UUID.randomUUID()).isEmpty())
            val a = c.take(c.request("a", rule)).leases().single()
            val b = c.take(c.request("b", rule)).leases().single()
            val cold = c.take(c.request("c", rule)).leases().single()
            // A task occupies its single durable lease until its own finalization transaction.
            val task = c.take(c.request("task", rule)).leases().single()
            pg.db.update("UPDATE customer_concurrency_lease SET expires_at_ms=?,operation_expires_at_ms=? WHERE lease_id=?",
                Long.MAX_VALUE, Long.MAX_VALUE, task.leaseId())
            assertFalse(cold.reusable())
            assertEquals(-1L, read())
            val at = System.currentTimeMillis()-2000L
            fun sample(pod: String, lease: Lease, count: Int, stamp: Long) =
                c.allocator.report(c.internal(), UsageSample(pod, stamp, listOf(LeaseUse(lease.leaseId(), count))))
            sample("a", a, 1, at)
            sample("a", b, 1, at)
            assertEquals(-1L, read())
            sample("b", b, 0, at)
            assertEquals(3L, read())
            sample("a", a, 2, at-1)
            sample("b", b, 0, at)
            assertEquals(3L, read())
            sample("b", b, 1, at+1)
            assertEquals(4L, read())
            pg.db.update("UPDATE customer_concurrency_lease SET sampled_at=now()-interval '46 seconds' WHERE lease_id=?", b.leaseId())
            assertEquals(-1L, read())
            assertNotNull(row()["sampledAt"])
            pg.db.update("UPDATE customer_concurrency_lease SET available_until_ms=1,expires_at_ms=? WHERE lease_id=?",
                System.currentTimeMillis()-1000, b.leaseId())
            assertEquals(3L, read())
            c.release("a", Return(a.leaseId(),0))
            c.release("c", Return(cold.leaseId(),0))
            assertEquals(1L, read())
            c.release("task", Return(task.leaseId(),0))
            assertEquals(0L, read())
        }
    }

    @Test fun `other teams keep independent capacity and long request deadlines are fully covered`() {
        PostgresFixture.open().use { pg ->
            val c = Control(pg)
            val secondTeam = UUID.randomUUID()
            pg.db.update("INSERT INTO account_team(id,name) VALUES (?,?)", secondTeam, "second")
            val policy = CustomerConcurrencyLimitConfig("team", c.team, limit=1, preallocatePercent=100)
            val first = c.save(policy)
            val second = c.save(policy.copy(teamId=secondTeam))
            assertStatus(400) { c.take(c.request("pod", first, second)) }
            val deadline = System.currentTimeMillis() + 450_000
            val request = Acquire("pod-1", UUID.randomUUID(), deadline, listOf(first))
            val hot = c.take(request).leases().single()
            assertTrue(hot.reusable())
            assertEquals(deadline, hot.expiresAtMs())
            assertEquals("exhausted", c.take(c.request("pod-2", first)).status())
            assertEquals("granted", c.take(c.request("pod-2", second)).status())
        }
    }

    @Test fun `replicas acquire overlapping limits in either order and cannot grant the last place twice`() {
        PostgresFixture.open().use { pg ->
            val c = Control(pg)
            val team = c.save(CustomerConcurrencyLimitConfig("team", c.team, limit=2))
            val model = c.save(CustomerConcurrencyLimitConfig("public_model", c.team, "studio-chat", 2))
            val pool = Executors.newFixedThreadPool(8)
            val start = CountDownLatch(1)
            try {
                val claims = (0 until 8).map {
                    val api = if (it % 2 == 0) c.allocator else c.secondReplica
                    val request = if (it % 2 == 0) c.request("pod-$it", team, model) else c.request("pod-$it", model, team)
                    pool.submit<Reply> {
                        start.await()
                        api.acquire(c.internal(), request)
                    }
                }
                start.countDown()
                val replies = claims.map { it.get(10, TimeUnit.SECONDS) }
                assertEquals(2, replies.count { it.status() == "granted" && it.leases().size == 2 })
                assertEquals(6, replies.count { it.status() == "exhausted" && it.leases().isEmpty() })
                assertEquals(4, c.storedLeases())
            } finally {
                start.countDown()
                pool.shutdownNow()
            }
        }
    }

    @Test fun `a locked rule releases the waiting Control connection when the request expires`() {
        PostgresFixture.open().use { pg ->
            val c = Control(pg)
            val rule = c.save(CustomerConcurrencyLimitConfig("team", c.team, limit=1))
            val worker = Executors.newSingleThreadExecutor()
            try {
                pg.tx.executeWithoutResult {
                    pg.db.queryForObject("SELECT rule_id FROM customer_concurrency_limit WHERE rule_id=? FOR UPDATE", UUID::class.java, rule.ruleId())
                    val request = Acquire("waiting", UUID.randomUUID(), System.currentTimeMillis() + 500, listOf(rule))
                    val blocked = worker.submit<Reply> { c.take(request) }
                    assertEquals("stale", blocked.get(4, TimeUnit.SECONDS).status())
                    assertEquals(0, c.storedLeases())
                }
            } finally {
                worker.shutdownNow()
            }
            assertEquals("granted", c.take(c.request("next", rule)).status())
        }
    }

    @Test fun `policy reductions drain old rights before reissue and expired operations cannot resurrect them`() {
        PostgresFixture.open().use { pg ->
            val c = Control(pg)
            val config = CustomerConcurrencyLimitConfig("team", c.team, limit=Int.MAX_VALUE, preallocatePercent=100, batchSize=Int.MAX_VALUE)
            val original = c.save(config)
            val claim = c.request("first", original)
            val lease = c.take(claim).leases().single()
            assertEquals(Int.MAX_VALUE, lease.slots())
            val reduced = c.save(config.copy(limit=1, preallocatePercent=0), original.ruleId())
            assertEquals("stale", c.take(claim).status())
            assertEquals("exhausted", c.take(c.request("second", reduced)).status())
            c.admin.remove(c.operator(), original.ruleId())
            val restored = c.save(config.copy(limit=1, preallocatePercent=0), original.ruleId())
            assertTrue(restored.revision() > reduced.revision())
            assertEquals("exhausted", c.take(c.request("second", restored)).status())
            val now = Instant.now()
            val old = now.minusSeconds(3 * 86400L)
            pg.partitions().accounts(old,dropExpired=false)
            pg.db.update("""UPDATE customer_concurrency_lease SET available_until_ms=1,deadline_ms=1,expires_at_ms=?,
                operation_expires_at_ms=? WHERE lease_id=?""", old.toEpochMilli(), old.toEpochMilli(), lease.leaseId())
            assertEquals("granted", c.take(c.request("second", restored)).status())
            pg.partitions().accounts(now)
            c.release("first", Return(lease.leaseId(), 0))
            assertEquals("stale", c.take(Acquire("first", claim.operationId(), 1, listOf(restored))).status())
            assertEquals(1, c.storedLeases())
            assertEquals(0, pg.db.queryForObject("SELECT count(*) FROM customer_concurrency_lease WHERE operation_id=?", Int::class.java, claim.operationId()))
        }
    }

    @Test fun `two Controls replay and return one grant across midnight and clean only expired days`() {
        PostgresFixture.open().retainingOnFailure { pg ->
            val midnight = LocalDate.now(DeploymentTime.zone).plusDays(1).atStartOfDay(DeploymentTime.zone).toInstant()
            var time = midnight.minusSeconds(20)
            val c = Control(pg) { time.toEpochMilli() }
            val rule = c.save(CustomerConcurrencyLimitConfig("team",c.team,limit=1))
            fun request(seconds: Long) = Acquire("pod-a",UUID.randomUUID(),midnight.plusSeconds(seconds).toEpochMilli(),listOf(rule))
            val old = request(-10)
            assertEquals("granted",c.take(old).status())
            time = midnight.minusSeconds(1)
            val original = request(200)
            val granted = c.take(original)
            val lease = granted.leases().single()
            fun child(op: UUID) = pg.db.queryForObject("SELECT tableoid::regclass::text FROM customer_concurrency_lease WHERE operation_id=?",
                String::class.java, op)!!
            val previous = child(old.operationId())
            val current = child(original.operationId())
            assertNotEquals(previous,current)
            time = midnight.plusSeconds(1)
            assertEquals(granted,c.secondReplica.acquire(c.internal(),original))
            assertEquals("exhausted",c.take(request(201)).status())
            c.secondReplica.release(c.internal(),Release("pod-a",listOf(Return(lease.leaseId(),0))))
            val replacement = c.take(request(202))
            assertEquals("granted",replacement.status())
            c.release("pod-a",Return(lease.leaseId(),0))
            assertEquals("stale",c.take(original).status())
            assertEquals("exhausted",c.take(request(203)).status())
            assertEquals(1,pg.db.queryForObject("SELECT count(*) FROM customer_concurrency_lease WHERE operation_id=? AND remaining=0",
                Int::class.java,original.operationId()))
            time = midnight.plusSeconds(27*3600)
            pg.partitions().accounts(time)
            fun attached(name: String) = pg.db.queryForObject("SELECT to_regclass(?) IS NOT NULL", Boolean::class.java,name)
            assertEquals(false,attached(previous))
            assertEquals(true,attached(current))
            time = midnight.plusSeconds(51*3600)
            pg.partitions().accounts(time)
            assertEquals(false,attached(current))
            assertEquals("stale",c.take(original).status())
            c.release("pod-a",Return(lease.leaseId(),0))
            assertEquals(0,c.storedLeases())
        }
    }

    @Test fun `rules expiring on different days release their own capacity and retire the full operation together`() {
        PostgresFixture.open().retainingOnFailure { pg ->
            val midnight = LocalDate.now(DeploymentTime.zone).plusDays(1).atStartOfDay(DeploymentTime.zone).toInstant()
            var time = midnight.minusSeconds(120)
            val c = Control(pg) { time.toEpochMilli() }
            val team = c.save(CustomerConcurrencyLimitConfig("team", c.team, limit=1, preallocatePercent=100))
            val key = c.save(CustomerConcurrencyLimitConfig("api_key", c.team, c.key.toString(), limit=1))
            val request = Acquire("pod-a", UUID.randomUUID(), midnight.minusSeconds(10).toEpochMilli(), listOf(team,key))
            val granted = c.take(request)
            assertEquals(granted, c.secondReplica.acquire(c.internal(), request))
            val expiries = granted.leases().associate { it.ruleId() to it.expiresAtMs() }
            assertTrue(expiries.getValue(key.ruleId()) < midnight.toEpochMilli())
            assertTrue(expiries.getValue(team.ruleId()) > midnight.toEpochMilli())
            assertStatus(409) { c.take(Acquire("pod-a", request.operationId(), request.deadlineMs(), listOf(team))) }

            time = midnight.plusSeconds(1)
            fun next(rule: Need) = Acquire("pod-b", UUID.randomUUID(), midnight.plusSeconds(90).toEpochMilli(), listOf(rule))
            assertEquals("granted", c.take(next(key)).status())
            assertEquals("exhausted", c.take(next(team)).status())
            pg.partitions().accounts(midnight.plusSeconds(27 * 3600))
            val retained = pg.db.queryForList("""SELECT operation_expires_at_ms FROM customer_concurrency_lease
                WHERE operation_id=?""", Long::class.java, request.operationId())
            assertEquals(listOf(expiries.getValue(team.ruleId()), expiries.getValue(team.ruleId())), retained)
            pg.partitions().accounts(midnight.plusSeconds(51 * 3600))
            assertEquals(0, c.storedLeases())
        }
    }

    @Test fun `one operation cannot buy two disjoint rules in different expiry partitions`() {
        PostgresFixture.open().retainingOnFailure { pg ->
            val midnight = LocalDate.now(DeploymentTime.zone).plusDays(1).atStartOfDay(DeploymentTime.zone).toInstant()
            val c = Control(pg) { midnight.minusSeconds(120).toEpochMilli() }
            val team = c.save(CustomerConcurrencyLimitConfig("team",c.team,limit=2))
            val key = c.save(CustomerConcurrencyLimitConfig("api_key",c.team,c.key.toString(),limit=2))
            val id = UUID.randomUUID()
            val requests = listOf(Acquire("pod-a",id,midnight.minusSeconds(10).toEpochMilli(),listOf(team)),
                Acquire("pod-b",id,midnight.plusSeconds(10).toEpochMilli(),listOf(key)))
            val start = java.util.concurrent.CyclicBarrier(2)
            fun acquire(request: Acquire, api: CustomerConcurrencyController): String {
                start.await(10,TimeUnit.SECONDS)
                return try { api.acquire(c.internal(),request).status() }
                catch (error: ResponseStatusException) { error.statusCode.value().toString() }
            }
            Executors.newFixedThreadPool(2).use { workers ->
                val replies = requests.zip(listOf(c.allocator,c.secondReplica)).map { (request,api) ->
                    workers.submit<String> { acquire(request, api) }
                }
                assertEquals(setOf("granted","409"), replies.map { it.get(10,TimeUnit.SECONDS) }.toSet())
            }
            assertEquals(1,c.storedLeases())
        }
    }

    private fun assertStatus(code: Int, call: () -> Unit) {
        assertEquals(code, assertThrows(ResponseStatusException::class.java, call).statusCode.value())
    }
}
