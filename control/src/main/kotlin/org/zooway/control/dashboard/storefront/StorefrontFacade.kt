package org.zooway.control.dashboard.storefront

import org.zooway.control.commerce.RechargeService
import org.zooway.control.commerce.RechargeOffer
import org.zooway.control.config.SignupMailSettings
import org.zooway.control.config.bootstrap.ControlDatabaseSettings
import org.zooway.control.payments.channel.PaymentChannelService
import org.zooway.control.payments.channel.PaymentAmounts
import org.zooway.control.payments.channel.paymentChannels
import java.math.RoundingMode
import java.time.Instant
import java.time.temporal.ChronoUnit
import org.springframework.stereotype.Component

// Offers accept up to two decimals. A zero-decimal currency may have no payable
// amount in this interval, including a fixed offer such as 0.50 JPY.
internal fun RechargeOffer.supports(channel: String): Boolean =
    (channel != "creem" || mode == "fixed" && creemProductId.isNotBlank()) &&
        amount.setScale(PaymentAmounts.scale(currency), RoundingMode.CEILING) <= maxAmount

@Component
internal class StorefrontFacade(private val query: StorefrontQuery, private val mail: SignupMailSettings,
                                 private val payments: PaymentChannelService, private val recharge: RechargeService,
                                 private val accounts: ControlDatabaseSettings) {
    // Only the finance channel list may include the order and personal team. The audit
    // dashboard keeps its aggregate contract. This check never contacts a merchant.
    fun paymentReadiness(): List<Map<String,Any>> {
        val currency = accounts.personalWalletCurrency
        val offers = recharge.offers(admin = false).filter { it.currency == currency }
        return paymentChannels.map { channel ->
            val settings = payments.get(channel)
            val version = settings.getValue("version") as Long
            val compatible = currency in (settings["currencies"] as Collection<*>)
            val count = if (compatible) offers.count { it.supports(channel) } else 0
            val ready = version > 0 && settings["enabled"] == true && settings["testMode"] != true && count > 0
            val proof = if (ready) query.paymentEvidence(channel, version, currency) else null
            settings + ("readiness" to mapOf("saved" to (version > 0), "currency" to currency,
                "offers" to count, "canOrder" to ready, "verified" to (proof != null), "evidence" to proof))
        }
    }

    fun readiness(): Map<String,Any> {
        val currency = accounts.personalWalletCurrency
        val channels = payments.available().filter { it["testMode"] != true }
        val compatible = channels.filter { currency in (it["currencies"] as Collection<*>) }
        val offers = recharge.offers(admin = false).filter { it.currency == currency }
        val usable = offers.count { offer ->
            compatible.any { offer.supports(it.getValue("channel") as String) }
        }
        val days = 7L
        return mapOf("mailConfigured" to (mail.host.isNotBlank() && mail.from.isNotBlank()),
            "socialSignIns" to query.personalSignIns(), "days" to days,
            "currency" to currency, "channels" to channels.size, "compatibleChannels" to compatible.size,
            "offers" to offers.size, "usableOffers" to usable) + query.channels(Instant.now().minus(days, ChronoUnit.DAYS))
    }
}
