package org.zooway.gateway.access

import com.sun.net.httpserver.HttpServer
import org.zooway.common.access.WebAudience
import org.zooway.common.access.WebSession
import org.zooway.common.config.HttpClientPools
import org.zooway.gateway.config.GatewayAccountSettings
import java.net.InetSocketAddress
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.core.env.StandardEnvironment
import org.springframework.http.server.reactive.ReactorHttpHandlerAdapter
import org.springframework.web.server.WebFilter
import org.springframework.web.server.adapter.WebHttpHandlerBuilder

internal class PortalLookupTest {
    @Test fun `concurrent portal misses share a lookup and logout forces fresh validation`() {
        val count = AtomicInteger()
        val allowed = AtomicBoolean(true)
        val arrivals = CountDownLatch(20)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val control = HttpServer.create(InetSocketAddress("127.0.0.1",0),0)
        control.createContext(WebSession.LOOKUP) { exchange ->
            count.incrementAndGet()
            exchange.requestBody.readAllBytes()
            entered.countDown()
            release.await(5,TimeUnit.SECONDS)
            val body = """{"audience":"PORTAL","digest":"test","userId":"${UUID.randomUUID()}","expiresAt":"${Instant.now().plusSeconds(45)}"}""".toByteArray()
            exchange.responseHeaders.add("Content-Type","application/json")
            exchange.sendResponseHeaders(if (allowed.get()) 200 else 401,body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        control.start()
        val pools = HttpClientPools(StandardEnvironment())
        val service = GatewayWebSessions(pools,GatewayAccountSettings(URI("http://127.0.0.1:${control.address.port}"),"test",timeout=Duration.ofSeconds(6)))
        val filter = WebFilter { exchange,chain ->
            arrivals.countDown()
            service.authenticate(WebAudience.PORTAL,"/account/session",exchange,chain)
        }
        val handler = WebHttpHandlerBuilder.webHandler { exchange -> exchange.response.setComplete() }.filter(filter)
            .exceptionHandler(org.springframework.web.server.handler.ResponseStatusExceptionHandler()).build()
        val gateway = reactor.netty.http.server.HttpServer.create().host("127.0.0.1").port(0)
            .handle(ReactorHttpHandlerAdapter(handler)).bindNow()
        val client = HttpClient.newHttpClient()
        fun request(method: String) = client.sendAsync(HttpRequest.newBuilder(URI("http://127.0.0.1:${gateway.port()}/account/session"))
            .header("Authorization","Bearer lgs_"+"x".repeat(43)).method(method,HttpRequest.BodyPublishers.noBody()).build(),
            HttpResponse.BodyHandlers.discarding())
        try {
            val readers = (1..20).map { request("GET") }
            assertTrue(entered.await(4,TimeUnit.SECONDS))
            assertTrue(arrivals.await(4,TimeUnit.SECONDS))
            release.countDown()
            readers.forEach { assertEquals(200,it.get(8,TimeUnit.SECONDS).statusCode()) }
            assertEquals(1,count.get())
            assertEquals(200,request("DELETE").get(4,TimeUnit.SECONDS).statusCode())
            allowed.set(false)
            assertEquals(401,request("GET").get(4,TimeUnit.SECONDS).statusCode())
            allowed.set(true)
            assertEquals(200,request("GET").get(4,TimeUnit.SECONDS).statusCode())
            assertEquals(3,count.get())
        } finally {
            release.countDown()
            gateway.disposeNow()
            pools.close()
            control.stop(0)
            client.close()
        }
    }
}
