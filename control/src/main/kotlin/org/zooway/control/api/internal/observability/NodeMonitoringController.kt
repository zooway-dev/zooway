package org.zooway.control.api.internal.observability

import org.zooway.common.config.NodeSettings
import org.zooway.common.metrics.NodeSampling
import org.zooway.common.observability.RuntimeNodeSample
import org.zooway.control.accounts.CatalogTokens
import org.zooway.control.http.badInput
import org.zooway.control.observability.nodes.RuntimeNodesService
import org.zooway.control.observability.traffic.CustomerRateHistoryQuery
import jakarta.servlet.http.HttpServletRequest
import java.security.MessageDigest
import org.springframework.http.HttpStatus
import org.springframework.web.bind.annotation.*
import org.springframework.web.server.ResponseStatusException
import tools.jackson.databind.ObjectMapper
import tools.jackson.databind.DeserializationFeature

@RestController
internal class NodeMonitoringController(
    private val tokens: CatalogTokens,
    private val nodes: RuntimeNodesService,
    private val customerRates: CustomerRateHistoryQuery,
    private val mapper: ObjectMapper,
    node: NodeSettings,
) {
    private val sampleReader = mapper.readerForListOf(RuntimeNodeSample::class.java)
        .with(DeserializationFeature.ACCEPT_SINGLE_VALUE_AS_ARRAY)
    private val metricsToken = node.metricsToken.takeIf(String::isNotEmpty)?.also {
        require(it.length in 32..512) { "Invalid metrics credential" }
    }?.let { "Bearer $it".toByteArray() }

    @PutMapping("/internal/observability/nodes")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun report(request: HttpServletRequest) {
        tokens.service(request)
        val limit = RuntimeNodeSample.MAX_BATCH_SIZE * (RuntimeNodeSample.MAX_SAMPLE_BYTES + 1024)
        val bytes = request.inputStream.readNBytes(limit + 1)
        if (bytes.size > limit) throw ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE)
        val samples: List<RuntimeNodeSample?>? = try { sampleReader.readValue(bytes) }
            catch (_: tools.jackson.core.JacksonException) { badInput("Invalid node samples") }
        nodes.storeBatch(samples ?: badInput("Missing node samples"))
    }

    @GetMapping("/internal/metrics", produces = ["text/plain;version=0.0.4;charset=utf-8"])
    fun scrape(request: HttpServletRequest): String {
        authorizeMetrics(request)
        return NodeSampling.prometheus()
    }

    @GetMapping("/internal/metrics/customer-rates", produces = ["text/plain;version=0.0.4;charset=utf-8"])
    fun customerRates(request: HttpServletRequest): String {
        authorizeMetrics(request)
        return customerRates.prometheus()
    }

    private fun authorizeMetrics(request: HttpServletRequest) {
        val expected = metricsToken ?: throw ResponseStatusException(HttpStatus.NOT_FOUND)
        val provided = request.getHeaders("Authorization").asSequence().singleOrNull()?.toByteArray()
        if (provided == null || !MessageDigest.isEqual(provided,expected)) throw ResponseStatusException(HttpStatus.UNAUTHORIZED)
    }
}
