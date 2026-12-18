package org.zooway.control.maintenance

import org.zooway.control.catalog.FactoryCatalog
import org.zooway.control.catalog.ModelCatalogRepo
import org.zooway.control.publishing.PublicationRepo
import org.flywaydb.core.api.callback.Callback
import org.flywaydb.core.api.callback.Context
import org.flywaydb.core.api.callback.Event
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.SingleConnectionDataSource

/** Both repositories insert on Flyway's connection, within the transaction that created V1. */
internal object FactoryCatalogManager : Callback {
    override fun getCallbackName() = "factoryCatalog"
    override fun supports(event: Event, context: Context?) = event == Event.AFTER_EACH_MIGRATE
    override fun canHandleInTransaction(event: Event, context: Context) = true

    override fun handle(event: Event, context: Context) {
        if (context.migrationInfo?.version?.version != "1") return
        val seed = FactoryCatalog.load()
        val db = JdbcTemplate(SingleConnectionDataSource(context.connection, true))
        ModelCatalogRepo(db).seedFactory(seed)
        PublicationRepo(db).seedFactory(seed)
    }
}
