package org.zooway.control.accounts

import org.zooway.control.accounts.access.GatewayAccessQuery
import org.zooway.control.accounts.access.GatewayAccessService
import org.zooway.control.accounts.auth.AccountCredentialsService
import org.zooway.control.accounts.auth.PasswordHashClient
import org.zooway.control.accounts.auth.SessionManager
import org.zooway.control.accounts.auth.SessionQuery
import org.zooway.control.accounts.idp.IdentityBindingManager
import org.zooway.control.accounts.idp.IdentityNetworkClient
import org.zooway.control.accounts.idp.IdentityProviderManager
import org.zooway.control.accounts.idp.IdentityProviderQuery
import org.zooway.control.accounts.idp.IdentityProviderRepo
import org.zooway.control.accounts.idp.IdentityProviderService
import org.zooway.control.accounts.idp.ProviderLoginService
import org.zooway.control.accounts.keys.PortalKeyManager
import org.zooway.control.accounts.keys.PortalKeyQuery
import org.zooway.control.accounts.keys.PortalKeyService
import org.zooway.control.accounts.keys.UserKeyImpactQuery
import org.zooway.control.accounts.management.AccountAdministrationManager
import org.zooway.control.accounts.management.AccountAdministrationService
import org.zooway.control.accounts.management.OperatorImportService
import org.zooway.control.accounts.management.OrganizationImportService
import org.zooway.control.accounts.management.OrganizationTeamManager
import org.zooway.control.accounts.management.OrganizationTeamQuery
import org.zooway.control.accounts.management.TeamAdminQuery
import org.zooway.control.accounts.management.TeamMembershipManager
import org.zooway.control.accounts.operator.OperatorAccountManager
import org.zooway.control.accounts.operator.OperatorAccountService
import org.zooway.control.accounts.operator.OperatorQuery
import org.zooway.control.accounts.portal.AccountProfileManager
import org.zooway.control.accounts.portal.AccountProfileQuery
import org.zooway.control.accounts.portal.AccountProfileService
import org.zooway.control.accounts.recovery.UserLifecycleManager
import org.zooway.control.accounts.recovery.UserLifecycleService
import org.zooway.control.accounts.recovery.UserProfileQuery
import org.zooway.control.accounts.state.OperatorSystemQuery
import org.zooway.control.accounts.state.OperatorSystemRepo
import org.zooway.control.accounts.store.AccountQuery
import org.zooway.control.accounts.store.AccountRepo
import org.zooway.control.accounts.store.OperatorAccountRepo
import org.zooway.control.accounts.store.PortalKeyRepo
import org.zooway.control.accounts.store.TeamRepo
import org.zooway.control.accounts.teams.TeamEligibilityQuery
import org.zooway.control.audit.OperatorAuditRepo
import org.zooway.control.billing.WalletFixture
import org.zooway.control.config.SystemConfigRepo
import org.zooway.control.config.bootstrap.ControlDatabaseSettings
import org.zooway.control.pricing.lookup.EndpointCostsQuery
import org.zooway.control.pricing.preview.PricingPreviewFacade
import org.zooway.control.pricing.preview.PricingPreviewQuery
import org.zooway.control.credentials.ManagedCredentials
import org.zooway.control.pricing.PricingQuery
import org.springframework.core.env.Environment
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.transaction.support.TransactionTemplate

/** Assemble the same synchronous collaborators against one test connection pool and transaction manager. */
internal class AccountFixture(
    private val db: JdbcTemplate,
    private val tx: TransactionTemplate,
    val passwords: PasswordHashClient = PasswordHashClient(),
    private val existingWallets: WalletFixture? = null,
) {
    val audit = OperatorAuditRepo(db)
    val system = OperatorSystemQuery(db)
    val systemRepo = OperatorSystemRepo(db)
    val accounts = AccountRepo(db)
    val operators = OperatorAccountRepo(db)
    val teams = TeamRepo(db)
    val keys = PortalKeyRepo(db)
    val memberships = TeamMembershipManager(teams, accounts, keys)
    val sessionManager = SessionManager(tx, accounts, operators, audit)
    private val sessions = SessionQuery(db)
    private val config = SystemConfigRepo(db)

    fun credentials(env: Environment) = AccountCredentialsService(env, sessions, sessionManager, passwords, config)

    val providers = IdentityProviderQuery(db)
    val providerRepo = IdentityProviderRepo(db)
    val bindings = IdentityBindingManager(providerRepo, accounts)
    val providerManager = IdentityProviderManager(systemRepo, providerRepo, audit)
    val providerService = IdentityProviderService(providers, providerRepo, providerManager)

    fun providerLogins(network: IdentityNetworkClient, credentials: ManagedCredentials? = null) =
        ProviderLoginService(providers, providerRepo, providerManager, TeamEligibilityQuery(db), network.endpoints, credentials)

    val keyManager = PortalKeyManager(keys, teams, accounts, audit)
    val portalKeys = PortalKeyService(keyManager, PortalKeyQuery(db), sessions)
    val gatewayAccess by lazy { GatewayAccessService(GatewayAccessQuery(db, tx), accounts, config) }
    val profile = AccountProfileService(AccountProfileManager(accounts, teams, audit), AccountProfileQuery(db))

    val operatorQuery = OperatorQuery(db)
    val operatorManager = OperatorAccountManager(tx, systemRepo, accounts, operators, teams, keys, audit)
    val operatorAccounts = OperatorAccountService(passwords, operatorManager, system, AccountQuery(db), operatorQuery)
    val operatorImport = OperatorImportService(operatorManager, passwords, providers, bindings, system, AccountQuery(db),
        operatorQuery, accounts, operators, audit)
    val lifecycleManager = UserLifecycleManager(tx, systemRepo, accounts, operators, keys, audit)
    val lifecycle = UserLifecycleService(lifecycleManager, UserProfileQuery(db), operatorQuery, UserKeyImpactQuery(db))

    val wallets by lazy { existingWallets ?: WalletFixture(db, tx, PricingQuery(db)) }
    val pricingPreview by lazy {
        PricingPreviewFacade(PricingPreviewQuery(db, tx, ControlDatabaseSettings("", "", "")), PricingQuery(db), EndpointCostsQuery(db))
    }
    val administrationManager by lazy { AccountAdministrationManager(tx, accounts, teams, wallets.repo, audit, systemRepo, config) }
    val administration by lazy {
        AccountAdministrationService(passwords, administrationManager, memberships, TeamAdminQuery(db), system)
    }
    val teamQuery = OrganizationTeamQuery(db)
    val teamChanges by lazy { OrganizationTeamManager(teams, wallets.repo, tx, audit) }
    val organizationImport by lazy {
        OrganizationImportService(administrationManager, accounts, passwords, teamQuery, teamChanges, memberships,
            providers, bindings, system)
    }
}
