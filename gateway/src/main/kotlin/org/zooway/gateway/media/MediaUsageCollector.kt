package org.zooway.gateway.media

import org.zooway.common.config.HttpClientPools
import org.zooway.common.billing.MediaMeterJob
import org.zooway.common.id.UuidV7
import org.zooway.common.media.MediaApi
import org.zooway.common.media.validMediaId
import org.zooway.common.observability.AttemptRef
import org.zooway.common.observability.context.withAttempt
import org.zooway.gateway.config.GatewayAccountSettings
import org.zooway.gateway.config.GatewaySettings
import org.zooway.gateway.control.controlRequestTrace
import org.zooway.gateway.routing.GatewayModels
import java.time.Duration
import org.slf4j.LoggerFactory
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import reactor.core.publisher.Mono
import tools.jackson.databind.node.ObjectNode

@Component
internal class MediaUsageCollector(private val models: GatewayModels, private val transport: MediaTransport,
                                  pools: HttpClientPools, accountsConfig: GatewayAccountSettings, gateway: GatewaySettings) {
    private val timeout = gateway.requestTimeout

    private val log = LoggerFactory.getLogger(javaClass)
    private val asyncApis = MediaApi.entries.filter { it.async }.map { it.id }.toSet()
    private val control = pools.controlClient().baseUrl(accountsConfig.controlUrl.toString()).filter(controlRequestTrace).defaultHeaders { it.setBearerAuth(accountsConfig.serviceToken) }.build()

    @Scheduled(fixedDelayString = "\${gateway.media.poll-interval:30s}")
    fun poll(): Mono<Void> = Mono.defer {
        val endpoints = models.endpointsFor(asyncApis)
        if (endpoints.isEmpty()) return@defer Mono.empty()
        control.post().uri("/internal/accounts/media-meter/claim").bodyValue(endpoints).retrieve().bodyToFlux(MediaMeterJob::class.java)
            .timeout(Duration.ofSeconds(10)).flatMap({ job -> query(job) }, 2).then()
    }

    private fun query(job: MediaMeterJob): Mono<Void> = Mono.defer {
        require(validMediaId(job.upstreamId()))
        val api = MediaApi.taskApi(job.submission()?.api())
        transport.call(job.endpointId(), api, job.publicModel(), job.teamId(), System.currentTimeMillis() + timeout.toMillis(),
            null, job.upstreamId(), evidenceOnly = true, submission = job.submission())
            .flatMap { reply ->
                val receipt = reply.json ?: return@flatMap Mono.empty<Void>()
                val status = receipt.get("taskStatus")?.asString("")
                if (receipt.get("nativeTaskId")?.asString("") != job.upstreamId() || status == null) {
                    return@flatMap Mono.empty<Void>()
                }
                complete(job.id(), receipt)
            }
    }.onErrorResume { failure ->
            log.warn("Media polling deferred taskId={} cause={}", job.id(), failure.javaClass.simpleName)
            Mono.empty()
        }.contextWrite { it.withAttempt(AttemptRef(job.submission()?.requestId() ?: job.id(), UuidV7.create().toString())) }

    fun complete(id: String, receipt: ObjectNode): Mono<Void> = control.post().uri("/internal/accounts/media-meter/{id}/complete", id)
        .bodyValue(receipt).retrieve().toBodilessEntity().timeout(Duration.ofSeconds(10)).then()
}
