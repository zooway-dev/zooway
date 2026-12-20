package org.zooway.control.commerce

import org.zooway.common.i18n.uiText
import org.zooway.control.http.badInput
import org.zooway.control.http.label
import java.math.BigDecimal
import java.util.UUID

internal data class RechargeOffer(val id: UUID, val name: String, val currency: String, val mode: String, val amount: BigDecimal,
    val maxAmount: BigDecimal, val bonusThreshold: BigDecimal, val bonusAmount: BigDecimal, val sortOrder: Int,
    val enabled: Boolean, val creemProductId: String) {
    fun quote(input: BigDecimal?): Pair<BigDecimal,BigDecimal> {
        val paid = input ?: if (mode=="fixed") amount else badInput(uiText("recharge.custom"))
        if (!enabled || !validAmount(paid) || paid<amount || paid>maxAmount) badInput(uiText("recharge.disabled"))
        return paid to if (paid>=bonusThreshold) bonusAmount else BigDecimal.ZERO
    }
}

private fun validAmount(n: BigDecimal) = n.signum()>=0 && n.stripTrailingZeros().scale()<=2 && n.precision().toLong()-n.scale()<=12

internal data class OfferUpdate(val name: String?=null,val currency: String?=null,val mode: String?=null,val amount: BigDecimal?=null,
    val maxAmount: BigDecimal?=null,val bonusThreshold: BigDecimal?=null,val bonusAmount: BigDecimal?=null,
    val sortOrder: Int?=null,val enabled: Boolean?=null, val creemProductId: String?=null) {
    fun apply(id: UUID, old: RechargeOffer?): RechargeOffer {
        val lower = amount ?: old?.amount ?: badInput(uiText("recharge.minimum"))
        val type = mode ?: old?.mode ?: "fixed"
        val upper = if (type=="fixed") maxAmount ?: lower else maxAmount ?: old?.maxAmount ?: badInput(uiText("recharge.maximum"))
        val threshold = bonusThreshold ?: if (type=="fixed") lower else old?.bonusThreshold ?: lower
        val next = RechargeOffer(id,label(name ?: old?.name ?: "",120),currency ?: old?.currency ?: "CNY",type,lower,upper,
            threshold,bonusAmount ?: old?.bonusAmount ?: BigDecimal.ZERO,sortOrder ?: old?.sortOrder ?: 0,enabled ?: old?.enabled ?: false,
            creemProductId ?: old?.creemProductId.orEmpty())
        if (next.creemProductId.isNotEmpty()) {
            val product = next.creemProductId
            if (type != "fixed" || !product.startsWith("prod_") || product.length !in 6..160 ||
                product.any { it !in 'A'..'Z' && it !in 'a'..'z' && it !in '0'..'9' && it != '_' && it != '-' })
                badInput(uiText("recharge.product"))
        }
        if (next.currency.length!=3 || next.currency.any { it !in 'A'..'Z' } || type !in setOf("fixed","custom") ||
            !listOf(lower,upper,threshold,next.bonusAmount).all(::validAmount) || lower.signum()<=0 ||
            upper<lower || threshold !in lower..upper || (type=="fixed" && upper.compareTo(lower)!=0))
            badInput(uiText("recharge.range"))
        return next
    }
}

internal data class OrderInput(val teamId: UUID, val offerId: UUID, val channel: String, val amount: BigDecimal?=null,
    val payType: String?=null, val successUrl: String?=null, val cancelUrl: String?=null)
internal data class OrderQuote(val currency: String,val amount: BigDecimal,val bonus: BigDecimal,
                              val creemProductId: String = "", val customerEmail: String = "")
internal data class RechargeOrder(val id: UUID,val team:UUID,val payer:UUID,val channel:String,val version:Long,
    val currency:String,val amount:BigDecimal,val bonus:BigDecimal,val status:String,val trade:String,val sessionId:String,
                                 val creemProductId: String, val creemTestMode: Boolean, val providerPaidMinor: Long, val providerTaxMinor: Long)
internal data class ManualCredit(val providerTradeNo: String,val note:String)
