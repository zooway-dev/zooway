package org.zooway.common.billing.mq

import java.util.concurrent.atomic.AtomicReference
import org.slf4j.LoggerFactory

/** One metadata client per context. A probe that started before a newer send failure cannot reopen admission. */
class BillingMqHealth(private val provider: BillingMqProvider, private val options: BillingMqOptions) : AutoCloseable {
    // Distinct down tokens prevent a successful probe from overwriting a newer send failure.
    private val up = Any()
    private val stopped = Any()
    private val status = AtomicReference(Any())
    @Volatile private var disconnected: java.time.Instant? = java.time.Instant.now()
    fun downSince(): java.time.Instant? = if (ready()) null else disconnected
    private val log = LoggerFactory.getLogger(javaClass)
    private val worker = Thread.ofVirtual().name("billing-mq-health").start(::monitor)

    fun ready() = status.get() === up
    fun sendFailed(): Boolean {
        val wasUp = status.getAndUpdate { if (it === stopped) it else Any() } === up
        if (wasUp) disconnected = java.time.Instant.now()
        return wasUp
    }
    fun acknowledged() { if (!ready()) status.updateAndGet { if (it === stopped) it else up } }

    private fun monitor() {
        var initialized = false
        var lastFailure: String? = null
        try {
            while (!Thread.currentThread().isInterrupted) {
                val before = status.get()
                if (before === stopped) return
                try {
                    if (initialized) provider.probe(options) else provider.initialize(options)
                    initialized = true
                    status.compareAndSet(before, up)
                    lastFailure = null
                } catch (e: Exception) {
                    if (status.get() === stopped) return
                    if (status.compareAndSet(before, Any()) && before === up) disconnected = java.time.Instant.now()
                    val reason = e.message ?: e.javaClass.simpleName
                    if (reason != lastFailure) log.warn("billing_mq_topic_unavailable topic={} reason={}", options.topic, reason)
                    lastFailure = reason
                }
                Thread.sleep(options.healthInterval)
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        } finally {
            provider.close()
        }
    }

    override fun close() {
        status.set(stopped)
        worker.interrupt()
        worker.join(options.timeout.toLong() + 500)
    }
}
