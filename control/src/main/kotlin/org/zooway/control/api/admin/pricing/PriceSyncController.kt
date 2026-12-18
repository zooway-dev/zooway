package org.zooway.control.api.admin.pricing

import org.zooway.control.accounts.auth.AccountCredentialsService
import org.zooway.control.pricing.sync.PricePreview
import org.zooway.control.pricing.sync.PriceSyncService
import org.zooway.control.pricing.sync.PriceUpdates
import jakarta.servlet.http.HttpServletRequest
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController

@RestController
@RequestMapping("/admin/pricing/sync")
internal class PriceSyncController(private val credentials: AccountCredentialsService,private val sync: PriceSyncService) {
    @PostMapping("/preview")
    fun preview(request: HttpServletRequest,@RequestBody input: PricePreview): Map<String,Any?> {
        credentials.admin(request)
        return sync.preview(input)
    }

    @PostMapping("/apply")
    fun apply(request: HttpServletRequest,@RequestBody input: PriceUpdates): Map<String,Any> {
        credentials.admin(request)
        return mapOf("versions" to sync.apply(input))
    }
}
