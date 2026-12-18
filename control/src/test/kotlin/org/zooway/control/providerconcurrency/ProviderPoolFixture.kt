package org.zooway.control.providerconcurrency

import org.zooway.control.PostgresFixture
import org.zooway.control.catalog.ModelCatalogRepo

internal fun PostgresFixture.providerPools(limits: ProviderLimitRepo = ProviderLimitRepo(db)) =
    ProviderPoolService(limits, ProviderPoolManager(limits, ModelCatalogRepo(db)))
