package org.zooway.control.api.portal.billing

import org.zooway.control.accounts.auth.AccountCredentialsService
import org.zooway.control.commerce.CheckoutFacade
import org.zooway.control.commerce.OrderInput
import org.zooway.control.commerce.RechargeQuery
import org.zooway.control.http.response.FinancialResponse
import org.zooway.control.referral.ReferralService
import jakarta.servlet.http.HttpServletRequest
import java.util.UUID
import org.springframework.web.bind.annotation.*

@RestController
@FinancialResponse
@RequestMapping("/billing")
internal class RechargeController(private val auth:AccountCredentialsService,private val checkout:CheckoutFacade,
    private val history:RechargeQuery,private val referrals:ReferralService) {
    @GetMapping("/recharge/options")
    fun options(req:HttpServletRequest):Map<String,Any> {
        auth.user(req)
        return checkout.options()
    }
    @PostMapping("/recharge/orders")
    fun create(req:HttpServletRequest,@RequestBody input:OrderInput) = checkout.create(auth.user(req),input)
    @GetMapping("/recharge/orders")
    fun page(req:HttpServletRequest,@RequestParam teamId:UUID,@RequestParam status:String?,@RequestParam channel:String?,
             @RequestParam(defaultValue="1") page:Int,@RequestParam(defaultValue="50") size:Int) =
        history.page(auth.user(req),teamId,status,channel,page,size)
    @GetMapping("/recharge/orders/{id}")
    fun detail(req:HttpServletRequest,@PathVariable id:UUID) = history.one(auth.user(req),id)
    @GetMapping("/referrals")
    fun center(req:HttpServletRequest,@RequestParam(defaultValue="1") page:Int,@RequestParam(defaultValue="50") size:Int) =
        referrals.center(auth.user(req),page,size)
}
