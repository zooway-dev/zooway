package org.zooway.control.api.admin.billing

import org.zooway.control.accounts.auth.AccountCredentialsService
import org.zooway.control.payments.channel.PaymentChannelInput
import org.zooway.control.payments.channel.PaymentChannelService
import org.zooway.control.dashboard.storefront.StorefrontFacade
import jakarta.servlet.http.HttpServletRequest
import org.springframework.web.bind.annotation.*

@RestController
internal class PaymentChannelsController(private val credentials: AccountCredentialsService, private val payments: PaymentChannelService,
                                         private val storefront: StorefrontFacade) {
    @GetMapping("/admin/billing/recharge/channels")
    fun list(request: HttpServletRequest): List<Map<String,Any>> {
        credentials.admin(request)
        return storefront.paymentReadiness()
    }

    @PutMapping("/admin/billing/recharge/channels/{channel}")
    fun save(request: HttpServletRequest, @PathVariable channel: String, @RequestBody input: PaymentChannelInput): Map<String,Any> {
        credentials.admin(request)
        return payments.save(channel, input)
    }
}
