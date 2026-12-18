package org.zooway.control.config.bootstrap

import org.zooway.control.credentials.ManagedCredentials
import org.zooway.control.accounts.CatalogTokens
import org.zooway.common.credentials.CredentialKeyring
import org.zooway.control.catalog.channel.CatalogChannelManager
import org.zooway.control.catalog.channel.CatalogCredentialService
import org.zooway.control.catalog.CatalogRevisionManager
import org.zooway.control.catalog.ModelCatalogRepo
import org.zooway.control.config.SystemConfigRepo
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.core.env.Environment
import org.springframework.transaction.support.TransactionTemplate

@Configuration(proxyBeanMethods = false)
internal class CatalogConfiguration {
    @Bean fun catalogTokens(env: Environment) = CatalogTokens(token(env, "admin"), token(env, "service"))

    private fun token(env: Environment, role: String): String? = env.getProperty("control.catalog.$role-token")?.takeIf(String::isNotBlank)
        ?: env.getProperty("control.accounts.$role-token")?.takeIf(String::isNotBlank)

    @Bean fun catalogKeyring() = CredentialKeyring.fromEnvironment()
    @Bean fun managedCredentials(config: SystemConfigRepo, keys: CredentialKeyring) = ManagedCredentials(keys, config::registerKey)
    @Bean fun catalogRevisionManager(tx: TransactionTemplate, repo: ModelCatalogRepo) = CatalogRevisionManager(tx, repo)
    @Bean fun catalogCredentialService(repo: ModelCatalogRepo, keys: CredentialKeyring) = CatalogCredentialService(repo, keys)
    @Bean fun catalogChannelManager(repo: ModelCatalogRepo, keys: CredentialKeyring, config: SystemConfigRepo) =
        CatalogChannelManager(repo, keys, config)
}
