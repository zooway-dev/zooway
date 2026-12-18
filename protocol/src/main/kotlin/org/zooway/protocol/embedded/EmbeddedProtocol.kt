package org.zooway.protocol.embedded

import org.zooway.common.catalog.ChatApi
import org.zooway.common.delegation.ChatDelegation
import org.zooway.common.lifecycle.InFlightCalls
import org.zooway.protocol.batch.BatchProtocol
import org.zooway.protocol.billing.ProtocolFundsControl
import org.zooway.protocol.catalog.ChatCredentials
import org.zooway.protocol.catalog.ProviderProperties
import org.zooway.protocol.config.ProtocolBodySettings
import org.zooway.protocol.http.ProtocolHttpHandler
import org.zooway.protocol.inference.InferenceProtocol
import org.zooway.protocol.llm.ChatAttemptExecutor
import org.zooway.protocol.media.MediaProtocol
import org.zooway.protocol.realtime.RealtimeProtocol
import org.zooway.protocol.registry.EndpointRegistry
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.ComponentScan
import org.springframework.context.annotation.Import
import org.springframework.context.annotation.PropertySource
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.codec.DecoderHttpMessageReader
import org.springframework.http.codec.json.JacksonJsonDecoder
import org.springframework.http.server.reactive.HttpHandler
import org.springframework.http.server.reactive.ServerHttpResponse
import org.springframework.web.reactive.function.server.ServerRequest
import org.springframework.web.server.ResponseStatusException
import org.springframework.web.server.ServerWebExchange
import reactor.core.publisher.Mono
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.ObjectNode

/** Imports the execution beans without registering the standalone HTTP endpoints on the Gateway server. */
@ComponentScan(basePackages = ["org.zooway.protocol.provider", "org.zooway.protocol.diagnostics",
    "org.zooway.protocol.transport"], basePackageClasses = [ChatAttemptExecutor::class])
@EnableConfigurationProperties(ProviderProperties::class, ProtocolBodySettings::class)
@Import(EndpointRegistry::class, ChatCredentials::class, BatchProtocol::class, MediaProtocol::class,
    RealtimeProtocol::class, InferenceProtocol::class, ProtocolFundsControl::class)
@PropertySource("classpath:protocol-defaults.properties")
class EmbeddedProtocol internal constructor(
    private val attempts: ChatAttemptExecutor,
    private val shutdown: InFlightCalls,
    mapper: JsonMapper,
    bodySettings: ProtocolBodySettings
) : ChatDelegation {

    private val lifecycle = ProtocolHttpHandler(shutdown)
    private val maxBytes = Math.toIntExact(bodySettings.maxDelegationRequestSize.toBytes()).also { require(it > 0) }
    private val readers = listOf(DecoderHttpMessageReader(JacksonJsonDecoder(mapper, MediaType.APPLICATION_JSON).apply {
        maxInMemorySize = maxBytes
    }))

    override fun acceptGatewayRequest(response: ServerHttpResponse, source: Mono<Void>): Mono<Void> =
        shutdown.trackRequest(response, source, checkAdmission = true)

    override fun execute(api: ChatApi, exchange: ServerWebExchange): Mono<Void> {
        // Read the final filtered request, just as the standalone controller would on the internal HTTP connection.
        val body = Mono.defer {
            if (exchange.request.headers.contentLength > maxBytes) Mono.error(ResponseStatusException(HttpStatus.CONTENT_TOO_LARGE))
            else ServerRequest.create(exchange, readers).bodyToMono(ObjectNode::class.java)
                .switchIfEmpty(Mono.error { ResponseStatusException(HttpStatus.BAD_REQUEST) })
        }
        // The public HTTP request already passed admission before Gateway subscribed to its body or filters.
        val handler = lifecycle.decorate(HttpHandler { _, _ -> attempts.execute(api, exchange, body) }, checkAdmission = false)
        return handler.handle(exchange.request, exchange.response)
    }
}
