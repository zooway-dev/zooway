package org.zooway.gateway.access

import com.sun.net.httpserver.HttpServer
import org.zooway.common.access.AccessSnapshot
import org.zooway.common.access.ModelKeyFormat
import org.zooway.common.access.ModelKeyIdentity
import org.zooway.common.access.WebAudience
import org.zooway.common.access.WebSession
import org.zooway.common.config.*
import org.zooway.common.id.UuidV7
import org.zooway.common.observability.AttemptRef
import org.zooway.gateway.api.paths.ChatEndpoints
import org.zooway.gateway.config.*
import org.zooway.gateway.customerconcurrency.CustomerConcurrencyAdmission
import org.zooway.gateway.customerconcurrency.HttpCustomerConcurrencyControl
import org.zooway.gateway.customerrate.CustomerRateAdmission
import org.zooway.gateway.observability.GatewayAttempts
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.time.Instant
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.boot.web.server.autoconfigure.ServerProperties
import org.springframework.context.support.GenericApplicationContext
import org.springframework.core.env.MapPropertySource
import org.springframework.core.env.StandardEnvironment
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.server.reactive.ReactorHttpHandlerAdapter
import org.springframework.util.unit.DataSize
import org.springframework.web.server.ResponseStatusException
import org.springframework.web.server.ServerWebExchange
import org.springframework.web.server.adapter.WebHttpHandlerBuilder
import reactor.core.publisher.Flux
import reactor.core.publisher.Mono
import reactor.core.publisher.Sinks
import tools.jackson.databind.json.JsonMapper

internal class PlaygroundLoopbackTest {
    private val timeout = Duration.ofSeconds(10)
    private val mapper = JsonMapper.builder().build()
    private val secret = ModelKeyFormat.PREFIX + "b".repeat(ModelKeyFormat.RANDOM_LENGTH)
    private val identity = ModelKeyIdentity(UuidV7.create(), UuidV7.create(), UuidV7.create(), credentialHash(secret))
    private val session = WebSession(WebAudience.PORTAL, "a".repeat(64), identity.userId, Instant.now().plusSeconds(60))
    private val tickets = ModelTickets()
    private val snapshots = AtomicInteger()
    private val lookups = AtomicInteger()
    private val calls = AtomicInteger()
    private val oldRead = CountDownLatch(1)
    private val issued = CountDownLatch(1)
    private val releaseOldRead = CountDownLatch(1)
    private val first = "data: {\"text\":\"首帧\"}\n\n"
    private val last = "data: [DONE]\n\n"
    private val finish = Sinks.empty<Void>()
    private val requestId = UuidV7.create().toString()

    private fun setupControl(control: HttpServer, key: AccessSnapshot.Client, pendingGrant: Boolean = false) {
        control.createContext("/internal/accounts/access") { exchange ->
            val beforeIssue = snapshots.incrementAndGet() == 1
            if (beforeIssue) {
                oldRead.countDown()
                check(releaseOldRead.await(10, TimeUnit.SECONDS))
            }
            val access = AccessSnapshot(if (beforeIssue && !pendingGrant) emptyMap() else mapOf(identity.digest to key),
                mapOf(identity.teamId to if (beforeIssue && pendingGrant) emptySet() else setOf("chat")))
            val body = mapper.writeValueAsBytes(access)
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        control.createContext(WebSession.PLAYGROUND.replace("{team}", identity.teamId.toString())) { exchange ->
            lookups.incrementAndGet()
            val request = mapper.readTree(exchange.requestBody.readAllBytes())
            check(request.path("digest").asString() == session.digest && request.path("audience").asString() == "PORTAL")
            val body = mapper.writeValueAsBytes(identity)
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
            issued.countDown()
        }
    }

    private fun access(control: URI, pools: HttpClientPools, context: GenericApplicationContext): ManagedAccess {
        val token = UuidV7.create().toString()
        val settings = GatewayAccountSettings(control, token, snapshotTtl = Duration.ofMinutes(5),
            refreshInterval = Duration.ofMinutes(2), timeout = timeout)
        val customers = CustomerConcurrencyAdmission(HttpCustomerConcurrencyControl(pools, settings),
            CustomerConcurrencySettings("playground"))
        val rates = CustomerRateAdmission(pools, settings, ServerProperties(), context)
        val env = context.environment
        env.propertySources.addFirst(MapPropertySource("test", mapOf("ZOOWAY_LOG_REPORT_TOKEN" to token)))
        val reporting = LogReportingSettings(env, ControlClientSettings(control, token, timeout, timeout), LocalDiskSettings(env))
        return ManagedAccess(pools, settings, customers, rates, mapper, tickets, reporting,
            GatewayNodeSettings("playground", DataSize.ofMegabytes(1)))
    }

    private fun answer(exchange: ServerWebExchange): Mono<Void> {
        assertNull(exchange.request.headers.getFirst(HttpHeaders.AUTHORIZATION))
        assertNull(exchange.request.headers.getFirst(HttpHeaders.COOKIE))
        assertNull(exchange.request.headers.getFirst("X-Internal-Only"))
        assertNull(exchange.attributes[DiagnosticDispatch.attribute])
        val response = exchange.response
        response.headers.set("X-Request-Id", requestId)
        fun buffer(text: String) = response.bufferFactory().wrap(text.toByteArray())
        if (calls.incrementAndGet() == 2) {
            response.statusCode = HttpStatus.TOO_MANY_REQUESTS
            response.headers.contentType = MediaType.APPLICATION_JSON
            response.headers.set(HttpHeaders.RETRY_AFTER, "7")
            return response.writeWith(Mono.just(buffer("""{"error":"busy"}""")))
        }
        response.headers.contentType = MediaType.TEXT_EVENT_STREAM
        return response.writeAndFlushWith(Flux.just(Mono.just(buffer(first)),
            finish.asMono().then(Mono.fromSupplier { buffer(last) })))
    }

    private fun handle(exchange: ServerWebExchange, access: ManagedAccess, playground: Playground): Mono<Void> {
        if (exchange.request.uri.rawPath == ChatEndpoints.CHAT_COMPLETIONS) {
            val attempts = GatewayAttempts(Instant.now())
            val header = exchange.request.headers.getFirst(HttpHeaders.AUTHORIZATION)
            if (exchange.request.headers.getFirst("X-Test-Direct") == "1") assertEquals("Bearer $secret", header)
            else assertTrue(header?.startsWith("Bearer lgd_") == true)
            return access.authenticate(exchange, { clean ->
                assertEquals(identity.keyId, attempts.client?.keyId())
                assertThrows(ResponseStatusException::class.java) { tickets.consume(exchange) }
                clean.request.body.doOnNext { org.springframework.core.io.buffer.DataBufferUtils.release(it) }
                    .then(Mono.defer { answer(clean) })
            }, ChatEndpoints.CHAT_COMPLETIONS).contextWrite {
                it.put(GatewayAttempts::class.java, attempts).put(AttemptRef::class.java, attempts.current)
            }
        }
        exchange.attributes[WebSession::class.java.name] = session
        exchange.response.beforeCommit { Mono.fromRunnable { exchange.response.headers.set("X-Request-Id", "outer") } }
        return playground.send(exchange, identity.teamId)
    }

    private fun loopback(key: AccessSnapshot.Client,
                         inspect: (HttpClient, HttpRequest, HttpResponse<InputStream>, ExecutorService) -> Unit) {
        val workers = Executors.newVirtualThreadPerTaskExecutor()
        val control = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        control.executor = workers
        setupControl(control, key)
        control.start()
        val uri = URI("http://127.0.0.1:${control.address.port}")
        val pools = HttpClientPools(StandardEnvironment())
        val context = GenericApplicationContext()
        val access = access(uri, pools, context)
        val playground = Playground(access, tickets, pools, GatewaySettings("remote", uri, timeout))
        val handler = WebHttpHandlerBuilder.webHandler { handle(it, access, playground) }.build()
        val gateway = reactor.netty.http.server.HttpServer.create().host("127.0.0.1").port(0)
            .handle(ReactorHttpHandlerAdapter(handler)).bindNow()
        val client = HttpClient.newHttpClient()
        try {
            access.startRefresh()
            assertTrue(oldRead.await(8, TimeUnit.SECONDS))
            val path = "/portal/v1/api/account/teams/${identity.teamId}/playground/v1/chat/completions"
            val request = HttpRequest.newBuilder(URI("http://127.0.0.1:${gateway.port()}$path")).timeout(timeout)
                .header("Authorization", "Bearer lgs_" + "p".repeat(43))
                .header("Content-Type", "application/json").header("Cookie", "ignore=me").header("X-Internal-Only", "ignore")
                .POST(HttpRequest.BodyPublishers.ofString("""{"model":"chat","stream":true}""")).build()
            val response = client.sendAsync(request, HttpResponse.BodyHandlers.ofInputStream())
            assertTrue(issued.await(8, TimeUnit.SECONDS))
            releaseOldRead.countDown()
            inspect(client, request, response.get(8, TimeUnit.SECONDS), workers)
        } finally {
            releaseOldRead.countDown()
            finish.tryEmitEmpty()
            access.stopRefresh()
            gateway.disposeNow()
            client.close()
            pools.close()
            context.close()
            control.stop(0)
            workers.close()
        }
    }

    @Test fun `diagnostic Key already exists but its team grant was saved during a snapshot read`() {
        val control = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val pools = HttpClientPools(StandardEnvironment())
        val context = GenericApplicationContext()
        val access = access(URI("http://127.0.0.1:${control.address.port}"), pools, context)
        try {
            val key = AccessSnapshot.Client(identity.keyId, identity.userId, identity.teamId, true, false, 1L, "")
            setupControl(control, key, pendingGrant = true)
            control.start()
            access.startRefresh()
            assertTrue(oldRead.await(8, TimeUnit.SECONDS))
            val firstProbe = access.prepareDiagnostic(identity, "chat").toFuture()
            releaseOldRead.countDown()
            firstProbe.get(8, TimeUnit.SECONDS)
            assertEquals(2, snapshots.get())
            access.prepareDiagnostic(identity, "chat").block(timeout)
            assertEquals(2, snapshots.get())
            access.prepareDiagnostic(identity, "ungranted").block(timeout)
            assertEquals(3, snapshots.get())
            assertEquals(0, lookups.get())
            assertEquals(0, calls.get())
        } finally {
            releaseOldRead.countDown()
            access.stopRefresh()
            pools.close()
            context.close()
            control.stop(0)
        }
    }

    @Test fun `first message outpaces a stale snapshot and flushes SSE before completion then forwards a JSON refusal`() {
        val key = AccessSnapshot.Client(identity.keyId, identity.userId, identity.teamId, true, false, 1L, "")
        loopback(key) { client, request, stream, workers ->
            assertEquals(200, stream.statusCode())
            assertEquals(requestId, stream.headers().firstValue("X-Request-Id").orElse(""))
            stream.body().use { input ->
                val prefix = CompletableFuture.supplyAsync({ input.readNBytes(first.toByteArray().size) }, workers)
                assertArrayEquals(first.toByteArray(), prefix.get(5, TimeUnit.SECONDS))
                finish.tryEmitEmpty()
                val tail = CompletableFuture.supplyAsync({ input.readAllBytes() }, workers)
                assertArrayEquals(last.toByteArray(), tail.get(5, TimeUnit.SECONDS))
            }
            val refused = client.send(request, HttpResponse.BodyHandlers.ofString())
            assertEquals(429, refused.statusCode())
            assertEquals("7", refused.headers().firstValue("Retry-After").orElse(""))
            assertEquals("""{"error":"busy"}""", refused.body())
            assertEquals(2, calls.get())
            assertEquals(2, lookups.get())
            assertEquals(2, snapshots.get())
        }
    }

    @Test fun `a cached effective deadline rejects both Playground and direct calls before dispatch without refreshing again`() {
        val key = AccessSnapshot.Client(identity.keyId, identity.userId, identity.teamId, true, false, 1L, "",
            Instant.EPOCH, emptySet(), null, false)
        loopback(key) { client, portal, first, _ ->
            assertEquals(401, first.statusCode())
            first.body().use {
                assertEquals("authentication_error", mapper.readTree(it).path("error").path("type").asString())
            }
            val direct = HttpRequest.newBuilder(portal.uri().resolve(ChatEndpoints.CHAT_COMPLETIONS)).timeout(timeout)
                .header("Authorization", "Bearer $secret").header("Content-Type", "application/json")
                .header("X-Test-Direct", "1").POST(HttpRequest.BodyPublishers.ofString("""{"model":"chat"}""")).build()
            for (request in listOf(portal, direct)) {
                val response = client.send(request, HttpResponse.BodyHandlers.ofString())
                assertEquals(401, response.statusCode())
                assertEquals("authentication_error", mapper.readTree(response.body()).path("error").path("type").asString())
            }
            assertEquals(0, calls.get())
            assertEquals(2, lookups.get())
            assertEquals(2, snapshots.get())
        }
    }
}
