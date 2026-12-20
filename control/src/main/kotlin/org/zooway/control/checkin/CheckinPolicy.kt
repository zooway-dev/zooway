package org.zooway.control.checkin

import org.zooway.common.i18n.uiText
import org.zooway.control.http.badInput
import java.util.Currency
import java.math.BigDecimal
import java.util.concurrent.ThreadLocalRandom

internal data class CheckinUpdate(val enabled: Boolean? = null, val currency: String? = null,
    val minAmount: BigDecimal? = null, val maxAmount: BigDecimal? = null)

internal data class CheckinPolicy(val enabled: Boolean, val currency: String, val min: BigDecimal, val max: BigDecimal) {
    fun updated(input: CheckinUpdate): CheckinPolicy {
        val next = CheckinPolicy(input.enabled ?: enabled, input.currency ?: currency, input.minAmount ?: min, input.maxAmount ?: max)
        val low = next.minor(next.min)
        if (next.minor(next.max) < low) badInput(uiText("checkin.range"))
        return next
    }

    private fun scale(): Int {
        val digits = try { Currency.getInstance(currency).defaultFractionDigits } catch (_: IllegalArgumentException) { -1 }
        return digits.takeIf { it >= 0 } ?: badInput(uiText("checkin.iso"))
    }

    private fun minor(amount: BigDecimal): Long {
        if (amount.signum() <= 0 || amount.precision() > 40 || amount.scale() !in -20..32) badInput(uiText("checkin.positive"))
        return try { amount.movePointRight(scale()).longValueExact() }
        catch (_: ArithmeticException) { badInput(uiText("checkin.precision")) }
    }

    fun draw(): BigDecimal {
        val low = minor(min)
        val high = minor(max)
        val minor = if (low == high) low else ThreadLocalRandom.current().nextLong(low - 1, high) + 1
        return BigDecimal.valueOf(minor, scale())
    }

    fun view() = mapOf("enabled" to enabled, "currency" to currency, "minAmount" to min.toPlainString(), "maxAmount" to max.toPlainString())
}
