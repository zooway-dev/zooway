package org.zooway.protocol.billing

import org.zooway.common.config.HttpClientPools
import org.zooway.common.billing.RealtimeFunding
import org.zooway.common.config.ControlClientSettings
import org.zooway.common.observability.AttemptRef
import java.nio.file.Path
import java.util.concurrent.TimeoutException
import org.slf4j.LoggerFactory
import org.springframework.core.io.FileSystemResource
import org.springframework.http.MediaType
import org.springframework.stereotype.Component
import reactor.core.publisher.Mono

@Component
internal class ProtocolFundsControl(
    pools: HttpClientPools, controlConfig: ControlClientSettings
) {

    private val http = pools.controlClient().baseUrl(controlConfig.baseUrl.toString())
        .defaultHeaders { it.setBearerAuth(controlConfig.catalogToken) }.build()
    private val fundingTimeout = controlConfig.realtimeFundingTimeout
    private val log = LoggerFactory.getLogger(javaClass)

    fun manifest(endpoint: String, file: String, provider: String, model: String, digest: String, path: Path, attempt: AttemptRef?): Mono<Void> =
        http.put().uri { it.path("/internal/batch-manifests/{endpoint}/{file}").queryParam("provider","{provider}").queryParam("model","{model}")
            .queryParam("digest", digest).build(endpoint,file,provider,model) }
            .headers { h -> attempt?.let { h.set("X-Request-Id",it.requestId()); h.set("X-Attempt-Id",it.attemptId()) } }
            .contentType(MediaType.APPLICATION_OCTET_STREAM).bodyValue(FileSystemResource(path))
            .retrieve().toBodilessEntity().then()

    fun arm(session: RealtimeFunding, first: Int, last: Int) = turn(session, "arm/$first/$last")

    fun unused(session: RealtimeFunding, round: Int) = turn(session, "unused/$round")

    private fun turn(session: RealtimeFunding, operation: String): Mono<Void> = http.post().uri("/internal/billing/realtime/$operation")
        .header("X-Request-Id",session.requestId()).header("X-Attempt-Id",session.attemptId())
        .bodyValue(session).retrieve().toBodilessEntity().then().timeout(fundingTimeout)
        .doOnError(TimeoutException::class.java) {
            log.warn("Realtime funding timed out operation={} requestId={} attemptId={}", operation, session.requestId(), session.attemptId())
        }
}
