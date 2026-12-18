package org.zooway.control.config

import org.springframework.core.env.Environment
import org.springframework.stereotype.Component

@Component
internal class BillingBufferSettings(env: Environment) {
    val outboxDays = env.getProperty("ZOOWAY_MQ_OUTBOX_RETENTION_DAYS", Int::class.java, 14)
    val slotDays = env.getProperty("ZOOWAY_SLOT_ARCHIVE_RETENTION_DAYS", Int::class.java, 14)
    val dailyMaxPending = env.getProperty("ZOOWAY_MQ_MAX_PENDING_PER_DAY", Long::class.java, 1_000_000L)

    init {
        require(outboxDays > 0 && slotDays > 0 && dailyMaxPending > 0)
    }
}
