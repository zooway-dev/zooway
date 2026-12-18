package org.zooway.control.customerrate

import com.sun.net.httpserver.HttpServer
import org.zooway.common.access.CustomerRates
import org.zooway.common.billing.RealtimeFunding
import org.zooway.control.PostgresFixture
import org.zooway.control.accounts.AccountFixture
import org.zooway.control.api.internal.routing.CustomerRateController
import org.zooway.control.billing.ledger.openBillingRequest
import org.zooway.control.billing.ledger.reconcileChatTokens
import org.zooway.control.billing.realtime.RealtimeRateClient
import org.zooway.control.billing.realtime.RealtimeRateQuery
import org.zooway.control.billing.realtime.RealtimeRateService
import org.zooway.control.config.DeploymentTime
import java.net.InetSocketAddress
import java.time.Instant
import java.time.LocalDate
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.mock.env.MockEnvironment
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.web.server.ResponseStatusException

internal class CustomerRateLimitsTest {
    @Test fun `renewing a pinned address completes while a second Control holds its registration lock`() {
        PostgresFixture.open().retainingOnFailure { pg ->
            val clock = LocalDate.now().atTime(12, 0).atZone(DeploymentTime.zone).toInstant()
            fun replica() = pg.customerRateService { clock.toEpochMilli() }
            pg.partitions().customerRates(LocalDate.now())
            val first = replica()
            val next = replica()
            val pod = CustomerRates.Heartbeat(UUID.randomUUID(), "http://gateway-a:8080")
            first.window(pod)
            Executors.newSingleThreadExecutor().use { worker ->
                pg.tx.executeWithoutResult {
                    pg.db.queryForList("SELECT pg_advisory_xact_lock('customer_rate_node'::regclass::oid::int,hashtext(?))", pod.boot.toString())
                    val renewed = worker.submit(Callable { next.window(pod) }).get(3, TimeUnit.SECONDS)
                    assertTrue(renewed.realtimeCallbackAvailable)
                }
            }
            assertEquals(1, pg.db.queryForObject("SELECT count(*) FROM customer_rate_node WHERE boot_id=?", Int::class.java, pod.boot))
        }
    }

    @Test fun `two Controls keep a single share and the pinned callback across local midnight`() {
        PostgresFixture.open().retainingOnFailure { pg ->
            val midnight = LocalDate.now(DeploymentTime.zone).atStartOfDay(DeploymentTime.zone).toInstant()
            var at = midnight.minusSeconds(2)
            fun replica() = pg.customerRateService { at.toEpochMilli() }
            val a = replica()
            val b = replica()
            pg.partitions().customerRates(LocalDate.now())
            val team = UUID.randomUUID()
            pg.db.update("INSERT INTO account_team(id,name,customer_tpm_limit) VALUES (?,'midnight',1200)",team)
            val one = CustomerRates.Heartbeat(UUID.randomUUID(),"",8080)
            val two = CustomerRates.Heartbeat(UUID.randomUUID(),"http://gateway-b:8080")
            a.window(one,"192.0.2.10")
            b.window(two)
            at = midnight.plusSeconds(1)
            val changedPeer = b.window(one,"192.0.2.11")
            assertFalse(changedPeer.realtimeCallbackAvailable)
            assertEquals(100L,changedPeer.quotas.getValue(CustomerRates.team(team)).tpm)
            assertEquals(100L,a.window(two).quotas.getValue(CustomerRates.team(team)).tpm)
            assertEquals(2,pg.db.queryForObject("SELECT cardinality(owners) FROM customer_rate_epoch WHERE bucket=?",Int::class.java,changedPeer.bucket))
            assertEquals(listOf("http://192.0.2.10:8080","http://192.0.2.10:8080"),pg.db.queryForList(
                "SELECT callback_url FROM customer_rate_node WHERE boot_id=? ORDER BY heartbeat_day",String::class.java,one.boot))
            assertEquals(409,assertThrows(ResponseStatusException::class.java) {
                a.window(one.copy(callbackUrl="http://wrong:8080"))
            }.statusCode.value())
        }
    }

    @Test fun `registration uses the direct peer and actual port or an explicit per-pod origin`() {
        val boot = UUID.randomUUID()
        val pod = CustomerRates.Heartbeat(boot, "", 49153, true)
        assertEquals("https://[fd00::10]:49153", CustomerRateAllocator.callbackOrigin(pod, "fd00::10"))
        assertEquals("", CustomerRateAllocator.callbackOrigin(pod, null))
        assertThrows(ResponseStatusException::class.java) { CustomerRateAllocator.callbackOrigin(pod.copy(listenerPort=0), "127.0.0.1") }
        assertEquals("https://gateway-1.example:8443", CustomerRateAllocator.callbackOrigin(pod.copy(callbackUrl="https://gateway-1.example:8443/"), null))
        for (origin in listOf("http://0.0.0.0:8080", "http://[::]", "http://node:0", "http://node:65536", "http://user@node", "http://node/path")) {
            assertThrows(ResponseStatusException::class.java) { CustomerRateAllocator.callbackOrigin(pod.copy(callbackUrl=origin), null) }
        }
    }

    @Test fun `a callback needs a receipt from the original Gateway for these exact rounds`() {
        val key = UUID.randomUUID().toString()
        val boot = UUID.randomUUID()
        val session = RealtimeFunding(UUID.randomUUID(), UUID.randomUUID(), "session", UUID.randomUUID().toString(), "voice", "endpoint", Instant.now())
        val turn = CustomerRates.Turn(boot, session.requestId(), session.attemptId(), 2, 3)
        val received = java.util.concurrent.LinkedBlockingQueue<String>()
        val receipts = ArrayDeque(listOf("", turn.copy(last=4).receipt(key), turn.authorization(key), turn.receipt(key)))
        val peer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        peer.createContext(CustomerRates.PRIVATE_TOKEN_PATH) { exchange ->
            exchange.use {
                received.add(it.requestHeaders.getFirst("Authorization"))
                it.requestBody.readAllBytes()
                val receipt = receipts.removeFirst()
                if (receipt.isNotEmpty()) it.responseHeaders.add(CustomerRates.TURN_RECEIPT, receipt)
                it.sendResponseHeaders(204, -1)
            }
        }
        peer.start()
        try {
            PostgresFixture.open().retainingOnFailure { pg ->
                val allocator = pg.customerRateService()
                pg.partitions().customerRates(LocalDate.now())
                val pod = CustomerRates.Heartbeat(boot, "", peer.address.port)
                val env = MockEnvironment().withProperty("control.accounts.service-token", key)
                    .withProperty("control.accounts.admin-token", UUID.randomUUID().toString())
                val http = CustomerRateController(AccountFixture(pg.db, pg.tx).credentials(env), allocator)
                val request = MockHttpServletRequest().apply {
                    remoteAddr = "127.0.0.1"
                    addHeader("Authorization", "Bearer $key")
                    addHeader("X-Forwarded-For", "192.0.2.1")
                }
                assertFalse(http.window(request, pod).realtimeCallbackAvailable)
                request.removeHeader("X-Forwarded-For")
                assertTrue(http.window(request, pod).realtimeCallbackAvailable)
                request.addHeader("Forwarded", "for=192.0.2.1")
                assertTrue(http.window(request, pod).realtimeCallbackAvailable)
                assertFalse(allocator.window(pod, "127.0.0.2").realtimeCallbackAvailable)
                pg.db.update("INSERT INTO account_team(id,name) VALUES (?,'callback-test')", session.team())
                pg.tx.executeWithoutResult {
                    val holdId = session.holdId(1)
                    val week = pg.db.openBillingRequest(holdId, session.startedAt())
                    pg.db.update("""UPDATE billing_request SET hold_realtime_session=?,hold_team_id=?,hold_key_id=?,
                        hold_gateway_instance=?,hold_state='held',last_update_time=now() WHERE ledger_week=? AND request_id=?""",
                        session.requestId(), session.team(), session.key(), boot.toString(), week, holdId)
                }
                val callback = RealtimeRateService(RealtimeRateQuery(pg.db), RealtimeRateClient(pg.mapper, env))
                repeat(3) {
                    assertEquals(503, assertThrows(ResponseStatusException::class.java) { callback.admit(session, 2, 3) }.statusCode.value())
                }
                assertEquals(boot, callback.admit(session.withRateBoot(UUID.randomUUID()), 2, 3).rateBoot())
                assertEquals(List(4) { turn.authorization(key) }, received.toList())
                assertNotEquals("Bearer $key", received.first())
                assertNotEquals(turn.copy(attempt="other").authorization(key), received.first())
            }
        } finally { peer.stop(0) }
    }

    @Test fun `a change of SNAT address renews the same rate share and never replaces a registered callback`() {
        PostgresFixture.open().retainingOnFailure { pg ->
            val team = UUID.randomUUID()
            pg.db.update("INSERT INTO account_team(id,name,customer_rpm_limit,customer_tpm_limit) VALUES (?,'snat',12,2400)", team)
            val first = pg.customerRateService()
            val second = pg.customerRateService()
            pg.partitions().customerRates(LocalDate.now())
            val pod = CustomerRates.Heartbeat(UUID.randomUUID(), "", 8080)
            val original = first.window(pod, "192.0.2.10")
            assertTrue(original.realtimeCallbackAvailable)
            pg.db.update("UPDATE customer_rate_node SET last_update_time=now()-interval '1 hour' WHERE boot_id=?", pod.boot)
            val renewed = second.window(pod, "192.0.2.11")
            assertFalse(renewed.realtimeCallbackAvailable)
            assertEquals(CustomerRates.Limits(2,400), renewed.quotas[CustomerRates.team(team)])
            assertEquals("http://192.0.2.10:8080", pg.db.queryForObject("""SELECT callback_url FROM customer_rate_node
                WHERE boot_id=? AND last_update_time>now()-interval '1 minute'""", String::class.java, pod.boot))
            assertTrue(first.window(pod, "192.0.2.10").realtimeCallbackAvailable)

            val configured = pod.copy(boot=UUID.randomUUID(), callbackUrl="https://gateway-2.internal:8443")
            assertTrue(first.window(configured, "192.0.2.10").realtimeCallbackAvailable)
            assertTrue(second.window(configured, "192.0.2.11").realtimeCallbackAvailable)
            val error = assertThrows(ResponseStatusException::class.java) {
                first.window(configured.copy(callbackUrl="https://other.internal"), "192.0.2.11")
            }
            assertEquals(409, error.statusCode.value())
        }
    }

    @Test fun `six windows distribute exactly one minute even below six and small limits rotate between pods`() {
        for (limit in listOf(1L,2L,5L,6L,7L,55L,Long.MAX_VALUE)) {
            for(start in 0..5) {
                val totals=(start until start+6).map { CustomerRateAllocator.allowance(limit,it.toLong(),emptyList()) }
                assertEquals(limit,totals.sum())
            }
        }
        assertEquals(0,CustomerRateAllocator.allowance(6,700,listOf(80)))
        for(nodes in listOf(2,3,6)) {
            val seen=(0 until nodes*6).flatMap { b ->
                val size=CustomerRateAllocator.allowance(1,b.toLong(),emptyList())
                (0 until nodes).filter { CustomerRateAllocator.share(size,nodes,it,b.toLong())==1L }
            }
            assertEquals((0 until nodes).toSet(),seen.toSet())
            assertEquals(nodes,seen.size)
        }
    }

    @Test fun `two boot ids receive distinct fixed shares and restarting cannot reissue a spent share`() {
        PostgresFixture.open().retainingOnFailure { pg ->
            val team=UUID.randomUUID()
            pg.db.update("INSERT INTO account_team(id,name,customer_rpm_limit,customer_tpm_limit) VALUES (?,'limited',12,2400)",team)
            val bootA=UUID.randomUUID()
            val bootB=UUID.randomUUID()
            val addr="http://127.0.0.1:8010"
            pg.db.update("INSERT INTO customer_rate_node(boot_id,callback_url) VALUES (?,?),(?,?)",bootA,addr,bootB,addr)
            val allocator = pg.customerRateService()
            pg.partitions().customerRates(LocalDate.now())
            fun quota(boot: UUID)=allocator.window(CustomerRates.Heartbeat(boot,addr)).quotas.getValue(CustomerRates.team(team))
            assertEquals(CustomerRates.Limits(1,200),quota(bootA))
            assertEquals(quota(bootA),quota(bootA))
            assertEquals(quota(bootA),quota(bootB))
            assertEquals(CustomerRates.Limits(0,0),quota(UUID.randomUUID()))
        }
    }

    @Test fun `two Controls publish one window for 1000 keys and only the previous five windows affect it`() {
        PostgresFixture.open().retainingOnFailure { pg ->
            val team = UUID.randomUUID()
            pg.db.update("INSERT INTO account_team(id,name,customer_rpm_limit) VALUES (?,'recent',12)", team)
            val seed = pg.apiKey(team)
            pg.db.update("""INSERT INTO account_api_key(id,digest,name,user_id,team_id,rpm_limit,tpm_limit)
                SELECT gen_random_uuid(),md5(i::text)||md5(i::text),'measured',k.user_id,k.team_id,12,2400
                FROM account_api_key k CROSS JOIN generate_series(1,1000) i WHERE k.id=?""", seed)
            val controls = List(2) { pg.customerRateService() }
            val today = java.time.LocalDate.now()
            fun start(daysBack: Long) = today.minusDays(daysBack).atStartOfDay(java.time.ZoneId.systemDefault()).toEpochSecond() / 10
            pg.partitions().customerRates(today.minusDays(1))
            pg.db.update("INSERT INTO customer_rate_epoch(bucket,owners) VALUES (?,'{}'),(?,'{}')",
                start(3),start(2))
            pg.partitions().customerRates(today)
            assertEquals(listOf(start(2)),
                pg.db.queryForList("SELECT bucket FROM customer_rate_epoch",Long::class.java))
            val prior = RateEpoch(mapOf(CustomerRates.team(team) to CustomerRates.Limits(12,-1)),emptyMap())
            pg.db.update("""INSERT INTO customer_rate_epoch(bucket,owners,quotas)
                SELECT floor(extract(epoch FROM now())/10)::bigint-1,'{}',?::jsonb""", pg.mapper.writeValueAsString(prior))
            val pods = List(2) { CustomerRates.Heartbeat(UUID.randomUUID(),"http://127.0.0.1:8080") }
            for (pod in pods) pg.db.update("INSERT INTO customer_rate_node(boot_id,callback_url) VALUES (?,?)",pod.boot,pod.callbackUrl)
            val start = java.util.concurrent.CyclicBarrier(2)
            val plans = Executors.newFixedThreadPool(2).use { pool ->
                pool.invokeAll(pods.indices.map { i -> Callable { start.await(); controls[i].window(pods[i]) } }).map { it.get() }
            }
            for (plan in plans) {
                assertEquals(CustomerRates.Limits(0,-1), plan.quotas[CustomerRates.team(team)])
                val grants = plan.quotas.filterKeys { it.startsWith("key/") }
                assertEquals(1000, grants.size)
                assertTrue(grants.values.all { it == CustomerRates.Limits(1,200) })
            }
            for (bucket in plans.map { it.bucket }.distinct()) {
                assertEquals(1,pg.db.queryForObject("SELECT count(*) FROM customer_rate_epoch WHERE bucket=?",Int::class.java,bucket))
            }
        }
    }

    @Test fun `missing conflicting and repeated actuals retain their distinct token accounting meanings`() {
        PostgresFixture.open().retainingOnFailure { pg ->
            val allocator = pg.customerRateService()
            val team=UUID.randomUUID()
            pg.db.update("INSERT INTO account_team(id,name) VALUES (?,'metering')",team)
            val key=pg.apiKey(team)
            pg.db.update("INSERT INTO customer_rate_token_window(request_id,key_id,estimated) VALUES ('rated',?,144)",key)
            assertEquals(mapOf("rated" to -1L),allocator.actual(listOf("rated","unseen")))
            pg.db.update("INSERT INTO billing_request(request_id,first_seen_at) VALUES ('rated',now())")
            pg.db.update("""UPDATE billing_request SET outcome_fingerprint=sha256('test rejected'::bytea),outcome_fact='{"dispatched":false}' WHERE request_id='rated'""")
            repeat(2) { pg.db.reconcileChatTokens("rated") }
            assertEquals(mapOf("rated" to 0L),allocator.actual(listOf("rated")))
        }
    }
}
