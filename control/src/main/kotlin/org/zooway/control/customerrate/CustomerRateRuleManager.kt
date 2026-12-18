package org.zooway.control.customerrate

import org.zooway.control.accounts.store.RateLimits
import org.zooway.control.accounts.store.TeamRepo
import org.zooway.control.http.ControlProblem
import java.util.UUID
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional

internal fun TeamRepo.checkRateOwner(team: UUID, member: UUID?) {
    if (!rateTeamExists(team))
        throw ControlProblem(HttpStatus.NOT_FOUND, "CUSTOMER_RATE_TEAM_UNKNOWN", "team", "Unknown customer team")
    if (member != null && !rateMemberExists(team, member))
        throw ControlProblem(HttpStatus.NOT_FOUND, "CUSTOMER_RATE_MEMBER_UNKNOWN", "member", "This user is not a member of the customer team")
}

@Service
internal class CustomerRateRuleManager(private val teams: TeamRepo) {
    @Transactional
    fun save(team: UUID, member: UUID?, patch: RateLimits) {
        teams.checkRateOwner(team, member)
        checkLimit("rpmLimit", patch.rpmLimit)
        checkLimit("tpmLimit", patch.tpmLimit)
        checkStrictTpm(patch.tpmLimit)
        if (patch.rpmLimit == null && patch.tpmLimit == null) return
        teams.updateRateLimits(team, member, patch)
    }

    private fun checkLimit(field: String, limit: Long?) {
        if (limit != null && limit < 1 && limit != -1L)
            throw ControlProblem(HttpStatus.BAD_REQUEST, "CUSTOMER_RATE_LIMIT_INVALID", field, "Use a positive limit per minute or -1 to remove it")
    }
}
