package org.zooway.common.config

import java.nio.file.Path
import java.time.Duration
import org.springframework.core.env.Environment
import org.springframework.util.unit.DataSize

class LocalDiskSettings(env: Environment) {
    val directory: Path = Path.of(env.getProperty("ZOOWAY_LOG_DIR", "./logs"))
    val diagnosticBytes = env.getProperty("ZOOWAY_DIAGNOSTIC_MAX_BYTES", DataSize::class.java, DataSize.ofGigabytes(4)).toBytes()
    val minimumFreeBytes = env.getProperty("ZOOWAY_LOG_MIN_FREE_BYTES", DataSize::class.java, DataSize.ofMegabytes(256)).toBytes()
    val orphanRetention = env.getProperty("ZOOWAY_ORPHAN_RETENTION", Duration::class.java, Duration.ofDays(1))

    init {
        require(diagnosticBytes >= 1024 * 1024 && minimumFreeBytes >= 0 && orphanRetention.toMillis() > 0) {
            "Diagnostic capacity must be at least 1 MiB, free-space reserve nonnegative, and orphan retention positive"
        }
    }
}
