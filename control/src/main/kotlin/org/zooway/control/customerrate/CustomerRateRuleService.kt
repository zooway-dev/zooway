package org.zooway.control.customerrate

import org.zooway.control.accounts.store.RateLimits
import org.zooway.control.accounts.store.TeamRepo
import java.util.UUID
import org.springframework.stereotype.Service

@Service
internal class CustomerRateRuleService(private val teams: TeamRepo, private val manager: CustomerRateRuleManager) {
    fun get(team: UUID, member: UUID?): RateLimits {
        teams.checkRateOwner(team, member)
        return teams.rateLimits(team, member)
    }

    fun save(team: UUID, member: UUID?, patch: RateLimits) = manager.save(team, member, patch)
}
