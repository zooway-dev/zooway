package org.zooway.gateway.billing

import com.sun.net.httpserver.HttpServer
import org.zooway.common.billing.PrepaidLease
import org.zooway.common.billing.WalletReservation
import org.zooway.common.config.HttpClientPools
import org.zooway.gateway.config.GatewayAccountSettings
import org.zooway.gateway.config.GatewayPrepaidLeaseSettings
import org.zooway.gateway.http.GatewayAdmissionFailure
import org.zooway.gateway.observability.GatewayAttempts
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.context.support.StaticApplicationContext
import org.springframework.context.event.ContextClosedEvent
import org.springframework.core.env.StandardEnvironment
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpMethod
import org.springframework.web.reactive.function.client.WebClientRequestException
import reactor.netty.internal.shaded.reactor.pool.PoolAcquirePendingLimitException
import reactor.netty.internal.shaded.reactor.pool.PoolAcquireTimeoutException
import tools.jackson.databind.json.JsonMapper
import java.math.BigDecimal
import java.net.InetSocketAddress
import java.net.URI
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

internal class PrepaidLeaseRetryTest {
    private class Upstream(val timeout: Duration = Duration.ofSeconds(5), idle: Duration = Duration.ofSeconds(10),
                           grant: (UUID,Int,Instant) -> PrepaidLease.Grant = { id,_,now -> leased(id,now) },
                           reply: (Int) -> String?) : AutoCloseable {
        val ids = CopyOnWriteArrayList<UUID>()
        val recalls = AtomicReference<List<UUID>>(emptyList())
        val returns = CopyOnWriteArrayList<PrepaidLease.Returned>()
        private val json = JsonMapper.builder().build()
        private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        private val workers = Executors.newVirtualThreadPerTaskExecutor()
        private val pools = HttpClientPools(StandardEnvironment())
        private val team = UUID.randomUUID()
        private val context = StaticApplicationContext()
        private val client: PrepaidLeaseClient

        init {
            server.executor = workers
            server.createContext("/internal/billing/wallet/leases/acquire") { exchange ->
                exchange.use {
                    val id = UUID.fromString(json.readTree(it.requestBody)["leaseId"].asString())
                    ids.add(id)
                    val refusal = reply(ids.size)
                    val now = Instant.now()
                    val body = if (refusal == null) json.writeValueAsBytes(grant(id,ids.size,now))
                        else json.writeValueAsBytes(mapOf("code" to refusal))
                    it.responseHeaders.add("Content-Type", "application/json")
                    it.sendResponseHeaders(if (refusal == null) 200 else 503, body.size.toLong())
                    it.responseBody.write(body)
                }
            }
            server.createContext("/internal/billing/wallet/leases/heartbeat") { exchange ->
                exchange.use {
                    returns.addAll(json.readValue(it.requestBody,PrepaidLease.Heartbeat::class.java).returns())
                    val body = json.writeValueAsBytes(PrepaidLease.HeartbeatReply(recalls.getAndSet(emptyList())))
                    it.responseHeaders.add("Content-Type","application/json")
                    it.sendResponseHeaders(200,body.size.toLong())
                    it.responseBody.write(body)
                }
            }
            server.start()
            val accounts = GatewayAccountSettings(URI("http://127.0.0.1:${server.address.port}"), "test")
            client = PrepaidLeaseClient(pools, accounts, GatewayPrepaidLeaseSettings("pod", idleTimeout=idle, acquireTimeout=timeout),context)
        }
        fun spend(at: Instant = Instant.now()) = GatewayAttempts(at).let { attempt ->
            val request = WalletReservation.Request(team, attempt.current.requestId(), "model", "chat", listOf("A"),
                attempt.startedAt, "pod")
            client.spend(request, attempt).map { requireNotNull(attempt.finishLease()).leaseId }
        }
        fun heartbeat() { client.heartbeat().block(Duration.ofSeconds(5)) }
        fun shutdown() { client.shutdown(ContextClosedEvent(context)) }
        override fun close() { server.stop(0); workers.shutdownNow(); pools.close() }
    }
    companion object {
        private fun leased(id: UUID, now: Instant, until: Instant = now.plusSeconds(60)) =
            PrepaidLease.Grant("leased",id,"CNY",BigDecimal(100),BigDecimal.ONE,100,until,now)
    }

    @Test fun `concurrent empty-block callers share the same successful retry of an explicit busy`() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        Upstream { call ->
            if (call == 1) {
                entered.countDown()
                check(release.await(4, TimeUnit.SECONDS))
                WalletReservation.BUSY
            } else null
        }.use { upstream ->
            val calls = List(16) { upstream.spend().toFuture() }
            assertTrue(entered.await(4, TimeUnit.SECONDS))
            release.countDown()
            assertEquals(setOf(upstream.ids.first()), calls.map { it.get(4, TimeUnit.SECONDS) }.toSet())
            assertEquals(listOf(upstream.ids.first(), upstream.ids.first()), upstream.ids)
        }
    }

    @Test fun `failed background renewal rearms while the old block still serves foreground requests`() {
        val lastBusy = CountDownLatch(1)
        Upstream { call ->
            if (call == 5) lastBusy.countDown()
            if (call in 2..5) WalletReservation.BUSY else null
        }.use { upstream ->
            val first = upstream.spend().block()!!
            repeat(69) { assertEquals(first, upstream.spend().block()) }
            assertTrue(lastBusy.await(4, TimeUnit.SECONDS))
            var used = 70
            while (upstream.ids.size < 6 && used < 100) {
                Thread.sleep(40)
                assertEquals(first,upstream.spend().block())
                used++
            }
            assertEquals(6, upstream.ids.size)
            repeat(100-used) { assertEquals(first,upstream.spend().block()) }
            val later = upstream.spend().block()!!
            assertNotEquals(first,later)
            assertEquals(setOf(later), upstream.ids.drop(1).toSet())
        }
    }

    @Test fun `concurrent promotions fully spend two blocks and shutdown returns only the third remainder`() {
        Upstream { null }.use { up ->
            val spent = List(250) { up.spend().toFuture() }.map { it.get(5,TimeUnit.SECONDS) }.groupingBy { it }.eachCount()
            assertEquals(listOf(100,100,50),up.ids.map { spent[it] })
            up.shutdown()
            val unused = up.returns.associate { it.leaseId() to it.unused().toInt() }
            assertEquals(listOf(0,0,50),up.ids.map { unused[it] })
        }
    }

    @Test fun `recall fences current and standby even before the renewal reply arrives`() {
        val issued = CountDownLatch(1)
        val deliver = CountDownLatch(1)
        Upstream { call ->
            if (call == 2) { issued.countDown(); check(deliver.await(5,TimeUnit.SECONDS)) }
            null
        }.use { up ->
            try {
                repeat(70) { up.spend().block() }
                assertTrue(issued.await(4,TimeUnit.SECONDS))
                up.recalls.set(listOf(up.ids.last()))
                up.heartbeat()
                assertTrue(up.returns.any { it.leaseId()==up.ids.first() && it.unused().toInt()==30 })
            } finally { deliver.countDown() }
            up.shutdown()
            assertTrue(up.returns.any { it.leaseId()==up.ids[1] && it.unused().toInt()==100 })
        }
    }

    @Test fun `expiry promotes standby and idle cleanup returns its unused permits`() {
        Upstream(idle=Duration.ofSeconds(2), grant={ id,call,now ->
            leased(id,now,now.plusSeconds(if (call==1) 1 else 60))
        }) { null }.use { up ->
            repeat(70) { up.spend().block() }
            Thread.sleep(1100)
            assertEquals(up.ids[1],up.spend().block())
            up.heartbeat()
            assertEquals(30,up.returns.single { it.leaseId()==up.ids[0] }.unused().toInt())
            Thread.sleep(2100)
            up.heartbeat()
            assertEquals(99,up.returns.single { it.leaseId()==up.ids[1] }.unused().toInt())
        }
    }

    @Test fun `late Sunday requests leave Monday grants usable and neither Sunday slot funds Monday`() {
        val monday = Instant.parse("2026-12-07T00:00:00Z")
        val sunday = monday.minusSeconds(45)
        Upstream(grant={ id,call,_ -> if (call<=2) leased(id,sunday,monday) else leased(id,monday) }) { null }.use { up ->
            repeat(70) { up.spend(sunday).block() }
            val newWeek = up.spend(monday).block()!!
            assertEquals(up.ids[2],newWeek)
            assertNull(up.spend(sunday).block())
            assertEquals(newWeek,up.spend(monday).block())
            up.shutdown()
            val unused = up.returns.associate { it.leaseId() to it.unused().toInt() }
            assertEquals(listOf(30,100,98),up.ids.map { unused[it] })
        }
    }

    @Test fun `team cap rechecks after a quarter second and a legacy strict keeps its heartbeat window`() {
        for (reason in listOf("team_cap",null)) {
            Upstream(grant={ id,call,now -> if (call==1) PrepaidLease.Grant.strict(reason) else leased(id,now) }) { null }.use { up ->
                assertNull(up.spend().block())
                assertNull(up.spend().block())
                assertEquals(1,up.ids.size)
                Thread.sleep(350)
                if (reason==null) assertNull(up.spend().block()) else assertNotNull(up.spend().block())
                assertEquals(if (reason==null) 1 else 2,up.ids.size)
            }
        }
    }

    @Test fun `recall pending returns immediately without retrying the POST`() {
        Upstream { PrepaidLease.RECALL_PENDING }.use { upstream ->
            repeat(2) {
                val error = assertThrows(GatewayAdmissionFailure::class.java) { upstream.spend().block() }
                assertEquals(PrepaidLease.RECALL_PENDING, error.failureCode)
            }
            assertEquals(1, upstream.ids.size)
        }
    }

    @Test fun `an exhausted confirmed busy does not poison the next foreground acquire`() {
        Upstream { if (it <= 4) WalletReservation.BUSY else null }.use { upstream ->
            val failure = assertThrows(GatewayAdmissionFailure::class.java) { upstream.spend().block() }
            assertEquals(WalletReservation.BUSY, failure.failureCode)
            assertEquals(upstream.ids.first(), upstream.spend().block())
            assertEquals(5, upstream.ids.size)
            assertEquals(1, upstream.ids.distinct().size)
        }
    }

    @Test fun `a lost response leaves its id available after the quiet interval`() {
        val allowFirstReply = CountDownLatch(1)
        Upstream(Duration.ofMillis(800)) { call ->
            if (call == 1) allowFirstReply.await(4, TimeUnit.SECONDS)
            null
        }.use { upstream ->
            try {
                val failure = assertThrows(GatewayAdmissionFailure::class.java) { upstream.spend().block() }
                assertEquals("control_timeout", failure.failureCode)
                assertEquals("TimeoutException", failure.rootCauseType())
                Thread.sleep(300)
                val installed = upstream.spend().block()
                assertEquals(listOf(installed, installed), upstream.ids)
            } finally { allowFirstReply.countDown() }
        }
    }

    @Test fun `transport logs distinguish pending cap pool timeout and closed channel through wrappers`() {
        for (root in listOf(PoolAcquirePendingLimitException(512), PoolAcquireTimeoutException(Duration.ofMillis(500)),
                java.nio.channels.ClosedChannelException())) {
            val http = WebClientRequestException(root, HttpMethod.POST, URI("http://localhost"), HttpHeaders())
            val failure = GatewayAdmissionFailure.control("wallet_reserve", "unavailable", http)
            assertEquals("control_transport_error", failure.failureCode)
            assertEquals(root.javaClass.simpleName, failure.rootCauseType())
        }
    }
}
