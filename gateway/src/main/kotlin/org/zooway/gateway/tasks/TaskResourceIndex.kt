package org.zooway.gateway.tasks

import org.zooway.common.config.HttpClientPools
import org.zooway.common.media.MediaSubmission
import org.zooway.common.tasks.MediaTaskPage
import org.zooway.common.tasks.BatchResource
import org.zooway.gateway.config.GatewayAccountSettings
import org.zooway.gateway.control.controlRequestTrace
import java.util.concurrent.TimeoutException
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Component
import org.springframework.web.reactive.function.client.WebClient
import org.springframework.web.reactive.function.client.WebClientRequestException
import org.springframework.web.reactive.function.client.WebClientResponseException
import org.springframework.web.server.ResponseStatusException
import reactor.core.publisher.Mono

internal abstract class TaskResourceIndex {
    fun save(owner: String, kind: String, endpointId: String, publicModel: String, upstreamId: String,
             purpose: String, inputFileId: String? = null, mediaSubmission: MediaSubmission? = null): Mono<BatchResource> {
        val id = BatchResource.publicId(owner, kind, endpointId, upstreamId)
        return put(owner, BatchResource(id, kind, endpointId, publicModel, upstreamId, purpose, inputFileId,
            System.currentTimeMillis(), mediaSubmission))
    }

    protected abstract fun put(owner: String, record: BatchResource): Mono<BatchResource>
    abstract fun batchEndpoints(owner: String, model: String): Mono<Set<String>>
    abstract fun get(owner: String, kind: String, id: String, withFileTokenBound: Boolean=false): Mono<BatchResource>
    abstract fun list(owner: String, kind: String, after: String?, limit: Int, ascending: Boolean, purpose: String? = null,
                      apis: Set<String> = emptySet()): Mono<List<BatchResource>>
    abstract fun mediaPage(owner: String, apis: Set<String>, page: Int, size: Int): Mono<MediaTaskPage>
    open fun allowDelete(owner: String, record: BatchResource): Mono<Void> = Mono.empty()
    open fun observe(owner: String, record: BatchResource, terminalStatus: String): Mono<Void> = Mono.empty()
    abstract fun remove(owner: String, kind: String, id: String): Mono<Void>
}

@Component
internal class ControlTaskResourceIndex(pools: HttpClientPools, accountsConfig: GatewayAccountSettings) : TaskResourceIndex() {
    private val timeout = accountsConfig.timeout

    private val http = pools.controlClient().baseUrl(accountsConfig.controlUrl.toString()).filter(controlRequestTrace).defaultHeaders { it.setBearerAuth(accountsConfig.serviceToken) }.build()
    private val collection = "/internal/accounts/teams/{team}/batch-resources/{kind}"

    private fun <T : Any> Mono<T>.fromControl(): Mono<T> = timeout(timeout).onErrorMap { error ->
        when (error) {
            is WebClientResponseException.NotFound -> ResponseStatusException(HttpStatus.NOT_FOUND)
            is WebClientResponseException.Conflict -> ResponseStatusException(HttpStatus.BAD_GATEWAY, "Conflicting upstream batch ID")
            is WebClientResponseException, is WebClientRequestException, is TimeoutException ->
                ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Batch resource index unavailable")
            else -> error
        }
    }

    override fun put(owner: String, record: BatchResource): Mono<BatchResource> = http.put()
        .uri("$collection/{id}", owner, record.kind(), record.id()).bodyValue(record)
        .retrieve().bodyToMono(BatchResource::class.java).fromControl()

    override fun batchEndpoints(owner: String, model: String): Mono<Set<String>> = http.get()
        .uri("/internal/accounts/teams/{team}/batch-endpoints?publicModel={model}", owner, model)
        .retrieve().bodyToMono(Array<String>::class.java).map { it.toSet() }.fromControl()

    override fun get(owner: String, kind: String, id: String, withFileTokenBound: Boolean): Mono<BatchResource> = http.get()
        .uri("$collection/{id}?withFileTokenBound={bound}", owner, kind, id,withFileTokenBound).retrieve().bodyToMono(BatchResource::class.java).fromControl()

    override fun observe(owner: String, record: BatchResource, terminalStatus: String): Mono<Void> =
        http.put().uri("$collection/{id}/observed?status={status}", owner, record.kind(), record.id(), terminalStatus)
            .retrieve().toBodilessEntity().fromControl().then().onErrorResume {
                org.slf4j.LoggerFactory.getLogger(javaClass).warn("Task status will be confirmed by poll taskId={} cause={}",
                    record.id(), it.javaClass.simpleName)
                Mono.empty()
            }

    override fun mediaPage(owner: String, apis: Set<String>, page: Int, size: Int): Mono<MediaTaskPage> = http.get()
        .uri { it.path("$collection/page").queryParam("api", *apis.toTypedArray()).queryParam("page", page).queryParam("size", size).build(owner, "media") }
        .retrieve().bodyToMono(MediaTaskPage::class.java).fromControl()

    override fun list(owner: String, kind: String, after: String?, limit: Int, ascending: Boolean, purpose: String?, apis: Set<String>) = http.get()
        .uri { builder ->
            builder.path(collection).queryParam("limit", limit).queryParam("ascending", ascending)
            if (after != null) builder.queryParam("after", after)
            if (purpose != null) builder.queryParam("purpose", purpose)
            if (apis.isNotEmpty()) builder.queryParam("api", *apis.toTypedArray())
            builder.build(owner, kind)
        }.retrieve().bodyToFlux(BatchResource::class.java).collectList().fromControl()

    override fun remove(owner: String, kind: String, id: String): Mono<Void> = http.delete()
        .uri("$collection/{id}", owner, kind, id).retrieve().toBodilessEntity().fromControl().then()

    override fun allowDelete(owner: String, record: BatchResource): Mono<Void> {
        if (record.purpose() != "batch_output") return Mono.empty()
        return http.get().uri("$collection/{id}/can-delete", owner, "file", record.id()).retrieve()
            .onStatus({ it.value() == 409 }) { Mono.just(ResponseStatusException(HttpStatus.CONFLICT, "Batch usage collection pending")) }
            .toBodilessEntity().fromControl().then()
    }
}
