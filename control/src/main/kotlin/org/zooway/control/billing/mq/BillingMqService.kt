package org.zooway.control.billing.mq

import org.zooway.common.billing.mq.BillingMqOptions
import org.zooway.common.billing.mq.BillingMqProducer
import org.zooway.common.billing.mq.BillingMqRecord
import org.zooway.common.billing.mq.BillingMqStatusSource
import org.zooway.common.id.UuidV7
import org.springframework.context.ApplicationContext
import org.springframework.context.event.ContextRefreshedEvent
import org.springframework.context.event.EventListener
import org.springframework.core.env.Environment

internal class BillingMqService(
    env: Environment,
    options: BillingMqOptions,
    private val context: ApplicationContext,
    private val queue: BillingQueueManager,
    private val outbox: BillingOutboxManager,
    private val observe: (List<BillingMqRecord>) -> Unit,
) : BillingMqStatusSource {
    private val client = BillingMqClient(env, options)
    private val replayTimeout = 2L * options.timeout
    private val replayLimit = minOf(256, options.limit)

    override fun status() = outbox.watermark.status(client.ready(), client.downSince())
    fun writeFailed() = outbox.watermark.failed()
    fun enqueue(raw: ByteArray) = outbox.enqueue(raw)

    @EventListener fun start(event: ContextRefreshedEvent) {
        if (event.applicationContext !== context) return
        client.start(::refresh, queue::consume, observe) { producer ->
            outbox.watermark.hasPending() && producer != null && outbox.publishPending(producer, replayTimeout, replayLimit)
        }
    }

    private fun refresh() {
        try { outbox.refresh() } catch (failure: Exception) { writeFailed(); throw failure }
    }

    fun close() = client.close()
}

// The claim statement finishes before the first send. Confirmation runs in its own transaction.
internal fun BillingOutboxManager.publishPending(producer: BillingMqProducer, timeoutMs: Long, limit: Int): Boolean {
    val token = UuidV7.create().toString()
    val rows = claim(token, timeoutMs, limit)
    if (rows.isEmpty()) return false
    BillingMqClient.publish(producer, rows, timeoutMs) { acknowledged -> confirm(token, acknowledged) }
    return true
}
