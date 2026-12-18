package org.zooway.common.metrics

import org.zooway.common.config.NodeSettings
import org.zooway.common.observability.RuntimeEvent
import io.micrometer.core.instrument.Timer
import io.micrometer.prometheusmetrics.PrometheusConfig
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry
import java.security.MessageDigest
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit.MILLISECONDS
import java.util.concurrent.atomic.LongAdder
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.server.reactive.ServerHttpResponse
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.server.ResponseStatusException
import reactor.core.Disposables
import reactor.core.publisher.Mono

/** One registry per JVM. Embedded Protocol contributes to the same scrape as Gateway. */
object NodeMetrics {
    private val registry = PrometheusMeterRegistry(PrometheusConfig.DEFAULT)
    private val buckets = longArrayOf(10, 25, 50, 100, 250, 500, 1000, 2500, 5000, 15000, 30000, 60000, 180000, 305000)
        .map(Duration::ofMillis).toTypedArray()
    private val byStatus = ConcurrentHashMap<Int, Timer>()
    private val gatewayRequests = LongAdder()
    private val protocolRequests = LongAdder()
    private val streams = LongAdder()
    private val sockets = LongAdder()

    fun protocolEntered() = protocolRequests.increment()
    fun protocolLeft() = protocolRequests.decrement()
    internal fun inFlight(role: String): Long = if (role == "gateway") gatewayRequests.sum() else protocolRequests.sum()
    fun sseStreams() = streams.sum()
    internal fun webSockets() = sockets.sum()
    fun socketOpened() = sockets.increment()
    fun socketClosed() = sockets.decrement()

    fun countSse(response: ServerHttpResponse, handling: Mono<Void>): Mono<Void> {
        val lifetime = Disposables.swap()
        response.beforeCommit {
            Mono.fromRunnable {
                val type = response.headers.getFirst(HttpHeaders.CONTENT_TYPE)?.substringBefore(';')?.trim()
                if (type.equals(MediaType.TEXT_EVENT_STREAM_VALUE, true)) {
                    streams.increment()
                    // If cancellation already disposed the lifetime, Reactor runs the decrement immediately.
                    lifetime.update { streams.decrement() }
                }
            }
        }
        return handling.doFinally { lifetime.dispose() }
    }
    private val ttft = Timer.builder("zooway.model.ttft").serviceLevelObjectives(*buckets).register(registry)
    fun firstOutput(latencyMs: Long) = ttft.record(latencyMs, MILLISECONDS)
    private val measuredInput = registry.counter("zooway.usage.tokens", "kind", "input")
    private val measuredOutput = registry.counter("zooway.usage.tokens", "kind", "output")
    private val unknownUsage = registry.counter("zooway.usage.unknown.attempts")
    fun measuredChat(input: Long?, output: Long?) {
        if (input==null || output==null) unknownUsage.increment()
        else {
            measuredInput.increment(input.toDouble())
            measuredOutput.increment(output.toDouble())
        }
    }
    private val usageQueueDrops = registry.counter("zooway.usage.dropped", "reason", "queue")
    private val usageDiskDrops = registry.counter("zooway.usage.dropped", "reason", "disk")
    fun usageLost(reason: String) = (if (reason == "queue") usageQueueDrops else usageDiskDrops).increment()
    private val observationDrops by lazy {
        listOf("trace", "inference", "usage").associateWith { stream ->
            listOf("queue", "send", "unavailable").associateWith { reason ->
                registry.counter("zooway.mq.observation.dropped", "stream", stream, "reason", reason)
            }
        }
    }
    fun observationLost(stream: String, reason: String) = observationDrops.getValue(stream).getValue(reason).increment()
    internal fun billingMqRejections(reason: String) = registry.counter("zooway.mq.admission.rejected", "reason", reason)
    private val usageEvicted = registry.counter("zooway.usage.evicted.bytes")
    fun usageEvicted(bytes: Long) = usageEvicted.increment(bytes.toDouble())
    private val providerStreams = LongAdder()
    fun providerStreamOpened() = providerStreams.increment()
    fun providerStreamClosed() = providerStreams.decrement()
    fun protocolBusiness(): Map<String,Long> = mapOf(
        "active_sse" to providerStreams.sum(),
        "ttft_observations_total" to ttft.count(),
        "ttft_sum_milliseconds_total" to ttft.totalTime(MILLISECONDS).toLong(),
    )

    fun observe(event: RuntimeEvent) {
        when (event["event"]) {
            "gateway_request_started" -> if (event["api"] != "unmatched") gatewayRequests.increment()
            "gateway_request_finished" -> {
                if (event["api"] == "unmatched") return
                gatewayRequests.decrement()
                val status = (event["httpStatus"] as? Int)?.takeIf { it in 100..599 } ?: 0
                val duration = event["durationMs"] as? Long ?: return
                byStatus.computeIfAbsent(status) {
                    Timer.builder("zooway.request.duration").tag("status", it.toString())
                        .serviceLevelObjectives(*buckets).register(registry)
                }.record(duration, MILLISECONDS)
            }
        }
    }

    internal fun scrape(): String = registry.scrape() + NodeSampling.prometheus()
}

@RestController
class NodeMetricsController(nodeSettings: NodeSettings, private val slot: org.zooway.common.slots.SlotAdmission? = null) {

    private val expected = nodeSettings.metricsToken.takeIf(String::isNotEmpty)?.also { require(it.length in 32..512) { "Invalid metrics credential" } }
        ?.let { "Bearer $it".toByteArray(Charsets.UTF_8) }

    @GetMapping("/internal/metrics", produces = ["text/plain;version=0.0.4;charset=utf-8"])
    fun scrape(@RequestHeader headers: HttpHeaders): String {
        val credential = expected ?: throw ResponseStatusException(HttpStatus.NOT_FOUND)
        val authorization = headers[HttpHeaders.AUTHORIZATION]?.singleOrNull()
        if (authorization == null || !MessageDigest.isEqual(credential, authorization.toByteArray(Charsets.UTF_8))) {
            throw ResponseStatusException(HttpStatus.UNAUTHORIZED)
        }
        val text = NodeMetrics.scrape()
        val g = slot?.writer ?: return text
        return text + "# TYPE zooway_slot_writer_epoch gauge\nzooway_slot_writer_epoch{scope=\"${g.pool.scope}\",role=\"${g.pool.role}\",slot=\"${g.slot}\"} ${g.epoch}\n"
    }
}
