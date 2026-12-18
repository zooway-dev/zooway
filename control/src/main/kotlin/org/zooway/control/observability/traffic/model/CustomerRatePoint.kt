package org.zooway.control.observability.traffic.model

import com.fasterxml.jackson.annotation.JsonIgnore
import java.math.BigDecimal
import java.time.Instant

internal data class CustomerRatePoint(val keyId: String, val windowStart: Instant, val requests: Long,
    val responses429: Long, val knownTokens: BigDecimal, val pendingTokenItems: Long,
    val allocatedRequests: BigDecimal, val allocatedTokens: BigDecimal, @get:JsonIgnore val readVersion: Long)
