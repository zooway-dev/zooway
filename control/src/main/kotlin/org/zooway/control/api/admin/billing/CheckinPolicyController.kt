package org.zooway.control.api.admin.billing

import org.zooway.control.accounts.auth.AccountCredentialsService
import org.zooway.control.checkin.CheckinService
import org.zooway.control.checkin.CheckinUpdate
import jakarta.servlet.http.HttpServletRequest
import org.springframework.web.bind.annotation.*

@RestController
@RequestMapping("/admin/billing/checkin/policy")
internal class CheckinPolicyController(private val auth: AccountCredentialsService, private val checkin: CheckinService) {
    @GetMapping
    fun policy(request: HttpServletRequest): Map<String,Any> {
        auth.admin(request)
        return checkin.policy()
    }

    @PutMapping
    fun save(request: HttpServletRequest, @RequestBody input: CheckinUpdate): Map<String,Any> {
        auth.admin(request)
        return checkin.save(input)
    }
}
