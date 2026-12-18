package org.zooway.protocol.billing

import org.zooway.common.config.HttpClientPools
import org.springframework.core.env.StandardEnvironment
import org.zooway.common.billing.RealtimeFunding
import org.zooway.common.config.ControlClientSettings
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ExecutionException
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import reactor.core.publisher.Mono
import reactor.netty.http.server.HttpServer

internal class ProtocolFundsControlTest {
    @Test fun `arm and unused expire independently while a slower Batch manifest can finish`(@TempDir temp: Path) {
        val calls = LinkedBlockingQueue<String>()
        val server = HttpServer.create().host("127.0.0.1").port(0).handle { request, response ->
            calls.add(request.uri().substringBefore('?'))
            request.receive().then(Mono.defer {
                if (request.uri().startsWith("/internal/batch-manifests/"))
                    Mono.delay(Duration.ofMillis(2600)).then(response.status(204).send())
                else Mono.never<Void>()
            })
        }.bindNow()
        val pools = HttpClientPools(StandardEnvironment())
        try {
            val url = URI("http://127.0.0.1:${server.port()}")
            val control = ProtocolFundsControl(pools, ControlClientSettings(url, "fixture", Duration.ofSeconds(5), Duration.ofSeconds(2)))
            val file = Files.writeString(temp.resolve("manifest"), "line evidence")
            control.manifest("e", "f", "p", "model", "digest", file, null).block(Duration.ofSeconds(10))
            assertEquals("/internal/batch-manifests/e/f", calls.remove())
            val s = RealtimeFunding(UUID.randomUUID(), UUID.randomUUID(), "session", "attempt", "voice", "ep", Instant.now())
            for ((path, action) in listOf("arm/1/2" to control.arm(s,1,2), "unused/2" to control.unused(s,2))) {
                val future = action.toFuture()
                assertEquals("/internal/billing/realtime/$path", calls.poll(3, TimeUnit.SECONDS))
                val error = assertThrows(ExecutionException::class.java) { future.get(4, TimeUnit.SECONDS) }
                assertInstanceOf(TimeoutException::class.java, error.cause)
            }
            assertTrue(calls.isEmpty())
        } finally { pools.close(); server.disposeNow() }
    }
}
