package org.zooway.control.referral

import org.zooway.common.i18n.uiText
import org.zooway.control.http.badInput
import java.math.BigDecimal
import java.util.UUID
import org.zooway.control.db.UNASSIGNED_UUID

internal val unassignedOwner: UUID = UUID.fromString(UNASSIGNED_UUID)

internal data class ReferralPolicy(val enabled: Boolean, val mode: String, val rate: BigDecimal,
                                  val perOrderCap: BigDecimal, val lifetimeCap: BigDecimal) {
    fun amount(principal: BigDecimal, credited: BigDecimal): BigDecimal {
        val raw = principal.multiply(rate)
        val limited = if (perOrderCap.signum() < 0) raw else raw.min(perOrderCap)
        return if (lifetimeCap.signum() < 0) limited else limited.min((lifetimeCap-credited).max(BigDecimal.ZERO))
    }
}

internal data class ReferralUpdate(val enabled: Boolean? = null, val mode: String? = null, val rate: BigDecimal? = null,
                                  val perOrderCap: BigDecimal? = null, val lifetimeCap: BigDecimal? = null) {
    fun apply(old: ReferralPolicy): ReferralPolicy {
        val next = ReferralPolicy(enabled ?: old.enabled, mode ?: old.mode, rate ?: old.rate,
            perOrderCap ?: old.perOrderCap, lifetimeCap ?: old.lifetimeCap)
        if (next.mode !in setOf("first_recharge","every_recharge") || next.rate !in BigDecimal.ZERO..BigDecimal.ONE ||
            next.rate.stripTrailingZeros().scale() > 12) badInput(uiText("referral.rate"))
        if (listOf(next.perOrderCap,next.lifetimeCap).any { it.compareTo(BigDecimal.ONE.negate()) != 0 &&
                (it.signum() < 0 || it.stripTrailingZeros().scale() > 18 || it.precision().toLong()-it.scale() > 24) })
            badInput(uiText("referral.cap"))
        return next
    }
}
