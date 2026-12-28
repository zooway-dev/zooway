package org.zooway.control.api.admin.billing

import org.zooway.common.id.UuidV7
import org.zooway.control.accounts.auth.AccountCredentialsService
import org.zooway.control.commerce.*
import org.zooway.control.http.HistoryWindow
import org.zooway.control.http.response.FinancialResponse
import org.zooway.control.referral.ReferralQuery
import org.zooway.control.referral.ReferralService
import org.zooway.control.referral.ReferralUpdate
import org.zooway.control.reporting.RetailExceptionsQuery
import jakarta.servlet.http.HttpServletRequest
import java.time.Instant
import java.util.UUID
import org.springframework.web.bind.annotation.*

@RestController
@FinancialResponse
@RequestMapping("/admin/billing")
internal class RechargeAdminController(private val auth:AccountCredentialsService,private val orders:RechargeService,
    private val history:RechargeQuery,private val referrals:ReferralService,private val rewards:ReferralQuery,
    private val exceptions: RetailExceptionsQuery) {
    @GetMapping("/recharge/issues")
    fun issues(req: HttpServletRequest, @RequestParam issue: String, @RequestParam from: Instant?, @RequestParam to: Instant?,
               @RequestParam(defaultValue="1") page: Int, @RequestParam(defaultValue="10") size: Int): Map<String,Any> {
        auth.admin(req)
        return exceptions.page(issue, HistoryWindow.require(from, to, HistoryWindow.OBSERVATION_DAYS), page, size)
    }

    @GetMapping("/recharge/offers")
    fun offers(req:HttpServletRequest) = auth.admin(req).let { orders.offers(true) }
    @PostMapping("/recharge/offers")
    fun create(req:HttpServletRequest,@RequestBody input:OfferUpdate) = auth.admin(req).let { orders.saveOffer(UuidV7.create(),input,true) }
    @PutMapping("/recharge/offers/{id}")
    fun edit(req:HttpServletRequest,@PathVariable id:UUID,@RequestBody input:OfferUpdate) = auth.admin(req).let { orders.saveOffer(id,input,false) }
    @GetMapping("/recharge/orders")
    fun page(req:HttpServletRequest,@RequestParam teamId:UUID?,@RequestParam status:String?,@RequestParam channel:String?,
             @RequestParam(defaultValue="1") page:Int,@RequestParam(defaultValue="50") size:Int,
             @RequestParam from: Instant? = null, @RequestParam to: Instant? = null):Map<String,Any> {
        auth.admin(req)
        val window = if (from == null && to == null) null else HistoryWindow.require(from, to)
        return history.page(null,teamId,status,channel,page,size,window)
    }
    @GetMapping("/recharge/orders/{id}")
    fun one(req:HttpServletRequest,@PathVariable id:UUID) = auth.admin(req).let { history.one(null,id) }
    @PostMapping("/recharge/orders/{id}/complete")
    fun complete(req:HttpServletRequest,@PathVariable id:UUID,@RequestBody body:ManualCredit):Map<String,Any?> {
        auth.admin(req)
        orders.complete(id,body)
        return history.one(null,id)
    }
    @GetMapping("/referrals/policy")
    fun policy(req:HttpServletRequest) = auth.admin(req).let { referrals.policy() }
    @PutMapping("/referrals/policy")
    fun update(req:HttpServletRequest,@RequestBody input:ReferralUpdate) = auth.admin(req).let { referrals.update(input) }
    @GetMapping("/referrals/records")
    fun records(req:HttpServletRequest,@RequestParam inviterId:UUID?,@RequestParam(defaultValue="1") page:Int,
                @RequestParam(defaultValue="50") size:Int) = auth.admin(req).let { rewards.records(inviterId,page,size) }
}
