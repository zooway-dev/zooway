package org.zooway.control.billing.mq

import org.zooway.common.billing.mq.*
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import org.slf4j.LoggerFactory
import org.springframework.core.env.Environment

internal class BillingMqClient(env: Environment, private val options: BillingMqOptions) {
    private val provider = BillingMqProvider.load(env.getProperty("ZOOWAY_BILLING_MQ_PROVIDER","kafka"))
    private val health = BillingMqHealth(provider, options)
    private val observations = options.observations(env)
    private val observationProvider = BillingMqProvider.load(provider.name)
    private val observationHealth = BillingMqHealth(observationProvider, observations)
    private val embedded = env.getProperty("control.embedded-in-gateway", Boolean::class.java, false)
    private val replayProducer = if (embedded) null else provider.producer(options)
    fun ready() = health.ready()
    fun downSince() = health.downSince()

    private val running = AtomicBoolean()
    private val workers = mutableListOf<Thread>()
    private val log = LoggerFactory.getLogger(javaClass)

    fun start(refresh: () -> Unit, billing: (List<BillingMqRecord>) -> Unit,
              observe: (List<BillingMqRecord>) -> Unit, replay: (BillingMqProducer?) -> Boolean) {
        if (!running.compareAndSet(false, true)) return
        workers += worker("watermark", requiresBroker=false) {
            refresh()
            Thread.sleep(options.healthInterval.toMillis())
        }
        repeat(options.consumers) { index -> workers += worker("consume-$index") {
            // Keep the same member across broker outages. Kafka poll reconnects with its original assignment.
            consume(provider, options, billing)
        } }
        repeat(observations.consumers) { index -> workers += worker("observation-$index", requiresBroker=false) {
            if (observationHealth.ready()) consume(observationProvider, observations, observe) else Thread.sleep(100)
        } }
        workers += worker("outbox") {
            val producer = replayProducer ?: BillingMqNode.active?.producer
            if (!replay(producer)) Thread.sleep(100)
        }
    }

    private fun consume(source: BillingMqProvider, cfg: BillingMqOptions, persist: (List<BillingMqRecord>) -> Unit) {
        source.consumer(cfg).use { consumer ->
            while (running.get()) consumer.receive(persist)
            consumer.drain(persist)
        }
    }

    private fun worker(name: String, requiresBroker: Boolean = true, action: () -> Unit) = Thread.ofVirtual().name("billing-mq-$name").start {
        while (running.get()) {
            try {
                if (!requiresBroker || health.ready()) action() else Thread.sleep(100)
            } catch (e: Exception) {
                if (!running.get()) break
                val cause = generateSequence<Throwable>(e) { it.cause }.last()
                log.warn("billing_mq_worker_retry worker={} cause={}", name, cause.javaClass.simpleName)
                Thread.sleep(500)
            }
        }
    }

    fun close() {
        running.set(false)
        // Give poll owners one bounded poll and the final PG flush before interrupting stragglers.
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(options.timeout.toLong() + 1000)
        workers.forEach { it.join(java.time.Duration.ofNanos((deadline - System.nanoTime()).coerceAtLeast(1))) }
        workers.filter { it.isAlive }.forEach { it.interrupt() }
        observationHealth.close()
        health.close()
        replayProducer?.close()
    }

    companion object {
        // A partial timeout still confirms every key acknowledged before the common deadline.
        inline fun publish(producer: BillingMqProducer, rows: List<OutboxClaim>, timeoutMs: Long,
                           confirm: (List<OutboxClaim>) -> Unit) {
            val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
            val sends = rows.map { row ->
                try { producer.publish(row.message).thenApply { System.nanoTime() - deadline <= 0 }.toCompletableFuture() }
                catch (failure: RuntimeException) { CompletableFuture.failedFuture(failure) }
            }
            try {
                val remaining = (deadline - System.nanoTime()).coerceAtLeast(0)
                CompletableFuture.allOf(*sends.toTypedArray()).get(remaining,TimeUnit.NANOSECONDS)
            } finally {
                val acknowledged = rows.filterIndexed { index, _ ->
                    sends[index].isDone && !sends[index].isCompletedExceptionally && sends[index].getNow(false)
                }
                if (acknowledged.isNotEmpty()) confirm(acknowledged)
            }
        }
    }
}
