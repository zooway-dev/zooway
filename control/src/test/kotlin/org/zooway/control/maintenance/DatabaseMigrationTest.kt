package org.zooway.control.maintenance

import org.flywaydb.core.Flyway
import org.flywaydb.core.api.exception.FlywayValidateException
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.web.server.ResponseStatusException
import org.zooway.control.PostgresFixture
import org.zooway.control.accounts.management.TeamAdminQuery
import org.zooway.control.accounts.state.operatorDiagnosticTeam
import org.zooway.control.accounts.store.TeamRepo
import org.zooway.control.billing.NativeSettlementTest
import org.zooway.control.diagnostics.EndpointProbeQuery

internal class DatabaseMigrationTest {
    private fun legacySite(pg: PostgresFixture) {
        // Replay the released SQL without the new factory callback. Use local edits as sentinels
        // so reloading a new site's models or settlement defaults cannot pass this test.
        Flyway.configure().dataSource(pg.db.dataSource!!)
            .configuration(mapOf("flyway.postgresql.transactional.lock" to "false"))
            .locations("classpath:db/postgresql").target("1").load().migrate()
        assertEquals(-177378753, pg.db.queryForObject(
            "SELECT checksum FROM flyway_schema_history WHERE version='1' AND success", Int::class.java))
        pg.db.update("INSERT INTO catalog_provider(id,name) VALUES ('old-provider','Local edit')")
        pg.db.update("UPDATE account_team SET granted_models=ARRAY['static-route']")
        pg.db.update("""UPDATE system_config SET value=value || '{"navigationDefaults":{"pins":["cost"]},"prior":true}'
            WHERE config_key='site'""")
    }

    @Test fun unknownV1FailsBeforeV2WithoutChangingHistory() {
        PostgresFixture.open(::legacySite).retainingOnFailure { pg ->
            pg.db.update("UPDATE flyway_schema_history SET checksum=0 WHERE version='1'")
            assertThrows(FlywayValidateException::class.java) { pg.migrate() }
            assertEquals(listOf("1:0"), pg.db.queryForList(
                "SELECT version||':'||checksum FROM flyway_schema_history", String::class.java))
            assertEquals(0, pg.db.queryForObject("""SELECT count(*) FROM information_schema.columns
                WHERE table_schema=current_schema() AND column_name='diagnostic_auto_grant'""", Int::class.java))
        }
    }

    @Test fun upgradeRetainsExistingDataAndRequiresExplicitDiagnosticGrants() {
        PostgresFixture.open(::legacySite).retainingOnFailure { pg ->
            pg.migrate()
            pg.reconnect()
            val id = pg.db.operatorDiagnosticTeam()
            val teams = TeamAdminQuery(pg.db)
            val detail = teams.team(id)
            assertEquals(false, detail["diagnosticAutoGrant"])
            assertEquals(false, teams.teams().single()["diagnosticAutoGrant"])
            assertEquals(listOf("static-route"), detail["effectiveModels"])
            assertEquals("PREPAID", detail["billingMode"])
            assertEquals(false, detail["allowProtocolConversion"])
            assertEquals("Local edit", pg.db.queryForObject("SELECT name FROM catalog_provider", String::class.java))
            assertEquals("cost", pg.db.queryForObject("""SELECT value#>>'{navigationDefaults,pins,0}' FROM system_config
                WHERE config_key='site' AND value->>'prior'='true'""", String::class.java))

            NativeSettlementTest.Account(pg, "openai-chat", emptyMap())
            val endpoint = EndpointProbeQuery(pg.db, pg.tx)
            val revision = pg.db.queryForObject("SELECT revision FROM catalog_global_policy", Long::class.java)!!
            fun trial() = endpoint.trial("ep", revision, false)
            fun refused() = assertEquals(403, assertThrows(ResponseStatusException::class.java) { trial() }.statusCode.value())
            pg.db.update("UPDATE catalog_publication SET open_to_all_teams=true WHERE public_model='public'")
            refused()
            val changes = TeamRepo(pg.db)
            assertEquals(0, changes.setModels(id, emptyList(), emptyList(), exclusions = true))
            assertEquals(1, changes.setModels(id, listOf("public"), listOf("static-route")))
            assertEquals(listOf("public"), teams.team(id)["effectiveModels"])
            assertEquals("public", trial().publicModel)
            pg.db.update("UPDATE catalog_publication SET contract_tags=ARRAY['restricted'] WHERE public_model='public'")
            assertEquals(emptyList<String>(), teams.team(id)["effectiveModels"])
            refused()
            pg.db.update("UPDATE catalog_publication SET active=false WHERE public_model='public'")
            refused()
        }
    }

    @Test fun freshInstallationSeedsAfterV2AndDoesNotReseedOnRestart() {
        PostgresFixture.open().retainingOnFailure { pg ->
            val id = pg.db.operatorDiagnosticTeam()
            val detail = TeamAdminQuery(pg.db).team(id)
            assertEquals(true, detail["diagnosticAutoGrant"])
            assertEquals("POSTPAID", detail["billingMode"])
            assertEquals(false, detail["allowProtocolConversion"])
            assertTrue(pg.db.queryForObject("SELECT bool_and(batch_timeout_release_concurrency) FROM catalog_endpoint",
                Boolean::class.java) == true)
            assertFalse(pg.db.queryForObject("SELECT bool_or(allow_protocol_conversion) FROM account_api_key WHERE diagnostic",
                Boolean::class.java)!!)
            pg.db.update("UPDATE catalog_endpoint SET batch_timeout_release_concurrency=false")
            pg.reconnect()
            assertFalse(pg.db.queryForObject("SELECT bool_or(batch_timeout_release_concurrency) FROM catalog_endpoint",
                Boolean::class.java)!!)
            val tables = setOf("catalog_model", "catalog_publication", "catalog_provider", "catalog_endpoint",
                "catalog_vendor", "account_team", "account_user", "account_api_key")
            assertEquals(tables, pg.db.queryForList("""SELECT table_name FROM information_schema.columns
                WHERE table_schema=current_schema() AND column_name='metadata' AND data_type='jsonb' AND is_nullable='NO'
                    AND column_default='''{}''::jsonb'""", String::class.java).toSet())
            for (table in tables) {
                assertThrows(DataIntegrityViolationException::class.java) {
                    pg.db.update("UPDATE $table SET metadata='[]'::jsonb")
                }
            }
        }
    }
}
