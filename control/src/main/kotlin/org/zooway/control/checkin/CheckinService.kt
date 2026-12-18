package org.zooway.control.checkin

import org.zooway.control.config.DeploymentTime
import java.time.LocalDate
import java.util.UUID
import org.springframework.stereotype.Service

@Service
internal class CheckinService(private val history: CheckinQuery, private val ledger: CheckinManager) {
    fun policy() = ledger.policy().view()
    fun save(input: CheckinUpdate) = ledger.save(input).view()

    fun status(user: UUID): Map<String,Any?> {
        val today = LocalDate.now(DeploymentTime.zone)
        val policy = ledger.policy()
        val currency = history.walletCurrency(user)
        val recent = history.recent(user,today)
        val last = recent.firstOrNull()
        return policy.view() + mapOf("today" to today, "signedToday" to (last?.day == today),
            "walletCurrency" to currency, "currencyMatches" to (currency == policy.currency),
            "streak" to (last?.takeIf { it.day >= today.minusDays(1) }?.streak ?: 0), "records" to recent)
    }

    fun claim(user: UUID): CheckinDay = ledger.claim(user)
}
