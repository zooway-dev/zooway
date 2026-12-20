package org.zooway.control.config

import org.zooway.common.i18n.uiText
import org.zooway.common.config.inferenceCaptureEnabled
import java.time.Duration
import java.time.LocalDate
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.util.unit.DataSize

internal const val INFERENCE_CAPTURE_DISABLED = "INFERENCE_CAPTURE_DISABLED"
internal val CAPTURE_DISABLED_DETAIL: String get() = uiText("inference.captureDisabled")

@ConfigurationProperties("control.local-observability")
class LocalLogSettings(
    val dir: String,
    val pollInterval: Duration,
    val maxEvents: Int,
    val maxBytes: DataSize,
)

@ConfigurationProperties("control.log-report")
class ReportReceiverSettings(
    val token: String = "",
)

@ConfigurationProperties("control.inference")
class InferenceRetention(
    val retention: Duration,
    val capture: String = "answer",
    val keywordSearch: Boolean = true,
    requestHistoryRetention: Duration? = null,
) {
    val enabled = inferenceCaptureEnabled(capture)
    val requestHistoryRetention = requestHistoryRetention ?: if (enabled) maxOf(Duration.ofDays(30), retention) else Duration.ofDays(30)

    init {
        require(retention.isPositive) { "control.inference.retention must be positive" }
        require(this.requestHistoryRetention >= Duration.ofDays(1)) { "CONTROL_REQUEST_HISTORY_RETENTION must cover at least 24 hours of Key activity" }
        require(!enabled || this.requestHistoryRetention >= retention) { "Request history must cover inference retention for portal access" }
    }
}

@ConfigurationProperties("control.billing-evidence")
class BillingEvidenceRetention(val retention: Duration) {
    init {
        require(retention.isPositive && Duration.ofDays(retention.toDays()) == retention) {
            "control.billing-evidence.retention must be a positive whole number of days"
        }
    }

    fun oldestDay(utcToday: LocalDate): LocalDate = utcToday.minusDays(retention.toDays() - 1)
}
