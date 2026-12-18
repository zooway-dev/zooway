package org.zooway.control.commerce

import org.zooway.common.id.UuidV7
import org.zooway.control.payments.channel.PaymentChannelService
import java.util.UUID
import org.springframework.stereotype.Component

@Component
internal class CheckoutFacade(private val orders: RechargeService,private val channels: PaymentChannelService) {
    fun options(): Map<String,Any> = mapOf("channels" to channels.available(),"offers" to orders.offers(false))

    fun create(user: UUID,input: OrderInput): Map<String,Any> {
        val id = UuidV7.create()
        val quote = orders.quote(user,input)
        val checkout = channels.prepare(input.channel,id,quote.currency,quote.amount,input.payType,input.successUrl,input.cancelUrl,
            quote.creemProductId,quote.customerEmail)
        orders.reserve(id,user,input,quote,checkout.channelVersion,input.channel == "creem" && checkout.settings.testMode)
        // The committed pending order is visible to callbacks even if Stripe's response is lost.
        val session = channels.checkoutSession(checkout)
        if (session.id.isNotEmpty()) orders.bindSession(id,session.id)
        return mapOf("orderId" to id,"status" to "pending","currency" to quote.currency,"amount" to quote.amount,
            "bonusAmount" to quote.bonus,"checkoutUrl" to session.url)
    }
}
