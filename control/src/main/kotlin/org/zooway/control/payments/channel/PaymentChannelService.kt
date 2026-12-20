package org.zooway.control.payments.channel

import org.zooway.common.i18n.uiText
import org.zooway.common.access.EPAY_NOTIFY
import org.zooway.control.credentials.ManagedCredentials
import org.zooway.control.http.badInput
import java.math.BigDecimal
import java.util.HexFormat
import java.util.UUID
import org.zooway.control.config.PaymentCheckoutSettings
import org.springframework.stereotype.Service

@Service
internal class PaymentChannelService(private val repo: PaymentChannelRepo, private val manager: PaymentChannelManager,
                                    private val keys: ManagedCredentials, private val hosted: CheckoutClient,
                                    private val deployment: PaymentCheckoutSettings) {
    fun available(): List<Map<String,Any>> = paymentChannels.mapNotNull { channel ->
        val settings = repo.latest(channel).settings
        if (settings.enabled && (channel != "creem" || !settings.testMode || deployment.allowTestSettlement)) mapOf("channel" to channel, "currencies" to settings.currencies, "payTypes" to settings.payTypes, "testMode" to settings.testMode) else null
    }

    fun get(channel: String): Map<String,Any> = public(channel, repo.latest(channelName(channel)))

    fun save(channel: String, input: PaymentChannelInput): Map<String,Any> = public(channel, manager.save(channel, input))

    private fun public(channel: String, stored: ChannelVersion): Map<String,Any> = with(stored.settings) {
        mapOf("channel" to channel, "version" to stored.version, "enabled" to enabled, "publicBaseUrl" to publicBaseUrl,
            "testMode" to testMode, "allowedRedirectOrigins" to allowedRedirectOrigins, "gatewayUrl" to gatewayUrl, "pid" to pid,
            "payTypes" to payTypes, "currencies" to currencies, "credentials" to credentials.mapValues { (_,value) ->
                mapOf("configured" to true, "mask" to value.mask, "version" to value.version)
            })
    }

    fun prepare(channel: String, orderId: UUID, currency: String, amount: BigDecimal, payType: String?,
                successUrl: String?, cancelUrl: String?, productId: String = "", customerEmail: String = ""): CheckoutRequest {
        val selected = repo.latest(channelName(channel))
        val settings = selected.settings
        if (!settings.enabled || currency !in settings.currencies) badInput(uiText("payment.unavailable"))
        PaymentAmounts.minor(amount, currency)
        val type = payType ?: settings.payTypes.firstOrNull().orEmpty()
        if (channel == "epay" && type !in settings.payTypes || channel != "epay" && !payType.isNullOrEmpty())
            badInput(uiText("payment.method"))
        if (channel == "creem" && settings.testMode && !deployment.allowTestSettlement) badInput(uiText("payment.creemTest"))
        if (channel == "creem" && !creemId(productId, "prod_")) badInput(uiText("payment.creemProduct"))
        if (channel == "creem" && cancelUrl != null) badInput(uiText("payment.success"))
        val success = checkoutRedirect(successUrl, settings)
        if (channel == "epay" && '&' in success) badInput(uiText("payment.epayReturn"))
        return CheckoutRequest(channel, selected.version, settings, orderId, currency, amount, type, success, checkoutRedirect(cancelUrl, settings), productId, customerEmail)
    }

    fun checkoutSession(request: CheckoutRequest): CheckoutSession {
        val settings = request.settings
        if (request.channel == "stripe") return hosted.stripe(request, open("stripe", "secretKey", settings))
        if (request.channel == "creem") return hosted.creem(request, open("creem", "apiKey", settings))
        val fields = linkedMapOf("pid" to settings.pid, "type" to request.payType, "out_trade_no" to request.orderId.toString(),
            "notify_url" to settings.publicBaseUrl + EPAY_NOTIFY, "return_url" to request.success, "name" to uiText("payment.item"),
            "money" to request.amount.setScale(2).toPlainString(), "sign_type" to "MD5")
        fields["sign"] = HexFormat.of().formatHex(epaySignature(fields, open("epay","merchantKey",settings)))
        return CheckoutSession("", settings.gatewayUrl + "?" + paymentForm(fields))
    }

    private fun open(channel: String, name: String, settings: PaymentChannel): String {
        val credential = settings.credentials[name] ?: badInput(uiText("payment.missing"))
        return keys.open("payment_channel", "$channel:$name", credential)
    }
}
