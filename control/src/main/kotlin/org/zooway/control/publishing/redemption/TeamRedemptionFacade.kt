package org.zooway.control.publishing.redemption

import org.zooway.common.i18n.uiText
import org.zooway.control.billing.reports.BillingReportQuery
import org.zooway.control.billing.wallet.WalletFunding
import org.zooway.control.billing.wallet.WalletFundingService
import org.zooway.control.http.conflict
import org.zooway.control.http.label
import org.zooway.control.publishing.RedeemCode
import org.zooway.control.publishing.TenantInboxService
import java.util.UUID
import org.springframework.stereotype.Service

@Service
internal class TeamRedemptionFacade(
    private val service: RedemptionService,
    private val wallets: WalletFundingService,
    private val reports: BillingReportQuery,
    private val inbox: TenantInboxService,
) {
    fun redeem(user: UUID, team: UUID, input: RedeemCode): Map<String, Any?> {
        val key = label(input.code, 80).uppercase()
        return service.redeem(user, team, key, reports::requireMember, ::credit)
    }

    private fun credit(team: UUID, id: UUID, funding: WalletFunding) {
        if (!wallets.view(team).prepaid) conflict("Redemption requires a prepaid team wallet")
        wallets.redeem(team, id, funding)
        inbox.systemNotice("redemption/$id", "team:$team", uiText("inbox.redeemed"),
            "${funding.reason} · ${funding.amount.toPlainString()} ${funding.currency}")
    }
}
