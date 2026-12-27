package org.zooway.control.api.admin.pricing

import org.zooway.control.accounts.auth.AccountCredentialsService
import org.zooway.control.http.response.FinancialResponse
import org.zooway.control.pricing.preview.PricingPreview
import org.zooway.control.pricing.preview.PricingPreviewFacade
import org.zooway.control.pricing.preview.PricingPreviewInput
import jakarta.servlet.http.HttpServletRequest
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.ModelAttribute
import org.springframework.web.bind.annotation.RestController

@RestController
internal class PricingPreviewController(private val credentials: AccountCredentialsService, private val quotes: PricingPreviewFacade) {
    @FinancialResponse
    @GetMapping("/admin/pricing/preview")
    fun preview(request: HttpServletRequest, @ModelAttribute input: PricingPreviewInput): PricingPreview {
        credentials.admin(request)
        if (input.proposedGrant) credentials.verifyOperatorRead(request, "/admin/accounts/teams")
        return quotes.preview(input)
    }
}
