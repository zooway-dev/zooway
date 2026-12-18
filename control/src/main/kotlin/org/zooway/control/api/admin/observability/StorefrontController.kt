package org.zooway.control.api.admin.observability

import org.zooway.control.accounts.auth.AccountCredentialsService
import org.zooway.control.dashboard.storefront.StorefrontFacade
import jakarta.servlet.http.HttpServletRequest
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RestController

@RestController
internal class StorefrontController(private val credentials: AccountCredentialsService, private val storefront: StorefrontFacade) {
    @GetMapping("/admin/dashboard/readiness")
    fun readiness(request: HttpServletRequest): Map<String,Any> {
        credentials.admin(request)
        return storefront.readiness()
    }
}
