package org.zooway.control.directory.sync

import org.zooway.control.accounts.idp.IdentityProviderQuery
import org.zooway.control.accounts.idp.LdapLoginClient
import org.zooway.control.accounts.idp.LoginProvider
import org.zooway.control.accounts.idp.checkSecretReference
import org.zooway.control.directory.DirectorySnapshot
import org.zooway.control.directory.DirectorySource
import org.zooway.control.directory.connector.LdapDirectoryClient
import org.zooway.control.directory.connector.validateLdapSyncConfig
import org.zooway.control.directory.directoryFailure
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.stereotype.Service

@Service
internal class LdapDirectoryService(
    private val login: LdapLoginClient,
    private val client: LdapDirectoryClient,
    private val providerById: (String) -> LoginProvider?,
) {
    @Autowired
    constructor(login: LdapLoginClient, client: LdapDirectoryClient, providers: IdentityProviderQuery) :
        this(login, client, providers::provider)

    fun read(source: DirectorySource, onPage: () -> Unit = {}): DirectorySnapshot {
        val provider = providerById(source.providerId)
        if (source.kind != "ldap" || provider == null || !provider.enabled || provider.kind != "ldap" ||
            provider.version != source.providerVersion) directoryFailure("The configured LDAP provider has changed or is unavailable.")
        val options = validateLdapSyncConfig(source.config)
        val bind = if (source.secretEnv.isEmpty()) provider else {
            checkSecretReference(source.secretEnv)
            provider.copy(secretEnv = source.secretEnv)
        }
        return login.withService(bind) { session -> client.read(session, options, onPage) }
    }
}
