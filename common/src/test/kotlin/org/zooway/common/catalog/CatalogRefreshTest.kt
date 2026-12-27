package org.zooway.common.catalog

import java.net.URI
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.core.env.StandardEnvironment
import org.zooway.common.config.ControlClientSettings
import org.zooway.common.config.HttpClientPools
import reactor.core.publisher.Mono
import reactor.core.publisher.Sinks
import reactor.core.scheduler.Schedulers
import reactor.netty.http.server.HttpServer
import reactor.netty.http.server.HttpServerRequest
import reactor.netty.http.server.HttpServerResponse

internal class CatalogRefreshTest {
    private val limit = Duration.ofSeconds(8)

    private fun HttpServerResponse.snapshot(revision: Long) = header("Content-Type", "application/json")
        .header("ETag", "\"$revision\"").sendString(Mono.just(
            """{"revision":$revision,"providers":[],"endpoints":[],"publications":[],"taskRetryRules":[]}""")).then()

    private class Node(private val pending: Long? = null, reply: (HttpServerRequest, HttpServerResponse) -> Mono<Void>) :
        CatalogConsumer, EndpointValidationResults, AutoCloseable {
        private val pools = HttpClientPools(StandardEnvironment())
        private val server = HttpServer.create().host("127.0.0.1").port(0).handle { request, response ->
            reply(request, response)
        }.bindNow()
        val catalog = CatalogRefresh(listOf(this), pools, ControlClientSettings(URI("http://127.0.0.1:${server.port()}"),
            "placeholder", Duration.ofSeconds(5), Duration.ofSeconds(5)))
        val installed = CopyOnWriteArrayList<Long>()
        override val managedCredentialIssue: String? = null
        override var endpointChecks = emptyList<RuntimeCatalog.EndpointCheck>()

        override fun prepare(catalog: RuntimeCatalog): () -> Unit {
            check(!Schedulers.isInNonBlockingThread())
            return {
                installed.add(catalog.revision())
                endpointChecks = if (catalog.revision() == pending) listOf(RuntimeCatalog.EndpointCheck("selected", null))
                    else emptyList()
            }
        }

        override fun close() {
            pools.close()
            server.disposeNow()
        }
    }

    @Test fun concurrentTrialsJoinAnOlderPollAndShareOneFollowUpEvenAfterCancellation() {
        val reads = AtomicInteger()
        val poll = CountDownLatch(1)
        val release = Sinks.empty<Void>()
        Node { _, response ->
            if (reads.incrementAndGet() == 1) {
                poll.countDown()
                release.asMono().then(response.snapshot(1))
            } else response.snapshot(2)
        }.use { node ->
            val scheduled = CompletableFuture.runAsync { node.catalog.refresh() }
            assertTrue(poll.await(5, TimeUnit.SECONDS))
            val waiting = List(12) { node.catalog.syncForTrial(2).toFuture() }
            waiting.first().cancel(true)
            release.tryEmitEmpty()
            CompletableFuture.allOf(scheduled, *waiting.drop(1).toTypedArray()).get(8, TimeUnit.SECONDS)
            node.catalog.syncForTrial(1).then(node.catalog.syncForTrial(2)).block(limit)
            assertEquals(listOf(1L, 2L), node.installed)
            assertEquals(2, reads.get())
        }
    }

    @Test fun failedValidationCannotAcknowledgeTheRevisionAndRecoveryInstallsTheApprovedSnapshot() {
        val calls = CopyOnWriteArrayList<String>()
        val reports = AtomicInteger()
        Node(pending = 7) { request, response ->
            calls.add(request.uri())
            when {
                request.uri() == "/internal/catalog/validation/7" ->
                    request.receive().then(response.status(if (reports.incrementAndGet() == 1) 503 else 204).send().then())
                reports.get() == 2 -> response.snapshot(8)
                request.requestHeaders().contains("If-None-Match") -> response.status(304).send().then()
                else -> response.snapshot(7)
            }
        }.use { node ->
            val sync = node.catalog.syncForTrial(7).subscribeOn(Schedulers.parallel())
            assertTrue(calls.isEmpty())
            assertEquals(7L, node.catalog.readSnapshot().block(limit)?.revision())
            assertTrue(node.installed.isEmpty())
            assertThrows(IllegalStateException::class.java) { sync.block(limit) }
            sync.block(limit)
            node.catalog.syncForTrial(8).block(limit)
            assertEquals(listOf(7L, 7L, 8L), node.installed)
            assertEquals(6, calls.size)
        }
    }

    @Test fun unchangedOrOlderRepliesCannotMeetANewerRequirementOrRollBackConsumers() {
        val reads = AtomicInteger()
        Node { _, response ->
            when (reads.incrementAndGet()) {
                1 -> response.snapshot(5)
                2 -> response.status(304).send().then()
                else -> response.snapshot(4)
            }
        }.use { node ->
            node.catalog.afterSingletonsInstantiated()
            repeat(2) { assertThrows(IllegalStateException::class.java) { node.catalog.syncForTrial(6).block(limit) } }
            node.catalog.syncForTrial(5).block(limit)
            assertEquals(3, reads.get())
            assertEquals(listOf(5L), node.installed)
        }
    }
}
