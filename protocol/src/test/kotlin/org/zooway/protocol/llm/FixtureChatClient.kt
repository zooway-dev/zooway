package org.zooway.protocol.llm

import org.zooway.protocol.llm.transport.ChatClient
import org.zooway.protocol.llm.transport.ChatExecution
import org.zooway.protocol.llm.transport.ChatWire
import org.zooway.protocol.llm.transport.NativeChatClient
import org.zooway.protocol.llm.transport.NativeChatExchange
import org.zooway.protocol.llm.transport.NativeChatTransport
import org.zooway.protocol.llm.usage.ChatUsageFormat
import org.slf4j.LoggerFactory
import org.springframework.boot.webclient.WebClientCustomizer
import org.springframework.context.annotation.Primary
import org.springframework.http.MediaType
import org.springframework.http.server.reactive.ServerHttpResponse
import org.springframework.stereotype.Component
import org.springframework.web.reactive.function.client.ClientRequest
import org.springframework.web.reactive.function.client.WebClient
import reactor.core.publisher.Mono
import tools.jackson.databind.ObjectMapper
import tools.jackson.databind.node.ObjectNode

@Component
class FixtureWebClientDefaults : WebClientCustomizer {
    override fun customize(builder: WebClient.Builder) {
        builder.defaultHeader("User-Agent", "process-wide-client")
            .defaultHeader("X-Smoke-WebClient-Default", "process-wide-header")
            .defaultCookie("process-session", "process-wide-cookie")
            .filter { request, next ->
                next.exchange(ClientRequest.from(request).header("baggage", "tenant=process").build())
            }
    }
}

/** Keep the real OpenAI route and usage format selection. Only replace the fixture provider's HTTP exchange. */
@Component
@Primary
internal class FixtureExchange(private val real: NativeChatTransport, private val fixture: FixtureChatClient) : NativeChatExchange {
    override fun execute(adapter: NativeChatClient, request: ObjectNode, downstream: ServerHttpResponse,
                         execution: ChatExecution, wire: ChatWire): Mono<Void> =
        if (execution.endpoint.providerId == "fixture-operator") fixture.execute(request, downstream, execution)
        else real.execute(adapter, request, downstream, execution, wire)
}

@Component
class FixtureChatClient(private val mapper: ObjectMapper) : ChatClient, ChatUsageFormat {
    override val protocol = "fixture-chat"
    override val id = "fixture"

    override fun execute(
        request: ObjectNode, downstream: ServerHttpResponse, execution: ChatExecution,
    ): Mono<Void> {
        if (request.path("fixture_internal_error").asBoolean(false)) error("private fixture diagnostic")
        if (request.path("fixture_stall").asBoolean(false)) {
            return Mono.never<Void>().doOnCancel { LoggerFactory.getLogger(javaClass).info("fixture_stall_cancelled") }
        }
        val endpoint = execution.endpoint
        val providerResponseId = "${endpoint.id}-completion"
        val raw = mapper.createObjectNode().put("generated_units", 7)
        val reply = mapper.createObjectNode().put("id", providerResponseId)
            .put("model", execution.publicModel ?: endpoint.model).set("usage", raw)
        val record = execution.usageLog(request.path("stream").asBoolean(false))
        downstream.headers.contentType = MediaType.APPLICATION_JSON
        val content = Mono.fromSupplier { downstream.bufferFactory().wrap(mapper.writeValueAsBytes(reply)) }
        return downstream.writeWith(content)
            .doOnSuccess {
                record.observe(providerResponseId, raw, reportedModel = endpoint.model)
                record.writeFinalUsage("complete")
            }
    }

    override fun reconcile(usage: ObjectNode?): ObjectNode = mapper.createObjectNode().apply {
        val generated = usage?.get("generated_units")?.longValue()
        put("status", if (generated == null) "unknown" else "incomplete")
        put("outputTokens", generated)
        putNull("inputTokens")
        putNull("cacheHitTokens")
        putNull("cacheMissTokens")
        putNull("totalTokens")
        putArray("issues")
        putArray("derived")
    }
}
