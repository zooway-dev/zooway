package org.zooway.gateway.chat

import org.zooway.common.catalog.ChatApi
import java.net.URI
import java.util.function.BiConsumer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Test
import org.springframework.core.io.buffer.DataBuffer
import org.springframework.http.HttpCookie
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpMethod
import org.springframework.http.MediaType
import org.springframework.http.server.reactive.AbstractServerHttpRequest
import org.springframework.http.server.reactive.ServerHttpRequestDecorator
import org.springframework.util.LinkedMultiValueMap
import reactor.core.publisher.Flux

internal class ChatProtocolRequestTest {
    private val native = object : AbstractServerHttpRequest(HttpMethod.POST,
        URI.create("https://client.example/team/v1/messages?region=two%20words&region=b"), "/team", HttpHeaders.EMPTY) {
        override fun getBody(): Flux<DataBuffer> = Flux.empty()
        override fun initCookies() = LinkedMultiValueMap<String, HttpCookie>()
        override fun initSslInfo() = null
        @Suppress("UNCHECKED_CAST")
        override fun <T : Any> getNativeRequest() = this as T
    }
    private val clientHeaders = object : HttpHeaders() {
        override fun forEach(action: BiConsumer<in String, in MutableList<String>>) =
            error("Delegation must not walk the client's entire header map")
    }.apply {
        setBearerAuth("client")
        set("Cookie", "session=client")
        set("X-Request-Id", "client")
        set("X-Unlisted", "private")
        add("Accept", "application/json")
        add("Accept", "text/event-stream")
        add("anthropic-beta", "one")
        add("anthropic-beta", "two")
    }
    private val incoming = object : ServerHttpRequestDecorator(native) {
        override fun getHeaders(): HttpHeaders = clientHeaders
    }

    @Test fun `remote Messages replaces authority and query and forwards only permitted values`() {
        val target = ChatGateway.Target(ChatApi.MESSAGES, URI.create("https://protocol.example/team"))
        val request = target.request(incoming, "service").build()
        assertEquals(URI.create("https://protocol.example/team/internal/messages"), request.uri)
        assertEquals("/team", request.path.contextPath().value())
        assertEquals(native.id, request.id)
        assertSame(native, ServerHttpRequestDecorator.getNativeRequest<Any>(request))
        assertEquals("Bearer service", request.headers.getFirst("Authorization"))
        assertEquals(MediaType.APPLICATION_JSON, request.headers.contentType)
        assertEquals(listOf("one", "two"), request.headers["anthropic-beta"])
        assertEquals(listOf("application/json", "text/event-stream"), request.headers["Accept"])
        assertNull(request.headers["Cookie"])
        assertNull(request.headers["X-Request-Id"])
        assertNull(request.headers["X-Unlisted"])
        assertEquals("Bearer client", incoming.headers.getFirst("Authorization"))
    }

    @Test fun `embedded Chat replaces only the path and a new attempt owns fresh headers`() {
        val target = ChatGateway.Target(ChatApi.CHAT_COMPLETIONS, URI.create("embedded://protocol/team"))
        val first = target.request(incoming, null).headers { it.add("X-Request-Id", "first") }.build()
        val next = target.request(incoming, null).build()
        assertEquals("https://client.example/team/internal/chat/completions?region=two%20words&region=b", next.uri.toString())
        assertEquals(listOf("two words", "b"), next.queryParams["region"])
        assertEquals("/internal/chat/completions", next.path.pathWithinApplication().value())
        assertEquals("first", first.headers.getFirst("X-Request-Id"))
        assertNull(next.headers["X-Request-Id"])
        assertNull(next.headers["Authorization"])
        assertNull(next.headers["anthropic-beta"])
        assertEquals(listOf("application/json", "text/event-stream"), next.headers["Accept"])
    }
}
