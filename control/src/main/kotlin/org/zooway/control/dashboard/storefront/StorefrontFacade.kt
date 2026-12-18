package org.zooway.control.dashboard.storefront

import org.zooway.control.commerce.RechargeService
import org.zooway.control.config.SignupMailSettings
import org.zooway.control.config.bootstrap.ControlDatabaseSettings
import org.zooway.control.payments.channel.PaymentChannelService
import java.time.Instant
import java.time.temporal.ChronoUnit
import org.springframework.stereotype.Component

@Component
internal class StorefrontFacade(private val query: StorefrontQuery, private val mail: SignupMailSettings,
                                 private val payments: PaymentChannelService, private val recharge: RechargeService,
                                 private val accounts: ControlDatabaseSettings) {
    fun readiness(): Map<String,Any> {
        val currency = accounts.personalWalletCurrency
        val channels = payments.available().filter { it["testMode"] != true }
        val compatible = channels.filter { currency in (it["currencies"] as Collection<*>) }
        val offers = recharge.offers(admin = false).filter { it.currency == currency }
        val usable = offers.count { offer ->
            compatible.any { it["channel"] != "creem" || offer.creemProductId.isNotBlank() }
        }
        val days = 7L
        return mapOf("mailConfigured" to (mail.host.isNotBlank() && mail.from.isNotBlank()),
            "socialSignIns" to query.personalSignIns(), "days" to days,
            "currency" to currency, "channels" to channels.size, "compatibleChannels" to compatible.size,
            "offers" to offers.size, "usableOffers" to usable) + query.channels(Instant.now().minus(days, ChronoUnit.DAYS))
    }
}
