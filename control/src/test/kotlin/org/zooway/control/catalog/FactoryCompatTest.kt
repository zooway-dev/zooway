package org.zooway.control.catalog

import org.zooway.common.catalog.RuntimeCatalog
import org.zooway.control.PostgresFixture
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

internal class FactoryCompatTest {
    @Test fun `factory conversion is scoped to Beijing Chat and an operator can turn it off before any probe`() {
        PostgresFixture.dml().retainingOnFailure { pg ->
            val factory = CatalogFixture(pg.db, pg.tx)
            val targets = pg.db.queryForList("""SELECT id FROM catalog_endpoint
                WHERE provider_id='bailian-beijing' AND 'openai-chat'=ANY(protocols) ORDER BY id""", String::class.java)
            val changed = pg.db.queryForList("SELECT id FROM catalog_endpoint WHERE compat_transform<>'{}' ORDER BY id", String::class.java)
            assertTrue(targets.isNotEmpty())
            assertEquals(targets, changed)
            val id = requireNotNull(targets.first())
            val report = factory.diagnostics.last(id)
            assertFalse(report.has("cases"))
            assertEquals(listOf("role: developer -> system"), report.path("appliedCompat").path("rewriteRules").values().map { it.asString() })
            assertTrue(report.path("appliedCompat").path("stripFields").isEmpty)
            CatalogOutboundSettings(factory).transform(id, RuntimeCatalog.Compat(emptyList(),emptyList(),false))
            val refreshed = CatalogFixture(pg.db, pg.tx).diagnostics.last(id)
            assertTrue(refreshed.path("appliedCompat").path("rewriteRules").isArray)
            assertTrue(refreshed.path("appliedCompat").path("rewriteRules").isEmpty)
            assertFalse(refreshed.has("probedAt"))
            assertTrue(factory.diagnostics.last(requireNotNull(targets.last())).path("appliedCompat").path("rewriteRules").size()==1)
        }
    }
}
