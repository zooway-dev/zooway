package org.zooway.control.customerconcurrency

import java.util.UUID

internal data class CustomerConcurrencyLimitConfig(
    val scope: String, val teamId: UUID, val target: String? = null, val limit: Int,
    val preallocatePercent: Int = 0, val batchSize: Int = 5,
)
