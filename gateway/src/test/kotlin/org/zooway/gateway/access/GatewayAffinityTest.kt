package org.zooway.gateway.access

import org.zooway.common.observability.AttemptRef
import org.zooway.gateway.config.GatewayAccountSettings
import java.net.URI
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.http.HttpMethod
import org.springframework.http.HttpStatus
import org.springframework.web.reactive.function.client.ClientResponse
import org.springframework.web.reactive.function.client.WebClient
import reactor.core.publisher.Mono
import reactor.core.publisher.Sinks

internal class GatewayAffinityTest {
    @Test fun `cache misses share a lookup and confirming B does not wait for a slow Control`() {
        val calls = AtomicInteger()
        val gate = Sinks.empty<Void>()
        val put = CountDownLatch(1)
        val http = WebClient.builder().exchangeFunction { request ->
            if (request.method() == HttpMethod.GET) {
                calls.incrementAndGet()
                Mono.just(ClientResponse.create(HttpStatus.OK).header("Content-Type", "application/json")
                    .body("""{"endpointId":null}""").build())
            } else {
                put.countDown()
                gate.asMono().thenReturn(ClientResponse.create(HttpStatus.NO_CONTENT).build())
            }
        }.build()
        val affinity = GatewayAffinity(http, GatewayAccountSettings(URI.create("http://localhost"), "", timeout = Duration.ofSeconds(4)))
        val key = GatewayAffinity.Key(UUID.randomUUID(), "model", "openai-chat", 7, "business")
        try {
            val initial = Mono.zip(affinity.preference(key), affinity.preference(key)).block()!!
            assertNull(initial.t1.endpointId())
            assertNull(initial.t2.endpointId())
            assertEquals(1, calls.get())
            affinity.remember(key, "B", AttemptRef("request", "attempt"))
            assertTrue(put.await(2, TimeUnit.SECONDS))
            assertEquals("B", affinity.preference(key).block()?.endpointId())
            assertEquals(1, calls.get())
            assertNull(affinity.preference(key.copy(revision = 8)).block()?.endpointId())
            assertEquals(2, calls.get())
        } finally {
            gate.tryEmitEmpty()
            affinity.close()
        }
    }
}
