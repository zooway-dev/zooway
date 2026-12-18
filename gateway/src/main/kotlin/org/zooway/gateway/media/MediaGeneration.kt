package org.zooway.gateway.media

import org.zooway.common.delegation.MEDIA_BATCH_RECEIPT
import org.zooway.common.media.MediaPrepaidLimits
import org.zooway.common.delegation.MediaReply
import org.zooway.common.delegation.mediaFailure
import org.zooway.common.media.MediaApi
import org.zooway.common.tasks.TaskSubmission
import org.zooway.gateway.access.ManagedAccess
import org.zooway.gateway.billing.WalletAdmission
import org.zooway.gateway.config.GatewaySettings
import org.zooway.gateway.customerconcurrency.CustomerConcurrencyAccess
import org.zooway.gateway.observability.GatewayAttempts
import org.zooway.gateway.observability.MediaDelivery
import org.zooway.gateway.routing.GatewayConcurrency
import org.zooway.gateway.routing.GatewayModels
import org.zooway.gateway.tasks.TaskSubmissions
import org.zooway.gateway.tasks.TaskAdmissionDenied
import java.time.Duration
import java.time.Instant
import java.util.UUID
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.stereotype.Component
import org.springframework.web.server.ResponseStatusException
import org.springframework.web.server.ServerWebExchange
import reactor.core.publisher.Flux
import reactor.core.publisher.Mono
import tools.jackson.databind.ObjectMapper
import tools.jackson.databind.node.ObjectNode

internal data class MediaRoute(val endpoints: List<String>, val customer: CustomerConcurrencyAccess)

@Component
internal class MediaGeneration(private val accounts: ManagedAccess, private val models: GatewayModels,
                              private val wallet: WalletAdmission, private val tasks: TaskSubmissions,
                              private val sender: MediaTaskSender, private val transport: MediaTransport,
                              private val concurrency: GatewayConcurrency, private val mapper: ObjectMapper, gateway: GatewaySettings) {
    private val timeout = gateway.requestTimeout

    fun create(api: MediaApi, exchange: ServerWebExchange): Mono<Void> {
        exchange.response.headers.cacheControl = "no-store"
        val owner = accounts.owner()
        return owner.flatMap { team ->
            if (!MediaType.APPLICATION_JSON.isCompatibleWith(exchange.request.headers.contentType)) throw ResponseStatusException(HttpStatus.UNSUPPORTED_MEDIA_TYPE)
            transport.json.request(exchange.request.body).flatMap { request ->
                val model = request.get("model")?.takeIf { it.isString }?.stringValue()?.takeIf { it.isNotBlank() && it.length <= 256 }
                    ?: throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Expected a media model")
                route(exchange.request.headers, model, api)
                    .flatMap { route -> deliver(exchange, team, route, model, api, request) }
            }
        }.timeout(timeout).onErrorResume(Exception::class.java) { mediaFailure(exchange.response, mapper, api, it) }
    }

    private fun deliver(exchange: ServerWebExchange, team: String, route: MediaRoute, model: String, api: MediaApi,
                        request: ObjectNode): Mono<Void> = Mono.deferContextual { context ->
        val attempts = context.get<GatewayAttempts>(GatewayAttempts::class.java)
        val deadline = attempts.startedAt.toEpochMilli() + timeout.toMillis()
        val option = exchange.request.headers.getFirst(MediaApi.ASYNC_HEADER)
        generate(team, route, model, api, request, deadline, option).flatMap { reply ->
            val write = reply.write(exchange.response, mapper)
            val delivery = attempts.mediaDelivery
            if (delivery != null && reply.status.is2xxSuccessful && reply.json != null)
                write.doOnSuccess { delivery.resultWritten = true } else write
        }
    }

    fun route(headers: HttpHeaders, name: String, api: MediaApi): Mono<MediaRoute> {
        val missing = Mono.error<MediaRoute> { ResponseStatusException(HttpStatus.NOT_FOUND, "Model is unavailable for this media API") }
        val model = models.byName[name] ?: return missing
        val route = accounts.authorize(headers, name, api.id).map { MediaRoute(it.candidates(model, api.id), it.concurrency) }
        return route.filter { it.endpoints.isNotEmpty() }.switchIfEmpty(missing)
    }

    // Queued media items already have a team, an originating Key ID and a bound endpoint.
    fun generate(owner: String, endpoint: String, model: String, api: MediaApi, body: ObjectNode,
                 deadline: Long, keyId: UUID?): Mono<MediaReply> {
        if (api.async) return generate(owner, MediaRoute(listOf(endpoint), CustomerConcurrencyAccess(keyId, null)), model, api, body, deadline)
        return accounts.batchConcurrency(UUID.fromString(owner), keyId)
            .flatMap { generate(owner, MediaRoute(listOf(endpoint), it), model, api, body, deadline, batchItem = true) }
    }

    fun generate(owner: String, route: MediaRoute, model: String, api: MediaApi, body: ObjectNode,
                 deadline: Long, asyncOption: String? = null, batchItem: Boolean = false): Mono<MediaReply> {
        val work = if (api.async) createTask(owner, route, model, api, body, deadline)
        else concurrency.withEndpoint(route.customer, model, route.endpoints, deadline) { endpoint ->
            synchronous(owner, endpoint, model, api, body, deadline, asyncOption, route.customer.keyId, batchItem)
        }
        return work.timeout(Duration.ofMillis(maxOf(1, deadline - System.currentTimeMillis())))
            .cache() // Finish the original work and release its occupancy even when the HTTP client leaves.
    }

    private fun createTask(owner: String, route: MediaRoute, model: String, api: MediaApi, body: ObjectNode,
                           deadline: Long): Mono<MediaReply> = Mono.defer {
        var denied: TaskAdmissionDenied? = null
        Flux.fromIterable(route.endpoints).concatMap({ endpoint ->
            tasks.submit(owner, endpoint, model, api.id, null, body, route.customer.keyId) { task, limits ->
                sender.send(task, api, body, deadline, limits)
            }.onErrorResume(TaskAdmissionDenied::class.java) { failure ->
                if (failure.scope == TaskSubmission.Denial.CUSTOMER_REQUEST) return@onErrorResume Mono.error(failure)
                if (denied == null || failure.scope == TaskSubmission.Denial.PROVIDER) denied = failure
                Mono.empty()
            }
        }, 1).next().switchIfEmpty(Mono.defer { Mono.error(checkNotNull(denied)) })
    }

    private fun synchronous(owner: String, endpoint: String, model: String, api: MediaApi, body: ObjectNode,
                            deadline: Long, asyncOption: String?, keyId: UUID?, batchItem: Boolean): Mono<MediaReply> = Mono.deferContextual { context ->
        val attempts = context.get<GatewayAttempts>(GatewayAttempts::class.java)
        attempts.reserveOutcome()
        attempts.mediaDelivery = MediaDelivery(endpoint, model, owner)
        val start = Instant.ofEpochMilli(attempts.startedAt.toEpochMilli())
        fun dispatch(limits: MediaPrepaidLimits?): Mono<MediaReply> {
            if (limits == null && !attempts.beginDispatch())
                return Mono.error(ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Media dispatch already closed"))
            return transport.call(endpoint, api, model, owner, deadline, body, null,
                gatewayStartedAt = start, asyncOption = asyncOption, prepaidLimits = limits)
                .contextWrite { if (batchItem) it.put(MEDIA_BATCH_RECEIPT,true) else it }
                .doOnNext { if (limits == null && it.notDispatched) attempts.confirmNotDispatched() }
        }
        wallet.media(UUID.fromString(owner), model, api.id, endpoint, attempts, keyId, batchItem = batchItem, dispatch = ::dispatch)
    }
}
