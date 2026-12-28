package org.zooway.gateway.chat

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.reactivestreams.Publisher
import org.springframework.core.io.buffer.DataBuffer
import org.springframework.core.io.buffer.DefaultDataBufferFactory
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.server.reactive.AbstractServerHttpResponse
import org.zooway.common.catalog.ChatApi
import org.zooway.common.catalog.RewriteRules
import org.zooway.common.catalog.RuntimeCatalog
import org.zooway.common.catalog.rewrite.HeaderRewrites
import org.zooway.common.catalog.rewrite.RewriteValues
import org.zooway.common.delegation.FAILOVER_HEADER
import org.zooway.common.delegation.PROVIDER_HTTP_ERROR
import org.zooway.common.observability.AttemptRef
import org.zooway.gateway.config.GatewaySettings
import org.zooway.gateway.routing.GatewayModels
import java.net.URI
import java.time.Duration
import reactor.core.publisher.Mono
import tools.jackson.databind.node.JsonNodeFactory

class RewriteDeliveryTest {
    private val source = ChatApi.RESPONSES
    private val wire = ChatApi.CHAT_COMPLETIONS
    private val receipt = RewriteRules.Header("X-Upstream-Id", "x-request-id", null, null, null)

    @Test fun actualWireApiAndEndpointOverrideAreBoundToTheSelectedPublicationSnapshot() {
        val routes = GatewayModels(GatewaySettings("remote", URI("http://127.0.0.1"), Duration.ofSeconds(2)))
        fun transport(rules: RewriteRules) = RuntimeCatalog.Transport(emptyMap(), emptyMap(), null, null, emptyList(), null, rules)
        val edit = RewriteRules.Body("set", "temperature", JsonNodeFactory.instance.numberNode(1), null, null)
        val defaults = transport(RewriteRules(mapOf(wire.profile to listOf(edit)), null, listOf(receipt)))
        val disabled = transport(RewriteRules(mapOf(wire.profile to emptyList()), null, emptyList()))
        val ids = listOf("a", "b")
        val endpoints = ids.map { RuntimeCatalog.Endpoint(it, "p", "model", null, null,
            setOf(wire.profile, ChatApi.GEMINI.profile), null, emptyMap(), null, null, true, emptySet(),
            setOf(wire.profile, source.profile, ChatApi.GEMINI.profile), "passed", "",
            mapOf(source.profile to wire.profile), null, emptyMap()) }
        val publication = RuntimeCatalog.Publication("public", "model", ids, emptyMap())
        fun install(revision: Long, outbound: RuntimeCatalog.Outbound?) {
            val catalog = RuntimeCatalog(revision, emptyList(), endpoints, listOf(publication), emptyList(),
                RuntimeCatalog.ChatFailover(emptySet(), emptyMap()), outbound, emptyList())
            routes.prepare(catalog)()
        }
        install(7L, RuntimeCatalog.Outbound(mapOf("p" to defaults), mapOf("b" to disabled), emptyMap(), null))
        val selected = routes.byName.getValue("public")
        install(8L, null)
        assertEquals(7L, selected.catalogRevision)
        assertTrue(selected.rewrite("a", source)?.body != null)
        assertSame(selected.rewrite("a", wire), selected.rewrite("a", source))
        assertTrue(selected.rewrite("a", ChatApi.GEMINI)?.headers != null)
        assertNull(selected.rewrite("a", ChatApi.GEMINI)?.body)
        assertNull(selected.rewrite("b", source))
        assertNull(selected.rewrite("a", ChatApi.SYSTEM_ONE))
        assertEquals(8L, routes.byName.getValue("public").catalogRevision)
        assertNull(routes.byName.getValue("public").rewrite("a", source))
    }

    @Test fun retryAndFinalErrorNeverExposePrivateOrProviderHeaders() {
        val plan = checkNotNull(HeaderRewrites.compile(emptyList(), listOf(receipt), emptySet(), null, emptySet()))
        val downstream = Response()
        downstream.headers.set("X-Request-Id", "public")
        fun deliver(status: HttpStatus, id: String, retry: Boolean) {
            val candidate = CandidateResponse(downstream, rewrite = plan)
            candidate.statusCode = status
            val upstream = HttpHeaders().apply { set("X-Request-Id", id) }
            plan.writeResponse(upstream, candidate.headers, RewriteValues(AttemptRef("public", id), "model"))
            if (retry) {
                candidate.headers.set(FAILOVER_HEADER, PROVIDER_HTTP_ERROR)
                candidate.retryBeforeCommit(true, setOf(503)) { Mono.just(true) }
            }
            candidate.setComplete().block(Duration.ofSeconds(2))
        }
        deliver(HttpStatus.SERVICE_UNAVAILABLE, "rejected", true)
        assertFalse(downstream.isCommitted)
        assertEquals(setOf("X-Request-Id"), downstream.headers.headerNames())
        deliver(HttpStatus.OK, "winner", false)
        assertEquals(setOf("X-Request-Id", "X-Upstream-Id"), downstream.headers.headerNames())
        assertEquals("public", downstream.headers.getFirst("X-Request-Id"))
        assertEquals("winner", downstream.headers.getFirst("X-Upstream-Id"))

        val failed = Response()
        val candidate = CandidateResponse(failed, rewrite = plan)
        candidate.statusCode = HttpStatus.BAD_GATEWAY
        val upstream = HttpHeaders().apply { set("X-Request-Id", "not-delivered") }
        plan.writeResponse(upstream, candidate.headers, RewriteValues(AttemptRef("public", "a"), "model"))
        candidate.setComplete().block(Duration.ofSeconds(2))
        assertTrue(failed.headers.isEmpty())
    }

    private class Response : AbstractServerHttpResponse(DefaultDataBufferFactory.sharedInstance) {
        override fun writeWithInternal(body: Publisher<out DataBuffer>): Mono<Void> = error("Unexpected body")
        override fun writeAndFlushWithInternal(body: Publisher<out Publisher<out DataBuffer>>): Mono<Void> = error("Unexpected stream")
        override fun applyHeaders() {}
        override fun applyCookies() {}
        override fun applyStatusCode() {}
        override fun <T : Any> getNativeResponse(): T = error("No network in this test")
    }
}
