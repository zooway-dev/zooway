package org.zooway.control.maintenance

import org.zooway.control.accounts.state.operatorDiagnosticTeam
import org.zooway.control.accounts.state.OperatorSystemRepo
import org.zooway.control.accounts.store.TeamRepo
import org.zooway.control.catalog.FactoryCatalog
import org.zooway.control.catalog.ModelCatalogRepo
import org.zooway.control.publishing.PublicationRepo
import org.flywaydb.core.api.callback.Callback
import org.flywaydb.core.api.callback.Context
import org.flywaydb.core.api.callback.Event
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.SingleConnectionDataSource

/** One instance per grouped migrate(). Upgrading an installed V1 never runs its callback. */
internal class FactoryCatalogManager : Callback {
    private var freshInstall = false

    override fun getCallbackName() = "factoryCatalog"
    override fun supports(event: Event, context: Context?) = event == Event.AFTER_EACH_MIGRATE
    override fun canHandleInTransaction(event: Event, context: Context) = true

    override fun handle(event: Event, context: Context) {
        when (context.migrationInfo?.version?.version) {
            "1" -> freshInstall = true
            "2" -> if (freshInstall) install(context)
        }
    }

    private fun install(context: Context) {
        val seed = FactoryCatalog.load()
        val db = JdbcTemplate(SingleConnectionDataSource(context.connection, true))
        OperatorSystemRepo(db).enableFactoryDiagnosticAccess()
        TeamRepo(db).seedDiagnosticBilling(db.operatorDiagnosticTeam())
        ModelCatalogRepo(db).seedFactory(seed)
        PublicationRepo(db).seedFactory(seed)
    }
}
