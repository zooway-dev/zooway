package org.zooway.control.customerrate

import org.zooway.control.PostgresFixture

internal fun PostgresFixture.customerRateService(clock: (() -> Long)? = null): CustomerRateService {
    val rates = CustomerRateRepo(db)
    val manager = if (clock == null) CustomerRateManager(rates, tx, mapper) else object : CustomerRateManager(rates, tx, mapper) {
        override fun nowMs() = clock()
    }
    return CustomerRateService(manager, TokenWindowQuery(db))
}
