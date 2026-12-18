package org.zooway.common.config

import java.time.Duration
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.core.env.MapPropertySource
import org.springframework.core.env.StandardEnvironment
import reactor.core.publisher.Mono
import reactor.core.publisher.Sinks
import reactor.netty.http.server.HttpServer

internal class HttpClientPoolsTest {
    @Test fun `full provider and wallet pools have bounded waits and leave the Control destination available`() {
        val environment = StandardEnvironment().apply {
            propertySources.addFirst(MapPropertySource("fixture", mapOf(
                "ZOOWAY_HTTP_PROVIDER_MAX_CONNECTIONS" to "1",
                "ZOOWAY_HTTP_PROVIDER_MAX_PENDING" to "1",
                "ZOOWAY_HTTP_PROVIDER_ACQUIRE_TIMEOUT" to "100ms",
                "ZOOWAY_HTTP_WALLET_MAX_CONNECTIONS" to "1",
                "ZOOWAY_HTTP_WALLET_MAX_PENDING" to "1",
                "ZOOWAY_HTTP_WALLET_ACQUIRE_TIMEOUT" to "100ms",
            )))
        }
        val pools = HttpClientPools(environment)
        val active = java.util.concurrent.CountDownLatch(2)
        val release = Sinks.empty<Void>()
        val server = HttpServer.create().host("127.0.0.1").port(0).handle { request, response ->
            if (request.uri() == "/hold") {
                active.countDown()
                release.asMono().then(response.sendString(Mono.just("done")).then())
            } else response.sendString(Mono.just("ready"))
        }.bindNow()
        val origin = "http://127.0.0.1:${server.port()}"
        val limit = Duration.ofSeconds(5)
        val held = pools.provider.get().uri("$origin/hold").responseSingle { _, content -> content.asString() }.toFuture()
        val wallet = pools.walletClient().baseUrl(origin).build()
        val heldWallet = wallet.get().uri("/hold").retrieve().bodyToMono(String::class.java).toFuture()
        try {
            assertTrue(active.await(5,java.util.concurrent.TimeUnit.SECONDS))
            val failed = assertThrows(Exception::class.java) {
                pools.provider.get().uri("$origin/next").responseSingle { _, content -> content.asString() }.block(limit)
            }
            assertTrue(generateSequence<Throwable>(failed) { it.cause }.any { it.javaClass.simpleName == "PoolAcquireTimeoutException" }, failed.toString())
            val walletFailure = assertThrows(Exception::class.java) {
                wallet.get().uri("/reserve").retrieve().bodyToMono(String::class.java).block(limit)
            }
            assertTrue(generateSequence<Throwable>(walletFailure) { it.cause }.any { it.javaClass.simpleName == "PoolAcquireTimeoutException" })
            assertEquals("ready", pools.controlClient().build().get().uri("$origin/control").retrieve().bodyToMono(String::class.java).block(limit))
        } finally {
            release.tryEmitEmpty()
            try { java.util.concurrent.CompletableFuture.allOf(held,heldWallet).get(5,java.util.concurrent.TimeUnit.SECONDS) } finally {
                pools.close()
                server.disposeNow()
            }
        }
    }
}
