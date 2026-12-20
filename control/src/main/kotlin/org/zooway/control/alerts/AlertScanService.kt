package org.zooway.control.alerts

import org.zooway.common.i18n.uiText
import org.zooway.control.billing.reports.CostAnalyticsQuery
import org.zooway.control.config.DeploymentTime
import org.zooway.control.publishing.InboxManager
import java.math.BigDecimal
import java.time.Instant
import org.springframework.stereotype.Service

@Service
internal class AlertScanService(
    private val repo: AlertRepo,
    private val history: AlertHistoryQuery,
    private val signals: AlertSignalQuery,
    private val cost: CostAnalyticsQuery,
    private val inbox: InboxManager,
) {
    fun scan() {
        val now = Instant.now()
        val minute = now.epochSecond / 60
        for (rule in history.rules().filter { it.enabled && !it.id.startsWith("rule-provider-") && it.id !in setOf("rule-batch-timeout","rule-media-timeout") }) {
            if (repo.claimMinute(rule.id, minute) == 0) continue
            val hits = find(rule,now)
            if (hits.isEmpty()) continue
            if (rule.channelIds.isNotEmpty()) repo.enqueueHits(rule, hits, now)
            notifyTeams(hits,now)
        }
    }

    fun find(rule: AlertRule, now: Instant): List<AlertHit> = when (rule.id) {
        "rule-margin","rule-runway" -> money(rule,now)
        else -> signals.find(rule, now)
    }

    private fun money(rule: AlertRule, now: Instant): List<AlertHit> {
        val runway = rule.id == "rule-runway"
        val currencies = signals.currencies(runway)
        return currencies.filterNotNull().flatMap { currency ->
            val data = cost.overview("7d",if (runway) "KA" else null,if (runway) "PREPAID" else null,currency,now)
            val rows = data[if (runway) "byTeam" else "byModelCost"] as List<*>
            rows.filterIsInstance<Map<*,*>>().mapNotNull { row ->
                val value = row[if (runway) "runwayDays" else "marginPct"] as? BigDecimal
                val negativeWithoutRevenue = !runway && rule.limit.signum()==0 && (row["profit"] as? BigDecimal)?.signum()==-1
                if ((value == null || value>=rule.limit) && !negativeWithoutRevenue) return@mapNotNull null
                val id = row[if (runway) "id" else "publicModel"].toString()
                if (runway) AlertHit("$currency/$id",uiText("alert.runwayText", id, currency, value),id)
                else AlertHit("$currency/$id",uiText("alert.profitText", id, currency, row["profit"]))
            }
        }
    }

    private fun notifyTeams(hits: List<AlertHit>, now: Instant) {
        val day = now.atZone(DeploymentTime.zone).toLocalDate()
        inbox.systemTeamNotices(uiText("alert.team"),hits.mapNotNull { hit ->
            hit.team?.let { Triple("runway/$day/${hit.subject}",java.util.UUID.fromString(it),hit.description) }
        })
    }
}
