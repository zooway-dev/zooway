package org.zooway.control.observability.traffic

import org.zooway.common.lifecycle.EmbeddedGatewayDraining
import jakarta.annotation.PostConstruct
import jakarta.annotation.PreDestroy
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import org.slf4j.LoggerFactory
import org.springframework.context.ApplicationContext
import org.springframework.context.event.ContextClosedEvent
import org.springframework.context.event.EventListener
import org.springframework.stereotype.Component

@Component
internal class CustomerRateExportJob(
    private val exporter: CustomerRateExportService,
    private val context: ApplicationContext,
) {
    private val worker = Executors.newSingleThreadScheduledExecutor(Thread.ofVirtual().name("customer-rate-export").factory())
    private val log = LoggerFactory.getLogger(javaClass)
    private var ticks: ScheduledFuture<*>? = null
    private var draining = false

    @PostConstruct fun start() {
        if (exporter.enabled) ticks = worker.scheduleWithFixedDelay({ exporter.poll(draining) }, 0, 10, TimeUnit.SECONDS)
    }

    @EventListener fun closing(event: ContextClosedEvent) {
        if (event.applicationContext === context) beginDrain()
    }

    @EventListener(EmbeddedGatewayDraining::class)
    fun beginDrain() {
        if (exporter.enabled) worker.execute {
            if (!draining) {
                draining = true
                exporter.poll(draining)
            }
        }
    }

    @PreDestroy fun stop() {
        ticks?.cancel(false)
        if (exporter.enabled) worker.execute { draining = true; exporter.poll(draining) }
        worker.shutdown()
        try {
            if (!worker.awaitTermination(8, TimeUnit.SECONDS))
                log.warn("customer_rate_export_stop_deadline")
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        } finally {
            worker.shutdownNow()
        }
    }
}
