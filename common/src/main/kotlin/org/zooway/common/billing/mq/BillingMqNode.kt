package org.zooway.common.billing.mq

import org.zooway.common.config.LogReportingSettings
import org.zooway.common.metrics.NodeMetrics
import jakarta.annotation.PreDestroy
import java.io.IOException
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import tools.jackson.databind.ObjectWriter
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.core.env.Environment
import org.springframework.http.HttpStatus
import org.springframework.web.server.ResponseStatusException

/** Route by the emitting stream. The same event kind can carry financial or usage-only evidence. */
fun Logger.writeObservation(stream: String, event: Map<String, Any?>, writer: ObjectWriter) {
    val mq = BillingMqNode.active
    if (mq == null) info("{}", writer.writeValueAsString(event)) else mq.observations.offer(stream, event, writer)
}

class BillingMqUnavailable : ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Billing evidence unavailable")

/** One reactive JVM owns one direct producer. The embedded Protocol uses the Gateway's node. */
@ConditionalOnProperty(name=["zooway.storage-mode"], havingValue="mq")
class BillingMqNode(private val settings: LogReportingSettings, env: Environment, private val mapper: tools.jackson.databind.ObjectMapper) {
    private val provider = BillingMqProvider.load(env.getProperty("ZOOWAY_BILLING_MQ_PROVIDER", "kafka"))
    private val options = BillingMqOptions.from(env)
    val producer = provider.producer(options)
    private val health = BillingMqHealth(provider, options)
    val observations = ObservationPublisher(env, options.observations(env))
    private val timeout = Duration.ofMillis(options.timeout.toLong())
    private val endpoint = settings.endpoint.resolve("/internal/billing/mq/event")
    private val http = HttpClient.newBuilder().connectTimeout(timeout).build()
    private val fallback = Executors.newThreadPerTaskExecutor(Thread.ofVirtual().name("billing-mq-fallback-", 0).factory())
    private val pending = AtomicInteger()
    private val inflightLimit = NodeMetrics.billingMqRejections("inflight_limit")
    private val channelUnhealthy = NodeMetrics.billingMqRejections("channel_unhealthy")
    private val drained = CompletableFuture<Void>()
    @Volatile private var closing = false
    private val log = LoggerFactory.getLogger(javaClass)

    private val statusRequest = HttpRequest.newBuilder(settings.endpoint.resolve("/internal/billing/mq/status"))
        .header("Authorization", "Bearer ${settings.token}").timeout(timeout).GET().build()
    private val outboxUntil = java.util.concurrent.atomic.AtomicReference<Deadline?>(null)
    private class Deadline(val nanos: Long)
    private val probe = Executors.newSingleThreadScheduledExecutor(Thread.ofVirtual().name("billing-mq-outbox-health").factory())

    init {
        active = this
        probe.scheduleWithFixedDelay(::probeOutbox,0,options.healthInterval.toMillis(),TimeUnit.MILLISECONDS)
    }

    private fun probeOutbox() {
        val before = outboxUntil.get()
        val ok = try {
            val result = http.send(statusRequest,HttpResponse.BodyHandlers.ofByteArray())
            result.statusCode()==200 && mapper.readTree(result.body()).path("acceptingOutbox").asBoolean(false)
        } catch (_: InterruptedException) { Thread.currentThread().interrupt(); return }
          catch (_: Exception) { false }
        val expires = if (ok) System.nanoTime()+options.healthInterval.multipliedBy(2).plus(timeout).toNanos() else 0L
        outboxUntil.compareAndSet(before,Deadline(expires))
    }

    private fun outboxReady() = outboxUntil.get()?.let { it.nanos != 0L && System.nanoTime()-it.nanos < 0 } == true

    private fun rejection() = when {
        closing || (!health.ready() && !outboxReady()) -> channelUnhealthy
        pending.get() >= options.limit -> inflightLimit
        else -> null
    }

    fun ready() = rejection() == null

    fun admit(): Boolean {
        val refused = rejection() ?: return true
        refused.increment()
        return false
    }

    fun requireReady() { if (!admit()) throw BillingMqUnavailable() }

    fun write(message: BillingMqMessage) {
        // Already-dispatched expenses retain a path to durable storage when the sender queue is full.
        if (pending.incrementAndGet() > options.limit || closing || !health.ready()) {
            persistLater(message)
            return
        }
        try {
            producer.publish(message).whenComplete { _, failure ->
                if (failure == null) {
                    health.acknowledged()
                    finished()
                } else {
                    sendFailed(message, failure)
                }
            }
        } catch (failure: Exception) {
            sendFailed(message, failure)
        }
    }

    private fun finished() {
        if (pending.decrementAndGet() == 0 && closing) drained.complete(null)
    }

    private fun sendFailed(message: BillingMqMessage, failure: Throwable) {
        val newlyDown = health.sendFailed()
        persistLater(message, failure.takeIf { newlyDown })
    }

    private fun persistLater(message: BillingMqMessage, failure: Throwable? = null) {
        try {
            fallback.execute {
                try {
                    if (failure != null) log.warn("billing_mq_send_failed eventId={} cause={}", message.eventId, failure.javaClass.simpleName)
                    persist(message)
                } catch (_: InterruptedException) { reconcile(message); Thread.currentThread().interrupt() }
                finally { finished() }
            }
        } catch (_: java.util.concurrent.RejectedExecutionException) {
            // Only possible after forced shutdown. Logging still runs off the broker callback.
            Thread.startVirtualThread { try { reconcile(message) } finally { finished() } }
        }
    }

    private fun persist(message: BillingMqMessage) {
        val request = HttpRequest.newBuilder(endpoint)
            .header("Authorization", "Bearer ${settings.token}").header("Content-Type", "application/json")
            .timeout(timeout).POST(HttpRequest.BodyPublishers.ofByteArray(message.payload)).build()
        var delay = 100L
        while (true) {
            val status = try { http.send(request, HttpResponse.BodyHandlers.discarding()).statusCode() } catch (_: IOException) { 0 }
            if (status in 200..299 || status == 409) return
            outboxUntil.set(Deadline(0L))
            if (delay == 100L) log.warn("billing_mq_fallback_pending requestId={} eventId={} status={}", message.requestId, message.eventId, status)
            Thread.sleep(delay)
            delay = minOf(delay * 2, 3000L)
        }
    }

    private fun reconcile(message: BillingMqMessage) =
        log.error("billing_mq_reconcile requestId={} attemptId={} eventId={}", message.requestId, message.attemptId, message.eventId)

    @PreDestroy fun close() {
        closing = true
        val deadline = System.nanoTime() + settings.shutdownTimeout.toNanos()
        probe.shutdownNow()
        health.close()
        try {
            if (pending.get() != 0) drained.get(maxOf(0L, deadline - System.nanoTime()), TimeUnit.NANOSECONDS)
        } catch (_: TimeoutException) {
            log.error("billing_mq_drain_timeout pending={}", pending.get())
        } finally {
            observations.close()
            producer.close()
            fallback.shutdownNow()
            http.shutdownNow()
            if (active === this) active = null
        }
    }

    companion object {
        @Volatile var active: BillingMqNode? = null
            private set
    }
}
