package org.zooway.control.checkin

import org.zooway.common.i18n.uiText
import org.zooway.common.id.UuidV7
import org.zooway.control.accounts.store.TeamRepo
import org.zooway.control.audit.OperatorAuditRepo
import org.zooway.control.billing.wallet.WalletRepo
import org.zooway.control.config.DeploymentTime
import org.zooway.control.config.SystemConfigRepo
import org.zooway.control.config.SystemPolicy
import org.zooway.control.http.conflict
import org.zooway.control.referral.ReferralRepo
import java.time.LocalDate
import java.util.UUID
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Transactional

@Component
internal class CheckinManager(private val checks: CheckinRepo, private val profiles: ReferralRepo,
    private val teams: TeamRepo, private val wallets: WalletRepo,
    private val config: SystemConfigRepo, private val audit: OperatorAuditRepo) {
    fun policy(): CheckinPolicy = policy(lock = false)

    private fun policy(lock: Boolean): CheckinPolicy {
        val value = config.policy(SystemPolicy.CHECKIN, lock)
        return CheckinPolicy(value.required("enabled").booleanValue(), value.required("currency").asString(),
            value.required("minAmount").decimalValue(), value.required("maxAmount").decimalValue())
    }

    @Transactional
    fun save(input: CheckinUpdate): CheckinPolicy {
        val next = policy(lock = true).updated(input)
        config.savePolicy(SystemPolicy.CHECKIN, mapOf("enabled" to next.enabled, "currency" to next.currency,
            "minAmount" to next.min, "maxAmount" to next.max))
        audit.change("checkin.policy_updated","billing_checkin_policy","default",next.view())
        return next
    }

    @Transactional
    fun claim(user: UUID): CheckinDay {
        val policy = policy()
        if (!policy.enabled) conflict(uiText("checkin.disabled"))
        val team = profiles.personalTeam(user) ?: conflict(uiText("checkin.wallet"))
        teams.memberEmail(user,team)
        if (team !in teams.lockPrepaidTeams(listOf(team))) conflict(uiText("checkin.personal"))
        // As in recharge, pin the team mode before locking its wallet. Decide the business day after any wallet wait.
        if (wallets.currencies(listOf(team))[team] != policy.currency) conflict(uiText("checkin.currency"))
        val day = LocalDate.now(DeploymentTime.zone)
        val ref = UuidV7.create()
        val amount = policy.draw()
        val streak = checks.claim(user,team,day,ref,policy.currency,amount)
        wallets.credit(team,policy.currency,ref,"checkin_bonus",amount)
        return CheckinDay(day,policy.currency,amount.toPlainString(),streak)
    }
}
