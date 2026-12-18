package org.zooway.gateway.inference

import org.zooway.common.billing.measurement.measureInference
import org.zooway.common.catalog.InferenceApi
import org.zooway.common.delegation.HttpReply
import org.zooway.common.delegation.inferenceFailure
import org.zooway.gateway.access.ManagedAccess
import org.zooway.gateway.api.paths.ModelEndpoints
import org.zooway.gateway.billing.WalletAdmission
import org.zooway.gateway.config.GatewaySettings
import org.zooway.gateway.config.MultipartUploadDirectory
import org.zooway.gateway.observability.GatewayAttempts
import org.zooway.gateway.observability.MediaDelivery
import org.zooway.gateway.routing.GatewayConcurrency
import org.zooway.gateway.routing.GatewayModels
import java.time.Duration
import java.time.Instant
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.stereotype.Component
import org.springframework.web.server.ResponseStatusException
import org.springframework.web.server.ServerWebExchange
import reactor.core.publisher.Mono
import tools.jackson.databind.ObjectMapper
import tools.jackson.databind.node.ObjectNode

@Component
internal class InferenceGateway(private val accounts: ManagedAccess, private val models: GatewayModels,
        private val concurrency: GatewayConcurrency, private val wallet: WalletAdmission, private val transport: InferenceTransport,
        private val mapper: ObjectMapper, gateway: GatewaySettings, uploads: MultipartUploadDirectory) {
    private val timeout = gateway.requestTimeout
    private val multipart = audioMultipart(uploads.path)

    fun execute(exchange: ServerWebExchange): Mono<Void> = Mono.deferContextual { context ->
        val api = ModelEndpoints.inference.getValue(exchange.request.path.pathWithinApplication().value())
        val attempts = context.get<GatewayAttempts>(GatewayAttempts::class.java)
        val deadline = attempts.startedAt.plus(timeout).toEpochMilli()
        exchange.response.headers.cacheControl = "no-store"
        val type = exchange.request.headers.contentType
        val input = when {
            MediaType.APPLICATION_JSON.isCompatibleWith(type) -> transport.json.request(exchange.request.body)
            api.acceptsFile() && MediaType.MULTIPART_FORM_DATA.isCompatibleWith(type) -> audioUpload(exchange, mapper, multipart)
            else -> Mono.error(ResponseStatusException(HttpStatus.UNSUPPORTED_MEDIA_TYPE))
        }
        input.flatMap { body -> dispatch(exchange, api, body, attempts, deadline) }.flatMap { reply ->
            reply.write(exchange.response, mapper).doOnSuccess {
                if (reply.status.is2xxSuccessful) attempts.mediaDelivery?.resultWritten = true
            }
        }.timeout(Duration.ofMillis(maxOf(1, deadline - System.currentTimeMillis())))
            .onErrorResume(Exception::class.java) { inferenceFailure(exchange.response, mapper, it) }
    }

    private fun dispatch(exchange: ServerWebExchange, api: InferenceApi, body: ObjectNode, attempts: GatewayAttempts,
                         deadline: Long): Mono<HttpReply> {
        val name = body.get("model")?.takeIf { it.isString }?.stringValue()?.takeIf { it.isNotBlank() && it.length <= 256 }
            ?: throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Expected a model name")
        return accounts.authorize(exchange.request.headers, name, api.id).flatMap { access ->
            val candidates = models.byName[name]?.let { access.candidates(it, api.id) }.orEmpty()
            if (candidates.isEmpty()) throw ResponseStatusException(HttpStatus.NOT_FOUND, "Model unavailable for this API")
            val team = access.client.teamId()
            val accepted = Instant.ofEpochMilli(attempts.startedAt.toEpochMilli())
            concurrency.withEndpoint(access.concurrency, name, candidates, deadline) { endpoint ->
                attempts.reserveOutcome()
                attempts.mediaDelivery = MediaDelivery(endpoint, name, team.toString())
                val measure = measureInference(api, body)
                wallet.media(team, name, api.id, endpoint, attempts, access.client.keyId(), measure) { grant ->
                    if (grant == null && !attempts.beginDispatch())
                        throw ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Dispatch closed")
                    transport.call(api, endpoint, team, name, accepted, deadline, body, grant, attempts.current)
                        .doOnNext { if (it.notDispatched && grant == null) attempts.confirmNotDispatched() }
                }
            }
        }.cache() // Occupancy and the original provider result outlive a client leaving mid-call.
    }
}
