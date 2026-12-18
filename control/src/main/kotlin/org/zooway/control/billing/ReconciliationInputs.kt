package org.zooway.control.billing

import com.fasterxml.jackson.annotation.JsonInclude
import com.fasterxml.jackson.annotation.JsonSetter
import com.fasterxml.jackson.annotation.Nulls
import java.math.BigDecimal
import java.math.BigInteger
import java.time.Instant

internal data class SupplierStatement(
    val endpointId: String, val from: Instant, val to: Instant,
    val cacheHitTokens: BigInteger? = null, val cacheMissTokens: BigInteger? = null, val outputTokens: BigInteger? = null,
    val cacheWriteTokens: BigInteger? = null, val currency: String? = null, val amount: BigDecimal? = null,
    @get:JsonInclude(JsonInclude.Include.NON_NULL) val cacheWrite1hTokens: BigInteger? = null,
    @get:JsonInclude(JsonInclude.Include.NON_EMPTY) @param:JsonSetter(contentNulls = Nulls.FAIL) val nativeUsage: Map<String, BigDecimal> = emptyMap(),
)

internal data class Adjustment(val currency: String, val amount: BigDecimal, val reason: String, val attemptId: String? = null)
