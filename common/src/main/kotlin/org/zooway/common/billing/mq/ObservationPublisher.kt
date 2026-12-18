package org.zooway.common.billing.mq

import org.zooway.common.metrics.NodeMetrics
import java.util.concurrent.atomic.AtomicInteger
import org.springframework.core.env.Environment
import tools.jackson.databind.ObjectWriter

/** Independent sender, budget and metadata probe. Diagnostic loss cannot consume a financial permit. */
class ObservationPublisher(env: Environment, private val options: BillingMqOptions) : AutoCloseable {
    private val provider = BillingMqProvider.load(env.getProperty("ZOOWAY_BILLING_MQ_PROVIDER", "kafka"))
    private val producer = provider.producer(options)
    private val health = BillingMqHealth(provider, options)
    private val inflight = AtomicInteger()
    @Volatile private var closing = false

    fun offer(stream: String, event: Map<String, Any?>, writer: ObjectWriter) {
        if (closing || !health.ready()) {
            NodeMetrics.observationLost(stream, "unavailable")
            return
        }
        if (inflight.incrementAndGet() > options.limit) {
            inflight.decrementAndGet()
            NodeMetrics.observationLost(stream, "queue")
            return
        }
        try {
            producer.publish(BillingMqMessage.queued(event, writer, stream)).whenComplete { _, failure ->
                inflight.decrementAndGet()
                if (failure != null) NodeMetrics.observationLost(stream, "send")
            }
        } catch (_: Exception) {
            inflight.decrementAndGet()
            NodeMetrics.observationLost(stream, "send")
        }
    }

    override fun close() {
        closing = true
        producer.close()
        health.close()
    }
}
