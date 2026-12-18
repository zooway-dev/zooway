package org.zooway.control.billing.wallet

import org.slf4j.LoggerFactory
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component

@Component
internal class BillingAlertJob(
    private val alerts: BillingAlertQuery,
    private val mq: org.zooway.common.billing.mq.BillingMqStatusSource? = null,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    @Scheduled(fixedDelayString = "\${control.billing.alert-interval}", initialDelayString = "\${control.billing.alert-interval}")
    fun warnIfOverdue() {
        mq?.status()?.takeIf { it.state != "healthy" }?.let {
            log.warn("billing_mq_status state={} pending={} dailyPending={} dailyMax={} oldest={} degradedSeconds={}",
                it.state,it.pendingCount,it.dailyPendingCount,it.dailyMaxPending,it.oldestPendingAt,it.degradedSeconds)
        }
        val current = alerts.snapshot(1, 0)
        current.frozenTeams.firstOrNull()?.let { team ->
            log.warn("billing_hold_overdue affectedTeams={} oldestTeamId={} currency={} overdueAmount={} oldestAgeSeconds={} requestId={} gatewayInstance={}",
                team["affectedTeams"], team["teamId"], team["currency"], team["overdueAmount"], team["oldestAgeSeconds"],
                team["oldestRequestId"], team["oldestGatewayInstance"])
        }
        current.stalledReporters.firstOrNull()?.let { source ->
            log.warn("billing_report_stalled affectedReporters={} role={} instance={} knownPendingBytes={} stalledSeconds={}",
                source["affectedReporters"], source["role"], source["instance"], source["knownPendingBytes"], source["stalledSeconds"])
        }
    }
}
