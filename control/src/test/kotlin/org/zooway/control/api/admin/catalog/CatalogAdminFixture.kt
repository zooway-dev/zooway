package org.zooway.control.api.admin.catalog

import org.zooway.control.accounts.CatalogTokens
import org.zooway.control.catalog.CatalogFixture

internal fun CatalogAdminController(tokens: CatalogTokens, fixture: CatalogFixture) = fixture.admin(tokens)
