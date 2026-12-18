package org.zooway.gateway.billing

import com.sun.net.httpserver.HttpServer
import org.zooway.common.billing.PrepaidLease
import org.zooway.common.config.HttpClientPools
import org.zooway.common.observability.GatewayRequestId
import org.zooway.gateway.config.GatewayAccountSettings
import org.zooway.gateway.config.GatewayPrepaidLeaseSettings
import java.math.BigDecimal
import java.net.InetSocketAddress
import java.net.URI
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.context.support.StaticApplicationContext
import org.springframework.core.env.StandardEnvironment
import tools.jackson.databind.json.JsonMapper

internal class PrepaidLeaseHeartbeatTest {
    @Test fun `an archived return can retry while current returns and recalls finish`() {
        val now = Instant.now()
        val old = lease(now.minus(Duration.ofDays(7))).apply { close() }
        val returned = lease(now).apply { close() }
        val recalled = lease(now)
        val calls = CopyOnWriteArrayList<List<String>>()
        val json = JsonMapper.builder().build()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1",0),0)
        server.createContext("/internal/billing/wallet/leases/heartbeat") { exchange ->
            val ids = json.readTree(exchange.requestBody)["returns"].asSequence().map { it["leaseId"].asString() }.toList()
            calls.add(ids)
            val cold = old.id.toString() in ids
            val body = when {
                cold -> """{"code":"BILLING_WEEK_ARCHIVED"}"""
                returned.id.toString() in ids -> """{"recall":["${recalled.id}"]}"""
                else -> """{"recall":[]}"""
            }.toByteArray()
            exchange.responseHeaders.add("Content-Type","application/json")
            exchange.sendResponseHeaders(if (cold) 503 else 200,body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        val pools = HttpClientPools(StandardEnvironment())
        server.start()
        try {
            val accounts = GatewayAccountSettings(URI("http://127.0.0.1:${server.address.port}"),"test")
            val settings = GatewayPrepaidLeaseSettings("pod",heartbeatTimeout=Duration.ofSeconds(5),idleTimeout=Duration.ofHours(1))
            val client = PrepaidLeaseClient(pools,accounts,settings,StaticApplicationContext())
            // Seed the same process with last week's sealed grant and this week's blocks without waiting for Monday.
            val field = PrepaidLeaseClient::class.java.getDeclaredField("blocks").apply { isAccessible = true }
            @Suppress("UNCHECKED_CAST")
            val blocks = field.get(client) as MutableMap<UUID,LocalPrepaidLease>
            for (entry in listOf(old,returned,recalled)) blocks[entry.id] = entry
            client.heartbeat().block(Duration.ofSeconds(15))
            assertEquals(listOf(returned,old,recalled,old).map { listOf(it.id.toString()) },calls.toList())
            assertEquals(setOf(old.id),blocks.keys)
            client.heartbeat().block(Duration.ofSeconds(10))
            assertEquals(listOf(emptyList(),listOf(old.id.toString())),calls.takeLast(2))
        } finally { pools.close(); server.stop(0) }
    }

    private fun lease(at: Instant): LocalPrepaidLease {
        val grant = PrepaidLease.Grant("leased",GatewayRequestId.createUuid(at),"CNY",BigDecimal.TEN,BigDecimal.ONE,
            100,at.plusSeconds(60),at)
        val key = PrepaidQuoteKey(UUID.randomUUID(),"model","openai-chat",listOf("A"),100)
        val nanos = System.nanoTime()
        return LocalPrepaidLease(key,grant,"pod",nanos,nanos)
    }
}
