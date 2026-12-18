package org.zooway.control.commerce

import org.zooway.control.accounts.normalizedEmail
import org.zooway.control.accounts.store.TeamRepo
import org.zooway.control.billing.requireFinancialWrites
import org.zooway.control.billing.wallet.WalletRepo
import org.zooway.control.payments.channel.PaymentAmounts
import org.zooway.control.payments.channel.PaymentReceipt
import org.zooway.control.referral.unassignedOwner
import org.zooway.control.http.badInput
import org.zooway.control.http.conflict
import org.zooway.control.http.label
import org.zooway.control.http.missing
import org.zooway.control.referral.ReferralRepo
import org.zooway.control.referral.referralPolicy
import java.math.BigDecimal
import java.util.UUID
import org.zooway.control.config.PaymentCheckoutSettings
import org.zooway.control.config.SystemConfigRepo
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Transactional

@Component
internal class RechargeManager(private val orders: RechargeRepo,private val teams: TeamRepo,
    private val wallets: WalletRepo,private val referrals: ReferralRepo,
    private val checkoutSettings: PaymentCheckoutSettings, private val config: SystemConfigRepo) {

    @Transactional
    fun saveOffer(id: UUID,input: OfferUpdate,create: Boolean) = orders.saveOffer(id,input,create)

    @Transactional
    fun quote(user: UUID,input: OrderInput): OrderQuote {
        requireFinancialWrites()
        val email = teams.memberEmail(user,input.teamId)
        val offer = orders.offer(input.offerId) ?: missing()
        val (paid, bonus) = offer.quote(input.amount)
        val ids = listOf(input.teamId)
        if (input.teamId !in teams.lockPrepaidTeams(ids) || wallets.currencies(ids)[input.teamId] != offer.currency)
            badInput("请选择与目标预付钱包币种相同的充值档位。")
        if (input.channel != "creem") return OrderQuote(offer.currency,paid,bonus)
        if (offer.mode != "fixed" || offer.creemProductId.isEmpty())
            badInput("请选择已绑定 Creem 商品的固定充值档位。")
        val contact = normalizedEmail(email).takeUnless { it.isNullOrEmpty() }
            ?: badInput("请在个人资料中补充有效邮箱，再使用 Creem 收银台。")
        return OrderQuote(offer.currency,paid,bonus,offer.creemProductId,contact)
    }

    @Transactional
    fun reserve(id:UUID,user:UUID,input:OrderInput,previous:OrderQuote,version:Long,creemTestMode:Boolean = false) {
        // Channel validation precedes reservation. Recheck authorization, offer and wallet under this transaction.
        if (quote(user,input) != previous) conflict("充值档位已改变，请刷新后重新下单。")
        checkTestSettlement(creemTestMode)
        orders.reserve(id,user,input,previous,version,creemTestMode)
    }

    @Transactional
    fun apply(channel: String, receipt: PaymentReceipt) {
        val order = orders.lock(receipt.orderId)
        if (order.channel != channel || order.version != receipt.channelVersion ||
            order.currency != receipt.currency || order.amount.compareTo(receipt.amount) != 0)
            badInput("付款渠道、商户版本、币种或本金与订单不符。")
        val checkout = if (channel == "stripe") receipt.trade else receipt.sessionId
        if (order.sessionId.isNotEmpty() && order.sessionId != checkout) badInput("收银台会话与订单不符。")
        if (channel == "creem") verifyCreem(order, receipt)
        when (receipt.outcome) {
            "paid" -> credit(order, label(receipt.trade,255), receipt.grossMinor, receipt.taxMinor)
            "failed", "expired" -> orders.unpaid(order.id, receipt.outcome)
            else -> badInput("未知付款通知。")
        }
    }

    private fun verifyCreem(order: RechargeOrder, receipt: PaymentReceipt) {
        checkTestSettlement(order.creemTestMode)
        if (receipt.outcome != "paid" || receipt.productId != order.creemProductId || receipt.sessionId.isBlank() ||
            receipt.grossMinor <= 0 || receipt.taxMinor < 0 || receipt.taxMinor >= receipt.grossMinor ||
            receipt.grossMinor - receipt.taxMinor != PaymentAmounts.minor(order.amount, order.currency))
            badInput("Creem 已付回执的商品、会话或实付税额与订单不符。")
        // A genuine callback can win the race with the checkout HTTP response.
        if (order.sessionId.isEmpty()) orders.bindSession(order.id, receipt.sessionId)
    }

    @Transactional
    fun complete(id: UUID, input: ManualCredit) {
        val trade = label(input.providerTradeNo,255)
        val note = label(input.note,500)
        val order = orders.lock(id)
        checkTestSettlement(order.creemTestMode)
        if (order.channel == "creem" && (!trade.startsWith("ord_") || trade.length <= 4))
            badInput("Creem 补单请填写已核实的订单流水 ord_… 。")
        if (order.channel == "stripe" && order.sessionId.isNotEmpty() && order.sessionId != trade) conflict("请使用本订单的 Stripe Checkout Session ID 核实补单。")
        credit(order,trade)
        orders.auditManual(order,trade,note)
    }

    private fun checkTestSettlement(testMode: Boolean) {
        if (testMode && !checkoutSettings.allowTestSettlement) conflict("此部署禁止测试款入钱包。请在独立测试库启用 CONTROL_PAYMENTS_CREEM_ALLOW_TEST_SETTLEMENT。")
    }

    private fun credit(order: RechargeOrder, trade: String, grossMinor: Long = -1, taxMinor: Long = -1) {
        if (order.status=="paid") {
            if (order.trade!=trade) conflict("订单已使用另一笔第三方流水入账。")
            if (grossMinor >= 0 && order.providerPaidMinor < 0) orders.recordPaidAmounts(order.id,grossMinor,taxMinor)
            else if (grossMinor >= 0 && (grossMinor != order.providerPaidMinor || taxMinor != order.providerTaxMinor))
                conflict("实付金额或税额与已核实的第三方流水不符。")
            return
        }
        // A paid provider notification is stronger than an earlier expiry or failure. The order row serializes
        // webhooks, operator completion and the expiry job. A repeated trade number on another order rolls back.
        orders.paid(order.id,trade,grossMinor,taxMinor)
        val payer = referrals.paid(order.payer)
        val reward = if (payer.inviter == unassignedOwner) null
            else referrals.recipient(payer,order.currency,order.amount,config.referralPolicy())
        val ids = listOfNotNull(order.team,reward?.team?.takeUnless { it==unassignedOwner }).distinct()
        val prepaid = teams.lockPrepaidTeams(ids)
        val currencies = wallets.currencies(ids)
        // A verified payment still credits the original wallet if the team switched billing mode after checkout.
        if (currencies[order.team]!=order.currency) conflict("原订单钱包暂不可入账，请核对钱包后重试。")
        wallets.credit(order.team,order.currency,order.id,"recharge",order.amount)
        if (order.bonus.signum()>0) wallets.credit(order.team,order.currency,order.id,"bonus",order.bonus)
        if (reward==null) return
        val reason = when {
            reward.team==unassignedOwner || reward.team !in prepaid || currencies[reward.team]!=order.currency -> "no_matching_personal_wallet"
            reward.amount.signum()<=0 -> "reward_cap_or_zero_rate"
            else -> ""
        }
        if (reason.isEmpty()) wallets.credit(reward.team,order.currency,order.id,"referral_bonus",reward.amount)
        referrals.record(order.id,order.payer,order.currency,reward,reason)
    }
}
