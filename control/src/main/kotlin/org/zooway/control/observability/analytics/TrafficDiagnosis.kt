package org.zooway.control.observability.analytics

import org.zooway.common.i18n.uiText
import java.util.Locale

internal data class ObservedTraffic(val requests: Long, val knownStatus: Long, val count2xx: Long, val count4xx: Long, val count5xx: Long) {
    val successRate: Double get() = if (knownStatus > 0) count2xx.toDouble() / knownStatus else -1.0
    val errors: Long get() = count4xx + count5xx
    fun rateText(): String = if (knownStatus > 0) String.format(Locale.ROOT, "%.2f%%", 100 * successRate) else uiText("traffic.unknown")
}

internal data class ErrorDistribution(val keys: Long, val teams: Long, val endpoints: Long,
                                     val missingKeys: Long, val missingTeams: Long, val missingEndpoints: Long)

internal fun trafficDiagnosis(platform: ObservedTraffic, spread: ErrorDistribution, selected: Map<String, Any?>): Map<String, Any> {
    fun count(field: String) = selected[field] as Long
    val scope = ObservedTraffic(count("requests"),count("known"),count("s2xx"),count("s4xx"),count("s5xx"))
    val label = when {
        scope.knownStatus == 0L -> "insufficient_data" to uiText("traffic.insufficient")
        scope.errors == 0L -> "no_errors" to uiText("traffic.ok")
        platform.errors == 1L -> "single_observation" to uiText("traffic.single")
        spread.keys == 1L && spread.missingKeys == 0L -> "single_key" to uiText("traffic.key")
        spread.teams == 1L && spread.missingTeams == 0L -> "single_team" to uiText("traffic.team")
        spread.endpoints == 1L && spread.missingEndpoints == 0L -> "single_channel" to uiText("traffic.channel")
        spread.teams > 1 && spread.endpoints > 1 -> "multiple_teams_and_channels" to uiText("traffic.multiple")
        scope.errors == platform.errors && scope.knownStatus < platform.knownStatus -> "selection_only" to uiText("traffic.selection")
        else -> "unresolved" to uiText("traffic.unresolved")
    }
    val route = when (label.first) {
        "single_channel" -> "routing" to uiText("traffic.routing")
        "single_key", "single_team" -> "concurrency" to uiText("traffic.limits")
        else -> "cluster" to uiText("traffic.cluster")
    }
    val severity = when (label.first) {
        "insufficient_data", "single_observation", "unresolved" -> "info"
        "no_errors" -> "ok"
        else -> "warn"
    }
    return mapOf("scope" to label.first, "scopeLabel" to label.second, "severity" to severity,
        "headline" to uiText("traffic.headline", scope.rateText(), scope.count2xx, scope.knownStatus, platform.rateText(), platform.count2xx, platform.knownStatus),
        "detail" to uiText("traffic.detail", scope.count4xx, scope.count5xx, platform.errors-scope.errors, spread.teams, spread.endpoints),
        "actionLabel" to route.second, "actionRoute" to route.first, "source" to "gateway-audit",
        "selected" to scope, "platform" to platform, "affectedTeams" to spread.teams, "affectedEndpoints" to spread.endpoints,
        "failedRequestsWithoutTeam" to spread.missingTeams, "failedRequestsWithoutEndpoint" to spread.missingEndpoints)
}
