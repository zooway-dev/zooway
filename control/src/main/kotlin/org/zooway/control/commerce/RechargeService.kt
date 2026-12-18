package org.zooway.control.commerce

import org.zooway.control.payments.channel.PaymentReceipt
import java.util.UUID
import org.springframework.stereotype.Service

@Service
internal class RechargeService(private val manager: RechargeManager, private val orders: RechargeRepo) {
    fun bindSession(order:UUID,sessionId:String) = orders.bindSession(order,sessionId)
    fun matchesSession(id:UUID,sessionId:String) = orders.matchesSession(id,sessionId)
    fun channelVersion(orderId: UUID, channel:String) = orders.version(orderId,channel)
    fun applyNotification(channel: String, receipt: PaymentReceipt) = manager.apply(channel,receipt)
    fun complete(id:UUID,input:ManualCredit) = manager.complete(id,input)
    fun offers(admin:Boolean) = orders.offers(admin)
    fun saveOffer(id:UUID,input:OfferUpdate,create:Boolean) = manager.saveOffer(id,input,create)
    fun quote(user:UUID,input:OrderInput) = manager.quote(user,input)
    fun reserve(id:UUID,user:UUID,input:OrderInput,quote:OrderQuote,version:Long,creemTestMode:Boolean) = manager.reserve(id,user,input,quote,version,creemTestMode)
    fun expire() = orders.expire()
}
