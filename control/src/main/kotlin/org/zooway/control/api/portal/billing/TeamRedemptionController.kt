package org.zooway.control.api.portal.billing

import org.zooway.control.http.response.FinancialResponse
import org.zooway.control.accounts.auth.AccountCredentialsService
import org.zooway.control.publishing.RedeemCode
import org.zooway.control.publishing.redemption.TeamRedemptionFacade
import jakarta.servlet.http.HttpServletRequest
import java.util.UUID
import org.springframework.web.bind.annotation.*

@RestController
@FinancialResponse
internal class TeamRedemptionController(
    private val credentials: AccountCredentialsService,
    private val redemptions: TeamRedemptionFacade,
) {
    @PostMapping("/account/teams/{team}/redemptions/redeem")
    fun redeem(request: HttpServletRequest, @PathVariable team: UUID, @RequestBody input: RedeemCode): Map<String, Any?> = redemptions.redeem(credentials.user(request), team, input)
}
