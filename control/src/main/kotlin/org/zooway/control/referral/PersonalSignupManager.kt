package org.zooway.control.referral

import org.zooway.control.accounts.store.TeamRepo
import org.zooway.control.billing.wallet.WalletRepo
import java.util.UUID
import org.springframework.transaction.annotation.Transactional

@Transactional
internal class PersonalSignupManager(
    private val teams: TeamRepo,
    private val wallets: WalletRepo,
    private val referrals: ReferralRepo,
    private val walletCurrency: String = "CNY",
) {
    init {
        require(walletCurrency.length == 3 && walletCurrency.all { it in 'A'..'Z' }) {
            "CONTROL_ACCOUNTS_PERSONAL_WALLET_CURRENCY must be a three-letter uppercase currency code"
        }
    }

    fun create(user: UUID, nameHint: String, inviteCode: String?): UUID {
        referrals.bindNew(user, inviteCode)
        val team = teams.createPersonal(user, nameHint)
        wallets.createPersonal(team, walletCurrency)
        referrals.registerPersonal(user, team)
        return team
    }
}
