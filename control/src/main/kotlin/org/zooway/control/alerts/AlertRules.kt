package org.zooway.control.alerts

import org.zooway.common.i18n.UiLanguage
import java.math.BigDecimal
import java.util.UUID

internal val alertMetrics = mapOf("rule-runway" to ("alert.runway" to "ka_wallet_runway_days"),
    "rule-margin" to ("alert.margin" to "model_gross_margin_pct"),"rule-5xx" to ("alert.5xx" to "http_5xx_rate_5m"),
    "rule-hold" to ("alert.hold" to "reservation_held_minutes"),"rule-report" to ("alert.report" to "report_backlog_stalled_sec"),
    "rule-netty" to ("alert.netty" to "netty_pinned_mb / pending_tasks"),
    "rule-provider-credential" to ("alert.credentials" to "channel_credential"),
    "rule-provider-billing" to ("alert.billing" to "channel_billing"),
    "rule-provider-permission" to ("alert.permission" to "channel_permission"),
    "rule-batch-timeout" to ("alert.batch" to "batch_result_timeout"),
    "rule-media-timeout" to ("alert.media" to "media_result_timeout"))

/** Render the stored delivery for this viewer only. Delivery retries keep the original summary. */
internal fun alertSummary(rule: String, original: String): String {
    val language = UiLanguage.current()
    fun render(key: String) = language.recorded(key, original)
    return when (rule) {
        "rule-runway" -> render("alert.runwayText")
        "rule-margin" -> render("alert.profitText")
        "rule-5xx" -> render("alert.errors")
        "rule-hold" -> render("alert.overdue")
        "rule-report" -> render("alert.mq").takeUnless { it == original } ?: render("alert.backlog")
        "rule-netty" -> render("alert.eventLoop")
        "rule-provider-credential", "rule-provider-billing", "rule-provider-permission" ->
            language.recorded("alert.cooldown", original, listOf(alertMetrics.getValue(rule).first))
        "rule-batch-timeout" -> render("batch.timeout")
        "rule-media-timeout" -> language.recorded("media.review", original,
            listOf("media.noDelivery", "media.incomplete", "media.overdue"))
        "test" -> render("alert.test")
        else -> original
    }
}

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
