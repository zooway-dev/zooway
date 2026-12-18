package org.zooway.control.reporting

import org.zooway.control.PostgresFixture
import org.zooway.control.maintenance.ControlDatabaseConfiguration
import org.zooway.control.config.bootstrap.ControlDatabaseSettings
import org.zooway.control.config.bootstrap.ReadReplicaSettings
import java.util.concurrent.CompletableFuture
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Test
import org.springframework.jdbc.support.JdbcTransactionManager

internal class ReportingDatabaseTest {
    @Test fun `single database reuses the main pool and returns one consistent read only snapshot`() {
        PostgresFixture.open().retainingOnFailure { pg ->
            val primary = ControlDatabaseSettings("", "", "")
            val reporting = ControlDatabaseConfiguration().reportingDatabase(pg.db, pg.tx.transactionManager as JdbcTransactionManager,
                primary, ReadReplicaSettings())
            fun count() = pg.db.queryForObject("SELECT count(*) FROM billing_request WHERE request_id='snapshot-test'", Int::class.java)
            reporting.use {
                assertSame(pg.db, it.jdbc)
                it.snapshot {
                    assertEquals("on", it.jdbc.queryForObject("SHOW transaction_read_only", String::class.java))
                    assertEquals("repeatable read", it.jdbc.queryForObject("SHOW transaction_isolation", String::class.java))
                    assertEquals(0, count())
                    CompletableFuture.runAsync { pg.db.update("INSERT INTO billing_request(request_id,first_seen_at) VALUES ('snapshot-test',now())") }.join()
                    assertEquals(0, count())
                }
            }
            assertEquals(1, count())
        }
    }
}
