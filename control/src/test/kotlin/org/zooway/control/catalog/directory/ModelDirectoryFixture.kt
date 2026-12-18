package org.zooway.control.catalog.directory

import org.zooway.control.catalog.runtime.ModelDirectoryFacade
import org.zooway.control.catalog.runtime.ModelDirectoryQuery
import org.zooway.control.pricing.PricingQuery
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.transaction.support.TransactionTemplate

internal fun ModelDirectory(db: JdbcTemplate, tx: TransactionTemplate, pricing: PricingQuery) =
    ModelDirectoryFacade(ModelDirectoryQuery(db, tx), pricing)
