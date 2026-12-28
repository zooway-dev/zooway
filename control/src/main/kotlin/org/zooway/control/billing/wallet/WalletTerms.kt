package org.zooway.control.billing.wallet

import com.fasterxml.jackson.annotation.JsonInclude
import org.zooway.common.billing.WalletReservation
import org.zooway.common.billing.estimateChatInputTokens
import org.zooway.control.http.badInput
import java.math.BigDecimal
import org.springframework.http.HttpStatus
import org.springframework.web.server.ResponseStatusException

internal data class WalletTerms(val billingMode: String? = null, val currency: String? = null, val creditLimit: BigDecimal? = null,
                               val prepaidReserveMode: String? = null)

internal data class WalletDecision(val reason: String)

internal data class WalletFunding(val currency: String, val amount: BigDecimal, val reason: String)

internal data class WalletView(val billingMode: String, val currency: String?, val balance: BigDecimal?,
                              val reserved: BigDecimal?, val available: BigDecimal?, val creditLimit: BigDecimal? = null,
                              val creditCurrency: String? = null, val creditUsed: BigDecimal? = null, val prepaidReserveMode: String = "inherit",
                              @get:JsonInclude(JsonInclude.Include.NON_NULL) val previousCreditLimit: String? = null) {
    val prepaid: Boolean get() = billingMode == "PREPAID"
    fun forDisplay() = if (!prepaid && creditLimit == null) copy(creditLimit = BigDecimal.ONE.negate()) else this
}

internal class WalletFundsUnavailable : ResponseStatusException(HttpStatus.PAYMENT_REQUIRED, "Insufficient available wallet balance")

/** A replay may reuse a short hold only if its estimated input still fits. */
internal inline fun coversChatInput(input: WalletReservation.Request, maxInput: Long?, contextWindow: (String) -> Long?): Boolean {
    if (maxInput == null || maxInput <= 0) return false
    if (estimateChatInputTokens(input.bodyBytes(), Long.MAX_VALUE) <= maxInput) return true
    // A mixed quote always has byte evidence. Replays must fit the original grant, even after a model edit.
    if (input.catalogRevision() != null) return false
    // Legacy full-window holds also cover provider-expanded input, but every permitted target must fit.
    return input.endpointIds().isNotEmpty() && input.endpointIds().all { (contextWindow(it) ?: return false) in 1L..maxInput }
}

internal fun walletReason(value: String): String = value.trim().also {
    if (it.length !in 1..1000) badInput("A wallet entry requires a reason of at most 1000 characters")
}
