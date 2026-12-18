package org.zooway.control.walletalerts

import jakarta.annotation.PostConstruct
import jakarta.annotation.PreDestroy
import java.time.Duration
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.slf4j.LoggerFactory
import org.springframework.core.env.Environment
import org.springframework.stereotype.Component

@Component
internal class LowBalanceJob(private val alerts: LowBalanceService, env: Environment) {
    private val period = Duration.parse(env.getProperty("CONTROL_WALLET_LOW_BALANCE_INTERVAL","PT60S")).toMillis()
        .also { require(it >= 1000) { "CONTROL_WALLET_LOW_BALANCE_INTERVAL must be at least one second" } }
    private val worker = Executors.newSingleThreadScheduledExecutor(Thread.ofVirtual().name("wallet-low-balance").factory())
    private val log = LoggerFactory.getLogger(javaClass)

    @PostConstruct fun start() {
        worker.scheduleWithFixedDelay({
            try { alerts.poll() } catch (error: Exception) {
                log.warn("wallet_low_balance_poll_failed errorType={}", error.javaClass.simpleName)
            }
        },period,period,TimeUnit.MILLISECONDS)
    }

    @PreDestroy fun stop() { worker.shutdownNow() }
}
