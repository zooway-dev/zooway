package org.zooway.control.config.bootstrap

import org.zooway.control.accounts.store.TeamRepo
import org.zooway.control.billing.wallet.WalletRepo
import org.zooway.control.referral.PersonalSignupManager
import org.zooway.control.referral.ReferralRepo
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration

@Configuration(proxyBeanMethods = false)
internal class IdentityLoginConfiguration {
    @Bean
    fun personalSignupManager(teams: TeamRepo, wallets: WalletRepo, referrals: ReferralRepo,
                              settings: ControlDatabaseSettings) =
        PersonalSignupManager(teams, wallets, referrals, settings.personalWalletCurrency)
}
