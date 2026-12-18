package org.zooway.control.api.portal.billing

import org.zooway.control.accounts.auth.AccountCredentialsService
import org.zooway.control.checkin.CheckinService
import org.zooway.control.checkin.CheckinDay
import org.zooway.control.turnstile.TurnstileService
import jakarta.servlet.http.HttpServletRequest
import org.springframework.web.bind.annotation.*

@RestController
@RequestMapping("/billing/checkin")
internal class CheckinController(private val auth: AccountCredentialsService, private val checkin: CheckinService,
    private val turnstile: TurnstileService) {
    data class Claim(val turnstileToken: String? = null)

    @GetMapping("/status")
    fun status(request: HttpServletRequest) = checkin.status(auth.user(request))

    @PostMapping
    fun claim(request: HttpServletRequest, @RequestBody(required=false) input: Claim?): CheckinDay {
        val user = auth.user(request)
        turnstile.verify("checkin",input?.turnstileToken)
        return checkin.claim(user)
    }
}
