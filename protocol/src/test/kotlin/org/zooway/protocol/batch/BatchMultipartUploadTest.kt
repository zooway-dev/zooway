package org.zooway.protocol.batch

import org.zooway.common.catalog.ChatApi
import org.zooway.common.config.ControlClientSettings
import org.zooway.common.config.DelegationSettings
import org.zooway.common.config.HttpClientPools
import org.zooway.common.config.NodeSettings
import org.zooway.common.lifecycle.InFlightCalls
import org.zooway.protocol.TestProviders
import org.zooway.protocol.billing.ProtocolFundsControl
import org.zooway.protocol.catalog.UpstreamAuth
import org.zooway.protocol.catalog.UpstreamEndpoint
import org.zooway.protocol.config.ProtocolBodySettings
import org.zooway.protocol.llm.ChatRoute
import org.zooway.protocol.llm.FixtureChatClient
import org.zooway.protocol.llm.transport.StandardChatWire
import org.zooway.protocol.llm.validation.RequestProfiles
import org.zooway.protocol.llm.validation.policyFor
import org.zooway.protocol.transport.OutboundHeaders
import org.zooway.protocol.transport.ProviderHttpClients
import org.zooway.protocol.transport.UpstreamProxy
import io.netty.handler.codec.http.multipart.FileUpload
import java.net.URI
import java.time.Duration
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.core.env.StandardEnvironment
import org.springframework.core.io.buffer.DefaultDataBufferFactory
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpMethod
import org.springframework.http.MediaType
import org.springframework.util.unit.DataSize
import org.springframework.web.reactive.function.client.WebClient
import reactor.core.publisher.Flux
import reactor.core.publisher.Mono
import reactor.netty.http.server.HttpServer
import reactor.netty.http.server.HttpServerRequest
import reactor.netty.http.server.HttpServerResponse
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.ObjectNode

internal class BatchMultipartUploadTest {
    private val mapper = JsonMapper.shared()
    private val timeout = Duration.ofSeconds(10)

    @Test fun `provider decodes the batch purpose and the rewritten JSONL using the transmitted boundary`() {
        val server = HttpServer.create().host("127.0.0.1").port(0).route { routes ->
            routes.post("/v1/files", ::fileReceipt)
            routes.put("/internal/batch-manifests/kimi-batch/file-test") { request, response ->
                request.receive().then(response.status(204).send())
            }
        }.bindNow()
        val pools = HttpClientPools(StandardEnvironment())
        try {
            val protocol = protocol(URI("http://127.0.0.1:${server.port()}"), pools)
            val first = """{"custom_id":"row-one","method":"POST","url":"/v1/chat/completions","body":{"model":"public","messages":[{"role":"user","content":"保留正文"}]}}"""
            val rows = listOf(first, first.replace("row-one", "row-two"))
            val body = DefaultDataBufferFactory.sharedInstance.wrap(rows.joinToString("\n", postfix = "\n").toByteArray())
            val receipt = protocol.exchange("kimi-batch", HttpMethod.POST, "/files", "public", System.currentTimeMillis() + timeout.toMillis(),
                Flux.just(body), "selected.jsonl") { reply -> reply.bodyToMono(ObjectNode::class.java) }.block(timeout)!!

            val type = MediaType.parseMediaType(receipt.text("contentType"))
            assertTrue(MediaType.MULTIPART_FORM_DATA.isCompatibleWith(type))
            assertFalse(type.getParameter("boundary").isNullOrBlank())
            assertTrue(receipt["authorized"].booleanValue())
            assertEquals("configured", receipt.text("endpointHeader"))
            assertFalse(receipt["inheritedHeaders"].booleanValue())
            val parts = receipt["parts"]
            assertEquals(2, parts.size())
            val purpose = parts.single { it.text("name") == "purpose" }
            assertEquals("batch", purpose.text("value"))
            val file = parts.single { it.text("name") == "file" }
            assertEquals("selected.jsonl", file.text("filename"))
            assertEquals(MediaType.APPLICATION_OCTET_STREAM_VALUE, file.text("type"))
            val expected = rows.map { mapper.readTree(it.replace("\"public\"", "\"kimi-k3\"")) }
            assertEquals(expected, file.text("value").trimEnd('\n').lines().map(mapper::readTree))
        } finally {
            pools.close()
            server.disposeNow()
        }
    }

    private fun JsonNode.text(name: String): String {
        val field = path(name)
        assertTrue(field.isString, "Expected string field $name")
        return field.asString()
    }

    private fun fileReceipt(request: HttpServerRequest, response: HttpServerResponse): Mono<Void> {
        val headers = request.requestHeaders()
        val receipt = mapper.createObjectNode().put("id", "file-test").put("contentType", headers.get(HttpHeaders.CONTENT_TYPE))
            .put("authorized", headers.get(HttpHeaders.AUTHORIZATION) == "Bearer fixture-token")
            .put("endpointHeader", headers.get("X-Upload-Source"))
            .put("inheritedHeaders", headers.contains(HttpHeaders.COOKIE) || headers.contains("X-Process-Default"))
        val parts = receipt.putArray("parts")
        return request.receiveForm().doOnNext { part ->
            val captured = parts.addObject().put("name", part.name).put("value", part.getString(Charsets.UTF_8))
            if (part is FileUpload) captured.put("filename", part.filename).put("type", part.contentType)
        }.then(Mono.defer {
            response.header(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE).sendString(Mono.just(receipt.toString())).then()
        })
    }

    private fun protocol(origin: URI, pools: HttpClientPools): BatchProtocol {
        val size = DataSize.ofMegabytes(1)
        val builder = WebClient.builder().defaultCookie("process", "fixture").defaultHeader("X-Process-Default", "fixture")
        val clients = ProviderHttpClients(pools, builder, ProtocolBodySettings(size, size))
        val names = ChatApi.entries.map { it.profile } + "kimi-chat"
        val locations = names.associateWith { "classpath:/validation/$it.json" }
        val headers = OutboundHeaders.compile("kimi-batch", mapOf("X-Upload-Source" to "configured"), emptyMap())
        val target = UpstreamEndpoint("kimi-batch", "kimi-official", "kimi-k3", null, origin.resolve("/v1"), "", headers,
            UpstreamProxy(), UpstreamAuth.BEARER, true, managedKey = "fixture-token")
        val profiles = RequestProfiles(locations, emptyMap(), mapper, TestProviders.formatProviders)
        val route = ChatRoute(target, FixtureChatClient(mapper), TestProviders.usage.single { it.id == "kimi-chat" }, profiles,
            "kimi-chat", StandardChatWire, TestProviders.prepaidPolicies.policyFor(target, "kimi-chat"))
        val adapter = TestProviders.batch.single { it.usageFormat == route.format.id }.forProvider(target.providerId)
        val registry = BatchEndpointLookup { id, _ -> BatchEndpoint(route, null, adapter).takeIf { id == target.id } }
        val node = NodeSettings("protocol", "protocol", "test", "remote", false, "", timeout, 4)
        val funds = ProtocolFundsControl(pools, ControlClientSettings(origin, "fixture", timeout, timeout))
        return BatchProtocol(registry, clients, InFlightCalls(node), mapper, funds, DelegationSettings("fixture", 8192, 8192))
    }
}
