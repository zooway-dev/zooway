package org.zooway.control.catalog

import org.zooway.control.catalog.channel.CatalogAdminQuery
import org.zooway.control.catalog.channel.CatalogChannelManager
import org.zooway.control.catalog.channel.CatalogCredentialService
import org.zooway.control.catalog.channel.CatalogItemService
import org.zooway.control.catalog.channel.EndpointDiagnosticService
import org.zooway.control.catalog.imports.ChannelImportQuery
import org.zooway.control.catalog.imports.ChannelImportService
import org.zooway.control.catalog.policy.CatalogOutboundService
import org.zooway.control.catalog.policy.CatalogRetryService
import org.zooway.control.catalog.policy.SystemPromptPrefixService
import org.zooway.control.catalog.runtime.RuntimeCatalogFacade
import org.zooway.control.catalog.runtime.RuntimeCatalogQuery
import org.zooway.common.credentials.CredentialKeyring
import org.zooway.control.accounts.CatalogTokens
import org.zooway.control.api.admin.catalog.CatalogAdminController
import org.zooway.control.config.SystemConfigRepo
import org.zooway.control.pricing.PricingQuery
import org.zooway.control.pricing.pricingAdminManager
import org.zooway.control.publishing.PublicationQuery
import org.zooway.control.publishing.PublicationRepo
import org.zooway.control.publishing.PublicationService
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.transaction.support.TransactionTemplate
import tools.jackson.databind.ObjectMapper

/** Each instance wires a Control replica to the test database with its own keyring and snapshot checks. */
internal class CatalogFixture(
    val db: JdbcTemplate, private val tx: TransactionTemplate, keys: CredentialKeyring = CredentialKeyring.fromEnvironment(),
) {
    val repo = ModelCatalogRepo(db)
    val revisions = CatalogRevisionManager(tx, repo)
    private val channels = CatalogChannelManager(repo, keys, SystemConfigRepo(db))
    val listings = CatalogAdminQuery(db, tx)
    val items = CatalogItemService(revisions, channels, repo, listings)
    val publicationQuery = PublicationQuery(db, tx)
    val publications = PublicationService(revisions, PublicationRepo(db), publicationQuery)
    val runtimeQuery = RuntimeCatalogQuery(db, tx)
    val diagnostics = EndpointDiagnosticService(revisions, repo)
    val runtime = RuntimeCatalogFacade(runtimeQuery, CatalogCredentialService(repo, keys), diagnostics)
    val retry = CatalogRetryService(runtimeQuery, revisions, repo)

    fun admin(tokens: CatalogTokens) = CatalogAdminController(tokens, items, listings, publications)

    fun importer(mapper: ObjectMapper) =
        ChannelImportService(revisions, channels, ChannelImportQuery(db), repo, pricingAdminManager(db, tx), PricingQuery(db), mapper)
}

// Other domains' fixtures keep their existing constructor calls while using the same production services.
internal typealias CatalogDatabase = CatalogFixture
internal fun CatalogAdministration(fixture: CatalogFixture) = fixture
internal fun CatalogRetryPolicies(fixture: CatalogFixture) = fixture.retry
internal fun CatalogOutboundSettings(fixture: CatalogFixture) =
    CatalogOutboundService(fixture.runtimeQuery, fixture.revisions, fixture.repo)
internal fun SystemPromptPrefixes(fixture: CatalogFixture) =
    SystemPromptPrefixService(fixture.runtimeQuery, fixture.revisions, fixture.repo)
internal fun EndpointDiagnostics(fixture: CatalogFixture) = fixture.diagnostics
