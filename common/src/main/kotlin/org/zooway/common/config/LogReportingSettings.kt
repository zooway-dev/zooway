package org.zooway.common.config

import java.net.URI
import java.time.Duration
import org.springframework.core.env.Environment

/** The three JVMs and optional collector use the same deployment setting. */
fun inferenceCaptureEnabled(mode: String): Boolean = when (mode) {
    "answer", "raw-frames", "full", "errors-only" -> true
    "none" -> false
    else -> throw IllegalArgumentException("CONTROL_INFERENCE_CAPTURE must be answer, raw-frames, full, errors-only, or none")
}

/** Logback and the node sender share these deployment variables. The billing credential may differ from the catalog credential. */
class LogReportingSettings(env: Environment, control: ControlClientSettings, val disk: LocalDiskSettings) {
    val mqBilling = env.getProperty("zooway.storage-mode","local") == "mq"
    val mode = env.getProperty("zooway.log-report-mode", "push")
    val captureMode = env.getProperty("control.inference.capture", "answer")
    val capture = inferenceCaptureEnabled(captureMode)
    val indexBodyText = env.getProperty("control.inference.keyword-search", Boolean::class.java, true) &&
        (mode == "pull" || env.getProperty("control.observability.mode", "control") in setOf("elk", "elk-prometheus"))
    val directory = disk.directory
    val retention = env.getProperty("ZOOWAY_LOG_LOCAL_RETENTION", Duration::class.java, Duration.ofDays(1))
    val interval = env.getProperty("ZOOWAY_LOG_REPORT_INTERVAL", Duration::class.java, Duration.ofSeconds(1))
    val billingShards = env.getProperty("zooway.log-report-billing-shards", Int::class.java,
        env.getProperty("ZOOWAY_LOG_REPORT_BILLING_SHARDS", Int::class.java, DEFAULT_BILLING_SHARDS))
    val shutdownTimeout = minOf(
        env.getProperty("ZOOWAY_LOG_REPORT_SHUTDOWN_TIMEOUT", Duration::class.java, DEFAULT_SHUTDOWN_TIMEOUT),
        env.getProperty("spring.lifecycle.timeout-per-shutdown-phase", Duration::class.java, DEFAULT_SHUTDOWN_TIMEOUT),
    )
    val endpoint: URI = env.getProperty("ZOOWAY_LOG_REPORT_URL")?.let { value ->
        val uri = try { URI.create(value) } catch (_: IllegalArgumentException) { null }
        require(uri != null && uri.scheme in setOf("http", "https") && uri.host != null && uri.rawUserInfo == null &&
            uri.rawQuery == null && uri.rawFragment == null) { "Invalid ZOOWAY_LOG_REPORT_URL" }
        uri
    } ?: control.baseUrl
    val token = env.getProperty("ZOOWAY_LOG_REPORT_TOKEN")
        ?: env.getProperty("gateway.accounts.service-token") ?: env.getProperty("CONTROL_ACCOUNTS_SERVICE_TOKEN", "")

    init {
        require(!mqBilling || mode != "pull") {
            "MQ carries trace, inference and usage. Drain existing Filebeat JSONL files and switch ZOOWAY_LOG_REPORT_MODE to push before enabling MQ."
        }
        require(billingShards in 1..MAX_BILLING_SHARDS) { "ZOOWAY_LOG_REPORT_BILLING_SHARDS must be 1..16" }
        require(retention.isPositive && interval.toMillis() > 0 && shutdownTimeout.toMillis() > 0) { "Invalid log reporting interval or retention" }
        require(token.length in 32..512 && token.all { it.code in 33..126 }) { "Configure the Control service credential or a dedicated ZOOWAY_LOG_REPORT_TOKEN" }
    }

    companion object {
        const val DEFAULT_BILLING_SHARDS = 4
        const val MAX_BILLING_SHARDS = 16
        val DEFAULT_SHUTDOWN_TIMEOUT: Duration = Duration.ofSeconds(30)
    }
}
