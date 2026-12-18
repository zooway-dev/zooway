package org.zooway.control.reporting

import org.zooway.control.billing.reports.CostAnalyticsQuery
import org.zooway.control.billing.reports.CostSelection
import org.zooway.control.maintenance.ReportingDatabase
import org.zooway.control.http.HistoryWindow
import org.zooway.control.observability.external.ExternalObservability
import org.zooway.control.observability.traffic.TrafficQuery
import org.zooway.control.observability.traffic.TrafficStatisticsService
import java.time.Duration
import java.time.Instant
import java.util.UUID
import org.springframework.stereotype.Service

@Service
internal class OperationsReportFacade(
    private val reporting: ReportingDatabase,
    external: ExternalObservability,
) {
    private val traffic = TrafficStatisticsService(TrafficQuery(reporting.jdbc), external)
    private val costs = CostAnalyticsQuery(reporting.named)

    fun traffic(params: Map<String, String>, window: HistoryWindow? = null) = reporting.snapshot {
        traffic.overview(params["range"] ?: "24h", params.filterValues(String::isNotBlank), absolute = window)
    }

    fun costs(range: String, tier: String?, billingMode: String?, currency: String, orgTeamId: UUID?, selection: CostSelection) = reporting.snapshot {
        costs.overview(range, tier, billingMode, currency, orgTeamId = orgTeamId, selection = selection)
    }

    fun summary(): Map<String, Any> = reporting.snapshot {
        val now = Instant.now()
        val from = now.minus(Duration.ofDays(1))
        val round = now.epochSecond / 60
        val pods = reporting.jdbc.quotaReportingGateways(round)
        mapOf("from" to from, "to" to now, "traffic" to traffic.overview("24h", emptyMap(), to = now, details = false),
            "amounts" to reporting.jdbc.operatingAmounts(from, now), "quotaReportingGateways" to pods)
    }
}
