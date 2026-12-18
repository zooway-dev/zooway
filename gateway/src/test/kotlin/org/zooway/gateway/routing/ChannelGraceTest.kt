package org.zooway.gateway.routing

import org.zooway.common.config.HttpClientPools
import org.springframework.core.env.StandardEnvironment
import com.sun.net.httpserver.HttpServer
import org.zooway.gateway.config.GatewayAccountSettings
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class ChannelGraceTest {
    @Test
    fun `routing control outage preserves known healthy channels and never opens a known circuit locally`() {
        val online = AtomicBoolean(true)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val body = """{"targets":{"a":{"endpointScope":"ea","credentialScope":"ca"},"b":{"endpointScope":"eb","credentialScope":"cb"}},"states":{"eb":{"epoch":1,"untilMs":1,"leaseUntilMs":0,"reason":"RATE_LIMIT"}},"serverThreshold":3,"serverWindowMs":10000,"graceMs":60000}""".toByteArray()
        server.createContext("/") { req ->
            req.use {
                if (online.get() && req.requestURI.path.endsWith("/view")) {
                    req.responseHeaders.set("Content-Type","application/json")
                    req.sendResponseHeaders(200,body.size.toLong())
                    req.responseBody.write(body)
                } else req.sendResponseHeaders(503,-1)
            }
        }
        server.start()
        val pools = HttpClientPools(StandardEnvironment())
        try {
            val channels = ChannelAdmission(RouteControl(pools, GatewayAccountSettings(java.net.URI("http://127.0.0.1:" + server.address.port), "private")))
            channels.synchronize().block()
            online.set(false)
            Thread.sleep(1750)
            assertThrows(Exception::class.java) { channels.synchronize().block() }
            val deadline = System.currentTimeMillis()+10_000
            assertNotNull(channels.admit("a",deadline).block())
            assertNull(channels.admit("b",deadline).block())
            online.set(true)
            channels.synchronize().block()
            assertNotNull(channels.admit("a",deadline).block())
        } finally { pools.close(); server.stop(0) }
    }
}
