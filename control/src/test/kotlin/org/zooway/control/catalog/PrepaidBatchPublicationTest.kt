package org.zooway.control.catalog

import org.zooway.control.PostgresFixture
import org.zooway.control.pricing.*
import org.zooway.control.publishing.IncompleteBatchPublication
import org.zooway.control.publishing.PrepaidBatchPublicationFacade
import java.math.BigDecimal
import java.time.Instant
import java.util.UUID
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

internal class PrepaidBatchPublicationTest {
    @Test
    fun `draft and subsequent releases check the original endpoint and effective team contract`() {
        PostgresFixture.dml().retainingOnFailure { pg ->
            val db = pg.db
            val model = "kimi-k3"
            val endpoint = "kimi-k3-batch"
            val team = UUID.randomUUID()
            db.update("INSERT INTO account_team(id,name) VALUES (?,'prepaid')", team)
            db.update("INSERT INTO billing_wallet(team_id,currency) VALUES (?,'CNY')", team)
            val store = CatalogFixture(db, pg.tx)
            store.items.model(model, CatalogModel(contextWindow = -1, maxOutputTokens = -1))
            val pricing = pricingAdmin(db, pg.tx)
            val releases = PrepaidBatchPublicationFacade(store.publications, store.publicationQuery, PricingQuery(db))
            val draft = CatalogPublication(model, listOf(PublishedEndpoint(model), PublishedEndpoint(endpoint)), active = false)
            store.publications.save(model, draft)
            val full = Rates(BigDecimal.ZERO, BigDecimal.ONE, BigDecimal.TEN)
            pricing.card("ordinary", CardVersion("CNY", full))
            pricing.endpoint(model, "PURCHASE", EndpointVersion(cardId = "ordinary"))
            pricing.card("future-batch", CardVersion("CNY", full, effectiveAt = Instant.now().plusSeconds(3600)))
            pricing.endpoint(endpoint, "PURCHASE", EndpointVersion(cardId = "future-batch"))
            val failed = assertThrows(IncompleteBatchPublication::class.java) { releases.open(team, model, endpoint) }.check
            assertTrue(failed.missingFields.containsAll(listOf("publication.active","team.modelAccess","model.contextWindow","model.maxOutputTokens","sale.rule")))
            assertFalse(failed.enabled)

            db.update("UPDATE catalog_model SET context_window=128000,max_output_tokens=64 WHERE id=?", model)
            db.update("UPDATE catalog_endpoint SET approved_protocols=protocols,validation_status='passed' WHERE id=?", endpoint)
            db.update("UPDATE account_team SET granted_models=ARRAY[?::text] WHERE id=?", model, team)
            store.publications.save(model, draft.copy(active = true))
            pricing.card("batch-buy", CardVersion("CNY", Rates(output = BigDecimal.ZERO)))
            pricing.endpoint(endpoint, "PURCHASE", EndpointVersion(cardId = "batch-buy"))
            pricing.card("net", CardVersion("USD", full))
            pricing.policy(model, PolicyVersion(listOf(QuoteRule("signed", "CONTRACT_NET", "net", tag = "signed"))))
            assertEquals(setOf("sale.rule"),
                releases.preview(team, model, endpoint).missingFields.toSet())
            pricing.team(team, TeamVersion(tags = setOf("signed")))
            pricing.card("batch-buy", CardVersion("CNY", full))
            assertEquals(listOf("sale.currency"), releases.preview(team, model, endpoint).missingFields)
            pricing.card("net", CardVersion("CNY", full.copy(output = null)))
            assertEquals(listOf("sale.rates.output"), releases.preview(team, model, endpoint).missingFields)
            pricing.card("net", CardVersion("CNY", full))
            assertTrue(releases.preview(team, model, endpoint).ready)
            assertFalse(releases.preview(team, model, endpoint).enabled)
            releases.open(team, model, endpoint)
            releases.open(team, model, endpoint)
            assertTrue(releases.preview(team, model, endpoint).enabled)
            assertEquals(listOf(endpoint), db.queryForList(teamBatchEndpoints("?", "?"), String::class.java, team, model))
            releases.close(team, model, endpoint)
            assertFalse(releases.preview(team, model, endpoint).enabled)
        }
    }
}
