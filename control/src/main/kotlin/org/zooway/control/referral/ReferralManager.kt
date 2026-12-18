package org.zooway.control.referral

import org.zooway.control.audit.OperatorAuditRepo
import org.zooway.control.config.SystemConfigRepo
import org.zooway.control.config.SystemPolicy
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Transactional

internal fun SystemConfigRepo.referralPolicy(lock: Boolean = false): ReferralPolicy {
    val value = policy(SystemPolicy.REFERRAL, lock)
    return ReferralPolicy(value.required("enabled").booleanValue(), value.required("mode").asString(),
        value.required("rate").decimalValue(), value.required("perOrderCap").decimalValue(),
        value.required("lifetimeCap").decimalValue())
}

@Component
internal class ReferralManager(private val config: SystemConfigRepo, private val audit: OperatorAuditRepo) {
    fun policy() = config.referralPolicy()

    @Transactional
    fun save(input: ReferralUpdate): ReferralPolicy {
        val next = input.apply(config.referralPolicy(lock = true))
        val value = mapOf("enabled" to next.enabled, "mode" to next.mode, "rate" to next.rate,
            "perOrderCap" to next.perOrderCap, "lifetimeCap" to next.lifetimeCap)
        config.savePolicy(SystemPolicy.REFERRAL, value)
        audit.change("referral.policy_updated", "referral_policy", "default", value)
        return next
    }
}
