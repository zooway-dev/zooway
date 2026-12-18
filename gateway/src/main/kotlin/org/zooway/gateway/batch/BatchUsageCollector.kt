package org.zooway.gateway.batch

import org.zooway.common.config.HttpClientPools
import org.zooway.common.billing.BatchMeterJob
import org.zooway.common.id.UuidV7
import org.zooway.common.observability.AttemptRef
import org.zooway.common.observability.context.withAttempt
import org.zooway.common.tasks.validBatchPathId
import org.zooway.gateway.config.GatewayAccountSettings
import org.zooway.gateway.config.GatewaySettings
import org.zooway.gateway.control.controlRequestTrace
import org.zooway.gateway.routing.GatewayModels
import java.time.Duration
import org.slf4j.LoggerFactory
import org.springframework.http.HttpMethod
import org.springframework.scheduling.annotation.EnableScheduling
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import reactor.core.publisher.Flux
import reactor.core.publisher.Mono
import tools.jackson.databind.JsonNode

@Component
@EnableScheduling
internal class BatchUsageCollector(
    private val models: GatewayModels, private val transport: BatchTransport,
    pools: HttpClientPools, accountsConfig: GatewayAccountSettings, gateway: GatewaySettings
) {
    private val operationTimeout = gateway.requestTimeout

    private val log = LoggerFactory.getLogger(javaClass)
    private val control = pools.controlClient().baseUrl(accountsConfig.controlUrl.toString()).filter(controlRequestTrace).defaultHeaders { it.setBearerAuth(accountsConfig.serviceToken) }.build()

    @Scheduled(fixedDelayString = "\${gateway.batch.poll-interval:30s}")
    fun poll(): Mono<Void> = Mono.defer {
        val endpoints = models.endpointsFor(setOf("openai-batch"))
        if (endpoints.isEmpty()) return@defer Mono.empty()
        control.post().uri("/internal/batch-meter/claim").bodyValue(endpoints).retrieve()
            .bodyToFlux(BatchMeterJob::class.java).timeout(Duration.ofSeconds(10))
            .flatMap({ job -> process(job) }, 2).then()
    }

    private fun process(job: BatchMeterJob): Mono<Void> = Mono.defer {
        val nativeId = job.upstreamId()
        require(validBatchPathId(nativeId))
        transport.metadata(job.endpointId(), HttpMethod.GET, "/batches/$nativeId", job.publicModel(), deadline()).flatMap { meta ->
            val row = meta.json
            check(row.path("id").asString("") == nativeId && row.path("input_file_id").asString("") == job.inputUpstreamId())
            val status = row.path("status").asString("")
            if (status !in setOf("completed", "failed", "cancelled", "expired")) return@flatMap notify(job, "later", mapOf("status" to status))
            val files = listOfNotNull(fileId(row, "output_file_id"), fileId(row, "error_file_id")).distinct()
            val counts = row.path("request_counts")
            val totals = mapOf("status" to status, "completed" to counts.get("completed"),
                "failed" to counts.get("failed"), "total" to counts.get("total"))
            notify(job, "observed", mapOf("status" to status)).thenMany(Flux.fromIterable(files))
                .concatMap { collectFile(job, it) }.then(notify(job, "finish", totals))
        }
    }.onErrorResume { error ->
            log.warn("batch_collection_deferred jobId={} cause={}", job.id(), error.javaClass.simpleName)
            notify(job, "later")
        }.contextWrite { it.withAttempt(AttemptRef(job.requestId() ?: job.id(), UuidV7.create().toString())) }

    private fun fileId(row: JsonNode, key: String): String? {
        val field = row.get(key)?.takeUnless { it.isNull } ?: return null
        return field.takeIf { it.isString }?.stringValue()?.takeIf(::validBatchPathId)
            ?: error("Invalid result file ID")
    }

    private fun collectFile(job: BatchMeterJob, file: String): Mono<Boolean> = transport.exchange(
        job.endpointId(), HttpMethod.GET, "/files/$file/usage", job.publicModel(), deadline()
    ) { response ->
        check(response.statusCode().is2xxSuccessful)
        val provider = response.headers().asHttpHeaders().getFirst("X-Gateway-Batch-Provider")
        check(!provider.isNullOrBlank())
        response.bodyToFlux(JsonNode::class.java).buffer(32).concatMap { items ->
            notify(job, "items", mapOf("items" to items, "providerId" to provider))
        }.then(Mono.just(true))
    }

    private fun notify(job: BatchMeterJob, operation: String, body: Any? = null): Mono<Void> {
        val post = control.post().uri("/internal/batch-meter/{id}/{operation}", job.id(), operation)
        val request = if (body == null) post else post.bodyValue(body)
        return request.retrieve().toBodilessEntity().timeout(Duration.ofSeconds(30)).then()
    }

    private fun deadline() = System.currentTimeMillis() + operationTimeout.toMillis()
}
