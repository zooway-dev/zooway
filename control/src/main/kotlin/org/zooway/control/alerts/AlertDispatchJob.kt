package org.zooway.control.alerts

import org.zooway.control.config.AlertDispatchSettings
import jakarta.annotation.PostConstruct
import jakarta.annotation.PreDestroy
import java.time.Duration
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component

@Component
internal class AlertDispatchJob(
    private val dispatch: AlertDispatchSettings,
    private val scanner: AlertScanService,
    private val delivery: AlertDeliveryService,
) {
    private val log = LoggerFactory.getLogger(javaClass)
    private val workers = Executors.newScheduledThreadPool(2,Thread.ofPlatform().daemon().name("control-alert-",0).factory())

    @PostConstruct fun start() {
        schedule(dispatch.interval, scanner::scan)
        schedule(dispatch.deliveryInterval, delivery::drain)
    }
    @PreDestroy fun stop() { workers.shutdownNow() }

    private fun schedule(interval: Duration, work: () -> Unit) {
        val millis = interval.toMillis()
        require(millis > 0)
        workers.scheduleWithFixedDelay({
            try { work() } catch (e: Exception) { log.warn("Alert processing failed ({})",e.javaClass.simpleName) }
        },millis,millis,TimeUnit.MILLISECONDS)
    }
}
