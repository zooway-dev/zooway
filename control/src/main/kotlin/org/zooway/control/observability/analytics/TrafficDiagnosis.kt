package org.zooway.control.observability.analytics

import java.util.Locale

internal data class ObservedTraffic(val requests: Long, val knownStatus: Long, val count2xx: Long, val count4xx: Long, val count5xx: Long) {
    val successRate: Double get() = if (knownStatus > 0) count2xx.toDouble() / knownStatus else -1.0
    val errors: Long get() = count4xx + count5xx
    fun rateText(): String = if (knownStatus > 0) String.format(Locale.ROOT, "%.2f%%", 100 * successRate) else "无已知状态"
}

internal data class ErrorDistribution(val keys: Long, val teams: Long, val endpoints: Long,
                                     val missingKeys: Long, val missingTeams: Long, val missingEndpoints: Long)

internal fun trafficDiagnosis(platform: ObservedTraffic, spread: ErrorDistribution, selected: Map<String, Any?>): Map<String, Any> {
    fun count(field: String) = selected[field] as Long
    val scope = ObservedTraffic(count("requests"),count("known"),count("s2xx"),count("s4xx"),count("s5xx"))
    val label = when {
        scope.knownStatus == 0L -> "insufficient_data" to "当前筛选缺少已知状态"
        scope.errors == 0L -> "no_errors" to "当前筛选的已知状态中无 4xx 或 5xx"
        platform.errors == 1L -> "single_observation" to "仅观测到一笔异常，影响范围待确认"
        spread.keys == 1L && spread.missingKeys == 0L -> "single_key" to "异常集中在一把 Key"
        spread.teams == 1L && spread.missingTeams == 0L -> "single_team" to "异常集中在一个团队"
        spread.endpoints == 1L && spread.missingEndpoints == 0L -> "single_channel" to "异常集中在一个渠道"
        spread.teams > 1 && spread.endpoints > 1 -> "multiple_teams_and_channels" to "多个团队和渠道出现异常"
        scope.errors == platform.errors && scope.knownStatus < platform.knownStatus -> "selection_only" to "异常集中在当前筛选范围"
        else -> "unresolved" to "现有归属不足以判断影响范围"
    }
    val route = when (label.first) {
        "single_channel" -> "routing" to "查看渠道与换站"
        "single_key", "single_team" -> "concurrency" to "查看客户并发配置"
        else -> "cluster" to "查看节点与 JVM"
    }
    val severity = when (label.first) {
        "insufficient_data", "single_observation", "unresolved" -> "info"
        "no_errors" -> "ok"
        else -> "warn"
    }
    return mapOf("scope" to label.first, "scopeLabel" to label.second, "severity" to severity,
        "headline" to "当前筛选成功率 ${scope.rateText()}（${scope.count2xx}/${scope.knownStatus}），同一时段全平台 ${platform.rateText()}（${platform.count2xx}/${platform.knownStatus}）。",
        "detail" to "筛选范围内有 ${scope.count4xx} 笔 4xx、${scope.count5xx} 笔 5xx，范围外另有 ${platform.errors-scope.errors} 笔 4xx 或 5xx。全平台异常可关联到 ${spread.teams} 个团队、${spread.endpoints} 个最终渠道。",
        "actionLabel" to route.second, "actionRoute" to route.first, "source" to "gateway-audit",
        "selected" to scope, "platform" to platform, "affectedTeams" to spread.teams, "affectedEndpoints" to spread.endpoints,
        "failedRequestsWithoutTeam" to spread.missingTeams, "failedRequestsWithoutEndpoint" to spread.missingEndpoints)
}
