package org.zooway.control.audit

import org.zooway.control.PostgresFixture
import org.zooway.control.accounts.AccountFixture
import org.zooway.control.accounts.management.AccountAdministrationService
import org.zooway.control.accounts.operator
import org.zooway.control.api.admin.catalog.ChannelImportController
import org.zooway.control.asTestOperator
import org.zooway.control.billing.WalletFixture
import org.zooway.control.catalog.*
import org.zooway.control.catalog.imports.ChannelImportRequest
import org.zooway.control.pricing.*
import java.math.BigDecimal
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.web.context.request.RequestContextHolder
import org.springframework.web.context.request.ServletRequestAttributes

internal class AggregateOperationAuditTest {
    @Test fun `two prices on each of two hundred imported endpoints cause only one business audit write`() {
        PostgresFixture.open().use { pg ->
            val database = CatalogFixture(pg.db, pg.tx)
            val pricing = pricingAdmin(pg.db, pg.tx)
            database.items.provider("audit-provider", CatalogParty(name = "Audit provider"))
            pricing.card("audit-price", CardVersion("CNY", Rates(output = BigDecimal.ONE)))
            val model = pg.db.queryForObject("SELECT min(id) FROM catalog_model WHERE NOT deleted", String::class.java)!!
            val endpoints = (1..200).map { index ->
                pg.mapper.readTree("""{"kind":"endpoint","id":"audit-endpoint-$index","config":{"modelId":"$model",
                    "providerId":"audit-provider","protocols":["openai-chat"]},"purchaseCardId":"audit-price","saleCardId":"audit-price"}""")
            }
            val importer = ChannelImportController(database.importer(pg.mapper))
            val audit = AuditProbe(pg)
            val route = "/admin/catalog/channel-import"

            val preview = audit.operation(route, "", 2) { importer.importChannels(it, ChannelImportRequest(endpoints)) }
            assertTrue(preview.items.all { it.valid } && !preview.applied, preview.toString())
            val invalid = endpoints.dropLast(1) + listOf(pg.mapper.readTree("""{"kind":"endpoint","id":"invalid","config":{}}"""))
            val rejected = audit.operation(route, "", 2) { importer.importChannels(it, ChannelImportRequest(invalid, false)) }
            assertEquals(199, rejected.items.count { it.valid })
            assertFalse(rejected.applied)
            fun versions() = pg.db.queryForObject(
                "SELECT count(*) FROM pricing_endpoint_version WHERE endpoint_id LIKE 'audit-endpoint-%' AND NOT deleted",
                Int::class.java)
            assertEquals(0, versions())

            val applied = audit.operation(route, "catalog.channels_imported", 3) { importer.importChannels(it, ChannelImportRequest(endpoints, false)) }
            assertTrue(applied.applied, applied.toString())
            assertEquals(400, versions())
            audit.operation("/admin/pricing/endpoints", "pricing.version_published", 3) {
                pricing.endpoint("audit-endpoint-1", "SALE", EndpointVersion(cardId = "audit-price"))
            }
            assertEquals(401, versions())
        }
    }

    @Test fun `creating a prepaid team audits once and an independent wallet edit still audits its own terms`() {
        PostgresFixture.open().use { pg ->
            val wallets = WalletFixture(pg.db, pg.tx, PricingQuery(pg.db))
        val accounts = AccountFixture(pg.db, pg.tx, existingWallets = wallets).administration
            val audit = AuditProbe(pg)
            val team = audit.operation("/admin/accounts/teams", "team.created", 3) {
                accounts.createTeam(AccountAdministrationService.NewTeam("audit-team", "PREPAID", "CNY"), false)
            }
            assertEquals("CNY", wallets.query.view(team.id).currency)
            audit.operation("/admin/billing/wallets/{team}", "wallet.terms_updated", 3) {
                wallets.funding.configure(team.id, null, prepaidReserveMode = "strict")
            }
            assertEquals("strict", pg.db.queryForObject("SELECT prepaid_reserve_mode FROM account_team WHERE id=?", String::class.java, team.id))
        }
    }

    private class AuditProbe(private val pg: PostgresFixture) {
        init {
            // nextval survives rollbacks and savepoints, so preview cannot conceal any attempted audit writes.
            pg.db.execute("CREATE SEQUENCE test_audit_writes")
            pg.db.execute("""CREATE FUNCTION count_test_audit_write() RETURNS trigger LANGUAGE plpgsql AS
                'BEGIN PERFORM nextval(''test_audit_writes''); RETURN NULL; END;'""")
            pg.db.execute("""CREATE TRIGGER count_test_audit_write AFTER INSERT OR UPDATE ON operator_audit
                FOR EACH ROW EXECUTE FUNCTION count_test_audit_write()""")
        }

        private fun writes() = pg.db.queryForObject(
            "SELECT CASE WHEN is_called THEN last_value ELSE 0 END FROM test_audit_writes", Long::class.java)!!

        fun <T> operation(route: String, expectedAction: String, expectedWrites: Long, run: (MockHttpServletRequest) -> T): T {
            val request = MockHttpServletRequest("POST", route).asTestOperator()
            val previous = RequestContextHolder.getRequestAttributes()
            val attributes = ServletRequestAttributes(request)
            RequestContextHolder.setRequestAttributes(attributes)
            return try {
                val before = writes()
                val actor = request.operator()
                val attempt = pg.db.beginOperatorAudit(request, actor.userId, actor.login, route, "")
                val result = run(request)
                pg.db.finishOperatorAudit(attempt, 200)
                assertEquals(expectedWrites, writes() - before)
                assertEquals(expectedAction, pg.db.queryForObject("SELECT action FROM operator_audit WHERE create_time=? AND id=?",
                    String::class.java, attempt.created, attempt.id))
                result
            } finally {
                attributes.requestCompleted()
                RequestContextHolder.setRequestAttributes(previous)
            }
        }
    }
}
