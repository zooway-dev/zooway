package org.zooway.control.commerce

import org.zooway.common.i18n.uiText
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
            badInput(uiText("recharge.walletCurrency"))
        if (input.channel != "creem") return OrderQuote(offer.currency,paid,bonus)
        if (offer.mode != "fixed" || offer.creemProductId.isEmpty())
            badInput(uiText("recharge.creemTier"))
        val contact = normalizedEmail(email).takeUnless { it.isNullOrEmpty() }
            ?: badInput(uiText("recharge.creemEmail"))
        return OrderQuote(offer.currency,paid,bonus,offer.creemProductId,contact)
    }

    @Transactional
    fun reserve(id:UUID,user:UUID,input:OrderInput,previous:OrderQuote,version:Long,creemTestMode:Boolean = false) {
        // Channel validation precedes reservation. Recheck authorization, offer and wallet under this transaction.
        if (quote(user,input) != previous) conflict(uiText("recharge.changed"))
        checkTestSettlement(creemTestMode)
        orders.reserve(id,user,input,previous,version,creemTestMode)
    }

    @Transactional
    fun apply(channel: String, receipt: PaymentReceipt) {
        val order = orders.lock(receipt.orderId)
        if (order.channel != channel || order.version != receipt.channelVersion ||
            order.currency != receipt.currency || order.amount.compareTo(receipt.amount) != 0)
            badInput(uiText("recharge.mismatch"))
        val checkout = if (channel == "stripe") receipt.trade else receipt.sessionId
        if (order.sessionId.isNotEmpty() && order.sessionId != checkout) badInput(uiText("recharge.session"))
        if (channel == "creem") verifyCreem(order, receipt)
        when (receipt.outcome) {
            "paid" -> credit(order, label(receipt.trade,255), receipt.grossMinor, receipt.taxMinor)
            "failed", "expired" -> orders.unpaid(order.id, receipt.outcome)
            else -> badInput(uiText("recharge.unknown"))
        }
    }

    private fun verifyCreem(order: RechargeOrder, receipt: PaymentReceipt) {
        checkTestSettlement(order.creemTestMode)
        if (receipt.outcome != "paid" || receipt.productId != order.creemProductId || receipt.sessionId.isBlank() ||
            receipt.grossMinor <= 0 || receipt.taxMinor < 0 || receipt.taxMinor >= receipt.grossMinor ||
            receipt.grossMinor - receipt.taxMinor != PaymentAmounts.minor(order.amount, order.currency))
            badInput(uiText("recharge.creemMismatch"))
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
            badInput(uiText("recharge.creemTrade"))
        if (order.channel == "stripe" && order.sessionId.isNotEmpty() && order.sessionId != trade) conflict(uiText("recharge.stripeSession"))
        credit(order,trade)
        orders.auditManual(order,trade,note)
    }

    private fun checkTestSettlement(testMode: Boolean) {
        if (testMode && !checkoutSettings.allowTestSettlement) conflict(uiText("recharge.testDisabled"))
    }

    private fun credit(order: RechargeOrder, trade: String, grossMinor: Long = -1, taxMinor: Long = -1) {
        if (order.status=="paid") {
            if (order.trade!=trade) conflict(uiText("recharge.differentTrade"))
            if (grossMinor >= 0 && order.providerPaidMinor < 0) orders.recordPaidAmounts(order.id,grossMinor,taxMinor)
            else if (grossMinor >= 0 && (grossMinor != order.providerPaidMinor || taxMinor != order.providerTaxMinor))
                conflict(uiText("recharge.amountMismatch"))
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
        if (currencies[order.team]!=order.currency) conflict(uiText("recharge.unavailable"))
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
