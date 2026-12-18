package org.zooway.control.publishing.redemption

import org.zooway.control.publishing.IssueCodes
import java.util.UUID
import org.springframework.stereotype.Service

@Service
internal class RedemptionService(private val query: RedemptionQuery, private val manager: RedemptionManager) {
    fun list(status: String?, q: String?, page: Int, size: Int) = query.list(status, q, page, size)

    fun issue(input: IssueCodes) = manager.issue(input, query::issued)

    fun revoke(code: String) = manager.revoke(code, query::exists)

    fun redeem(user: UUID, team: UUID, key: String, requireMember: (UUID, UUID) -> Unit, credit: ApplyRedemption) =
        manager.redeem(user, team, key, requireMember, query::redeemed, credit)
}
