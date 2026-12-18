package org.zooway.control.api.portal.billing

import org.zooway.control.accounts.auth.AccountCredentialsService
import org.zooway.control.walletalerts.LowBalanceInput
import org.zooway.control.walletalerts.LowBalanceService
import jakarta.servlet.http.HttpServletRequest
import java.util.UUID
import org.springframework.web.bind.annotation.*

@RestController
internal class LowBalanceController(private val credentials: AccountCredentialsService, private val alerts: LowBalanceService) {
    @GetMapping("/account/teams/{team}/wallet/low-balance-alert")
    fun view(request: HttpServletRequest, @PathVariable team: UUID) = alerts.view(credentials.user(request), team)

    @PutMapping("/account/teams/{team}/wallet/low-balance-alert")
    fun save(request: HttpServletRequest, @PathVariable team: UUID, @RequestBody input: LowBalanceInput) =
        alerts.save(credentials.user(request), team, input)

    @PostMapping("/account/teams/{team}/wallet/low-balance-alert/test")
    fun test(request: HttpServletRequest, @PathVariable team: UUID) = alerts.test(credentials.user(request), team)
}
