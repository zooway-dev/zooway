package org.zooway.control.billing.wallet

import org.zooway.control.billing.requireFinancialWrites
import org.zooway.control.http.badInput
import java.math.BigDecimal
import java.util.UUID
import org.springframework.stereotype.Service

@Service
internal class WalletFundingService(private val manager: WalletManager, private val query: WalletQuery) {
    fun view(team: UUID) = query.view(team)

    fun configure(team: UUID, mode: String?, currency: String? = null, creditLimit: BigDecimal? = null,
                  prepaidReserveMode: String? = null, newTeam: Boolean = false) =
        manager.configure(team, mode, currency, creditLimit, prepaidReserveMode, newTeam)

    fun fund(team: UUID, entry: UUID, input: WalletFunding, actor: UUID) = bookFunding(team, "funding", entry, input, actor)

    fun creditReceipt(team: UUID, reference: UUID, input: WalletFunding, actor: UUID) {
        requireFinancialWrites()
        val reason = walletReason(input.reason)
        if (input.amount.signum() <= 0 || input.amount.scale()>36 || input.amount.precision()-input.amount.scale()>30)
            badInput("Invalid receipt amount")
        manager.creditReceipt(team, reference, input, actor, reason)
    }

    fun redeem(team: UUID, voucher: UUID, input: WalletFunding) = bookFunding(team, "redemption", voucher, input)

    private fun bookFunding(team: UUID, kind: String, entry: UUID, input: WalletFunding, actor: UUID? = null) {
        requireFinancialWrites()
        val reason = walletReason(input.reason)
        val amount = input.amount.stripTrailingZeros()
        if (amount.signum() == 0 || amount.scale() > 36 || amount.precision().toLong() - amount.scale() > 30) {
            badInput("Expected a nonzero wallet amount with up to 30 integer and 36 fractional digits")
        }
        manager.bookFunding(team, kind, entry, input, actor, reason, amount)
    }
}
