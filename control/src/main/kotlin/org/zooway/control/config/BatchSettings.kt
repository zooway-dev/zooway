package org.zooway.control.config

import java.time.Duration
import org.springframework.boot.context.properties.ConfigurationProperties

@ConfigurationProperties("control.batch")
internal class BatchSettings(val resultGrace: Duration = Duration.ofHours(72)) {
    init { require(!resultGrace.isNegative) { "control.batch.result-grace must be non-negative" } }
}
