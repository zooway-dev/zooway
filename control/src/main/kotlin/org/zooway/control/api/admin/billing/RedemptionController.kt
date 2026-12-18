package org.zooway.control.api.admin.billing

import org.zooway.control.http.response.FinancialResponse
import org.zooway.control.accounts.auth.AccountCredentialsService
import org.zooway.control.publishing.IssueCodes
import org.zooway.control.publishing.redemption.RedemptionService
import jakarta.servlet.http.HttpServletRequest
import org.springframework.http.HttpStatus
import org.springframework.web.bind.annotation.*

@RestController
@FinancialResponse
internal class RedemptionController(
    private val credentials: AccountCredentialsService,
    private val codes: RedemptionService,
) {
    @GetMapping("/admin/redemptions")
    fun list(request: HttpServletRequest, @RequestParam status: String?, @RequestParam q: String?,
             @RequestParam(defaultValue = "1") page: Int, @RequestParam(defaultValue = "50") size: Int): Map<String, Any> {
        credentials.admin(request)
        return codes.list(status, q, page, size)
    }

    @PostMapping("/admin/redemptions/batch")
    fun issue(request: HttpServletRequest, @RequestBody input: IssueCodes): List<Map<String, Any?>> {
        credentials.admin(request)
        return codes.issue(input)
    }

    @PostMapping("/admin/redemptions/{code}/revoke")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun revoke(request: HttpServletRequest, @PathVariable code: String) {
        credentials.admin(request)
        codes.revoke(code)
    }
}
