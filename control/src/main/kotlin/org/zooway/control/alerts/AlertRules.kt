package org.zooway.control.alerts

import java.math.BigDecimal
import java.util.UUID

internal val alertMetrics = mapOf("rule-runway" to ("KA 预付余额跑道" to "ka_wallet_runway_days"),
    "rule-margin" to ("模型负毛利" to "model_gross_margin_pct"),"rule-5xx" to ("5xx 错误率" to "http_5xx_rate_5m"),
    "rule-hold" to ("预扣超时" to "reservation_held_minutes"),"rule-report" to ("账务上报积压" to "report_backlog_stalled_sec"),
    "rule-netty" to ("Netty 堆外和排队" to "netty_pinned_mb / pending_tasks"),
    "rule-provider-credential" to ("供应商凭据失效" to "channel_credential"),
    "rule-provider-billing" to ("供应商欠费" to "channel_billing"),
    "rule-provider-permission" to ("供应商权限拒绝" to "channel_permission"),
    "rule-batch-timeout" to ("文件 Batch 超时待核" to "batch_result_timeout"),
    "rule-media-timeout" to ("媒体任务超时待核" to "media_result_timeout"))

internal data class AlertRule(val id: String, val name: String, val metric: String, val severity: String, val enabled: Boolean,
                             val channelIds: List<String>, val limit: BigDecimal, val secondaryLimit: BigDecimal, val triggered24h: Long) {
    val threshold get() = if (secondaryLimit.signum() < 0) limit.toString() else "$limit / $secondaryLimit"
}

internal data class AlertHit(val subject: String, val description: String, val team: String? = null)

internal data class AlertChannelInput(val id: String? = null, val name: String, val kind: String, val target: String, val enabled: Boolean = true)

internal data class AlertRuleInput(val enabled: Boolean, val channelIds: List<String> = emptyList(), val severity: String = "warn",
                                  val limit: BigDecimal? = null, val secondaryLimit: BigDecimal? = null)

internal data class AlertTarget(val kind: String, val encrypted: ByteArray, val enabled: Boolean)

internal data class AlertDelivery(val id: UUID,val claim: UUID,val channel: String,val severity: String,val summary: String,val attempts: Int,val test: Boolean)
