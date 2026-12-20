package org.zooway.common.metrics

import org.zooway.common.observability.RuntimeNodeSample
import org.zooway.common.config.ControlClientSettings
import org.zooway.common.config.HttpClientPools
import org.zooway.common.config.NodeSettings
import org.springframework.boot.web.server.context.WebServerApplicationContext
import org.springframework.context.support.GenericApplicationContext
import org.springframework.http.client.ReactorResourceFactory
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.net.URI
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

internal class NodeSamplingTest {
    @Test fun `reporter flushes unacknowledged samples before Reactor stops and destroy never sends HTTP`() {
        val requests = LinkedBlockingQueue<String>()
        val control = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        control.createContext("/internal/observability/nodes") { exchange ->
            exchange.use {
                requests.add(it.requestBody.readAllBytes().decodeToString())
                it.sendResponseHeaders(503, -1)
            }
        }
        control.start()
        val timeout = Duration.ofSeconds(2)
        val settings = ControlClientSettings(URI("http://127.0.0.1:${control.address.port}"), "fixture", timeout, timeout)
        val node = NodeSettings("gateway","gateway","flush-test","remote",false,"", Duration.ofMinutes(1),4)
        GenericApplicationContext().use { context ->
            val pools = HttpClientPools(context.environment)
            val reporter = RuntimeNodeReporter(settings,node,pools,context)
            try {
                assertTrue(reporter.phase > ReactorResourceFactory().phase)
                assertTrue(reporter.phase < WebServerApplicationContext.GRACEFUL_SHUTDOWN_PHASE - 2)
                reporter.start()
                val first = requireNotNull(requests.poll(10,TimeUnit.SECONDS))
                reporter.stop()
                assertFalse(reporter.isRunning)
                assertEquals(first,requests.poll())
            } finally {
                reporter.destroy()
                pools.close()
                control.stop(0)
            }
            assertTrue(requests.isEmpty())
        }
    }

    @Test fun `a lost acknowledgement retries the original timestamped samples along with the next reading`() {
        val reports = LinkedBlockingQueue<List<RuntimeNodeSample>>()
        val attempts = AtomicInteger()
        NodeSampling("retry-test",listOf("protocol")).use { sampler ->
            sampler.start(Duration.ofMillis(40),4,{ emptyMap() },{ 0L },false) { batch ->
                reports.add(batch)
                if (attempts.incrementAndGet() == 2) throw IllegalStateException("simulated lost acknowledgement")
            }
            fun next() = requireNotNull(reports.poll(10,TimeUnit.SECONDS))
            assertEquals(1,next().size)
            val failed = next()
            val retry = next()
            assertEquals(4,failed.size)
            assertEquals(5,retry.size)
            assertEquals(failed.map { it.sampledAt() },retry.take(4).map { it.sampledAt() })
        }
    }

    @Test fun `shutdown sends the pending partial batch and every subsequent sample while requests drain`() {
        val reports = LinkedBlockingQueue<List<RuntimeNodeSample>>()
        val partial = CountDownLatch(1)
        val proceed = CountDownLatch(1)
        val ticks = AtomicInteger()
        NodeSampling("shutdown-test",listOf("gateway")).use { sampler ->
            sampler.start(Duration.ofMillis(40),4,{
                if (ticks.incrementAndGet() == 7) {
                    partial.countDown()
                    check(proceed.await(5,TimeUnit.SECONDS))
                }
                emptyMap()
            },{ 0L },false,reports::add)
            fun next() = requireNotNull(reports.poll(10,TimeUnit.SECONDS))
            try {
                assertEquals(1,next().size)
                assertEquals(4,next().size)
                assertTrue(partial.await(10,TimeUnit.SECONDS))
                sampler.beginDrain()
            } finally { proceed.countDown() }
            assertEquals(2,next().size)
            assertEquals(1,next().size)
            assertEquals(1,next().size)
        }
    }
}
