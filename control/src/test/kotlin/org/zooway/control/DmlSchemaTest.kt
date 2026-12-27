package org.zooway.control

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.Instant
import java.util.UUID

class DmlSchemaTest {
    @Test
    fun `a data fixture refuses migrations and partition work including implicit request history setup`() {
        PostgresFixture.dml().use { pg ->
            assertThrows(IllegalStateException::class.java) { pg.migrate() }
            assertThrows(IllegalStateException::class.java) { pg.reconnect() }
            assertThrows(IllegalStateException::class.java) { pg.prepareLedgerAt(Instant.now()) }
            assertThrows(IllegalStateException::class.java) { pg.requestHistory() }
        }
    }

    @Test
    fun `the next data fixture restores factory rows and sequence state and removes the previous wallet`() {
        val team = UUID.randomUUID()
        val sequence = "SELECT nextval('provider_concurrency_version')"
        val (endpoints, first) = PostgresFixture.dml().use { pg ->
            pg.db.update("INSERT INTO account_team(id,name) VALUES (?, 'temporary')", team)
            pg.db.update("INSERT INTO billing_wallet(team_id,currency,balance) VALUES (?, 'CNY', 1.23)", team)
            val removed = pg.db.update("UPDATE catalog_endpoint SET deleted=true WHERE NOT deleted")
            assertTrue(removed > 0)
            removed to pg.db.queryForObject(sequence, Long::class.java)
        }
        PostgresFixture.dml().use { pg ->
            assertEquals(0, pg.db.queryForObject("SELECT count(*) FROM account_team WHERE id=?", Int::class.java, team))
            assertEquals(0, pg.db.queryForObject("SELECT count(*) FROM billing_wallet WHERE team_id=?", Int::class.java, team))
            assertEquals(endpoints, pg.db.queryForObject("SELECT count(*) FROM catalog_endpoint WHERE NOT deleted", Int::class.java))
            assertEquals(first, pg.db.queryForObject(sequence, Long::class.java))
        }
    }
}
