package org.zooway.control.payments.channel

import org.zooway.common.i18n.uiText
import org.zooway.control.credentials.StoredCredential
import org.zooway.control.http.badInput
import java.math.BigDecimal
import java.net.URI
import java.util.Locale
import java.util.UUID

/** All values in this stored snapshot may be reused by a verified late callback. */
internal data class PaymentChannel(
    val enabled: Boolean = false,
    val publicBaseUrl: String = "",
    val allowedRedirectOrigins: List<String> = emptyList(),
    val gatewayUrl: String = "",
    val pid: String = "",
    val payTypes: List<String> = emptyList(),
    val currencies: List<String> = emptyList(),
    val credentials: Map<String, StoredCredential> = emptyMap(),
    val testMode: Boolean = false,
)

internal class PaymentChannelInput(
    val enabled: Boolean? = null, val publicBaseUrl: String? = null,
    val allowedRedirectOrigins: List<String>? = null, val gatewayUrl: String? = null,
    val pid: String? = null, val payTypes: List<String>? = null, val currencies: List<String>? = null,
    val merchantKey: String? = null, val secretKey: String? = null, val webhookSecret: String? = null,
    val clearCredentials: Set<String> = emptySet(),
    val testMode: Boolean? = null, val apiKey: String? = null,
)

internal data class ChannelVersion(val version: Long, val settings: PaymentChannel)

internal class CheckoutRequest(val channel: String, val channelVersion: Long, val settings: PaymentChannel,
                               val orderId: UUID, val currency: String, val amount: BigDecimal,
                               val payType: String, val success: String, val cancel: String,
                               val productId: String = "", val customerEmail: String = "")

internal data class CheckoutSession(val id: String, val url: String)

internal data class PaymentReceipt(val orderId: UUID, val channelVersion: Long, val currency: String,
                                   val amount: BigDecimal, val trade: String, val outcome: String,
                                   val productId: String = "", val sessionId: String = "",
                                   val grossMinor: Long = -1, val taxMinor: Long = -1)

internal val paymentChannels = listOf("epay","stripe","creem")

internal fun channelName(channel: String): String = channel.takeIf { it in paymentChannels }
    ?: badInput(uiText("payment.channels"))

internal fun httpsUrl(value: String): URI {
    if (value.length !in 1..2048 || value.any { it <= ' ' || it == '\\' || it.isISOControl() }) badInput(uiText("payment.url"))
    val uri = try { URI(value) } catch (_: Exception) { badInput(uiText("payment.url")) }
    if (uri.scheme != "https" || uri.host.isNullOrBlank() || uri.rawUserInfo != null ||
        (uri.port != -1 && uri.port !in 1..65535)) badInput(uiText("payment.noUser"))
    return uri
}

private fun origin(uri: URI): String =
    "https://" + uri.host.lowercase(Locale.ROOT) + (if (uri.port in setOf(-1,443)) "" else ":${uri.port}")

internal fun paymentOrigin(value: String): String {
    val uri = httpsUrl(value)
    if (uri.rawPath !in setOf("", "/") || uri.rawQuery != null || uri.rawFragment != null)
        badInput(uiText("payment.origin"))
    return origin(uri)
}

internal fun checkoutRedirect(value: String?, settings: PaymentChannel): String {
    val target = value ?: settings.publicBaseUrl + "/"
    val uri = httpsUrl(target)
    if (origin(uri) != settings.publicBaseUrl && origin(uri) !in settings.allowedRedirectOrigins)
        badInput(uiText("payment.redirect"))
    return uri.toASCIIString()
}

internal object PaymentAmounts {
    // Supported presentment currencies. Stripe processes IDR charges with two decimal places.
    private val scales = mapOf("CNY" to 2, "USD" to 2, "EUR" to 2, "GBP" to 2, "HKD" to 2,
        "SGD" to 2, "AUD" to 2, "CAD" to 2, "TWD" to 2, "IDR" to 2, "JPY" to 0, "KRW" to 0, "VND" to 0)

    fun scale(currency: String): Int = scales[currency] ?: badInput(uiText("payment.currency"))

    fun minor(amount: BigDecimal, currency: String): Long {
        if (amount.signum() <= 0 || amount.precision() > 40 || amount.scale() !in -20..32) badInput(uiText("payment.amount"))
        return try { amount.movePointRight(scale(currency)).longValueExact() }
        catch (_: ArithmeticException) { badInput(uiText("payment.unit")) }
    }
}
