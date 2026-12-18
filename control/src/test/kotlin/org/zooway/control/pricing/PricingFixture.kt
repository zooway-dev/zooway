package org.zooway.control.pricing

import org.zooway.control.audit.OperatorAuditRepo
import org.zooway.control.catalog.ModelCatalogRepo
import org.zooway.control.pricing.admin.PricingAdminManager
import org.zooway.control.pricing.admin.PricingAdminQuery
import org.zooway.control.pricing.admin.PricingAdminService
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.transaction.support.TransactionTemplate

internal fun pricingAdminManager(db: JdbcTemplate, tx: TransactionTemplate) =
    PricingAdminManager(tx, PriceRepo(db), ModelCatalogRepo(db), OperatorAuditRepo(db))

internal fun pricingAdmin(db: JdbcTemplate, tx: TransactionTemplate) =
    PricingAdminService(pricingAdminManager(db, tx), PricingQuery(db), PricingAdminQuery(db))
