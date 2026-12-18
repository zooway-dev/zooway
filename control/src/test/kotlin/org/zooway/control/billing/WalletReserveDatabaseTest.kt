package org.zooway.control.billing

import com.zaxxer.hikari.HikariDataSource
import org.zooway.common.billing.WalletReservation
import org.zooway.control.PostgresFixture
import org.zooway.control.billing.wallet.WalletReserveGate
import org.zooway.control.config.bootstrap.ControlBootstrapConfiguration
import org.zooway.control.config.bootstrap.ControlDatabaseSettings
import org.zooway.control.http.ControlProblem
import org.zooway.control.maintenance.ControlDatabaseConfiguration
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.boot.tomcat.autoconfigure.TomcatServerProperties
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.transaction.support.TransactionTemplate

internal class WalletReserveDatabaseTest {
    @Test fun `blocked wallet uses its own PG connection and lock timeout while a main transaction commits`() {
        PostgresFixture.open().retainingOnFailure { pg ->
            val main = pg.db.dataSource as HikariDataSource
            val config = ControlDatabaseConfiguration()
            val settings = ControlDatabaseSettings("", "", "", walletReserveMaxConcurrent = 1,
                walletReserveLockTimeout = Duration.ofMillis(120))
            val gate = ControlBootstrapConfiguration().walletReserveGate(settings, TomcatServerProperties().apply { threads.max=8 })
            config.controlWriteDataSource(main, settings, gate).use { routed ->
                routed.afterPropertiesSet()
                val jdbc = config.controlJdbc(routed)
                val tx = config.controlTransactions(config.controlTransactionManager(routed))
                jdbc.execute("CREATE TABLE gate_test(id int PRIMARY KEY, observed int NOT NULL)")
                jdbc.update("INSERT INTO gate_test VALUES (1,0),(2,0)")
                assertReserveConnection(jdbc, tx, gate)
                tx.executeWithoutResult {
                    jdbc.update("UPDATE gate_test SET observed=1 WHERE id=1")
                    assertWritesWhileLocked(jdbc, tx, gate)
                }
                assertEquals(2, jdbc.queryForObject("SELECT sum(observed) FROM gate_test", Int::class.java))
                assertNotEquals("control-wallet-reserve", jdbc.queryForObject("SHOW application_name", String::class.java))
            }
        }
    }

    private fun assertReserveConnection(jdbc: JdbcTemplate, tx: TransactionTemplate, gate: WalletReserveGate) {
        val reserve = gate.run {
            tx.execute {
                val pid = jdbc.queryForObject("SELECT pg_backend_pid()", Int::class.java)
                assertEquals(pid, tx.execute { jdbc.queryForObject("SELECT pg_backend_pid()", Int::class.java) })
                assertEquals("120ms", jdbc.queryForObject("SHOW lock_timeout", String::class.java))
                jdbc.queryForObject("SHOW application_name", String::class.java)
            }
        }
        assertEquals("control-wallet-reserve", reserve)
    }

    private fun assertWritesWhileLocked(jdbc: JdbcTemplate, tx: TransactionTemplate, gate: WalletReserveGate) {
        val contender = CompletableFuture.supplyAsync {
            assertThrows(ControlProblem::class.java) {
                gate.run { tx.executeWithoutResult { jdbc.update("UPDATE gate_test SET observed=2 WHERE id=1") } }
            }
        }
        CompletableFuture.runAsync {
            tx.executeWithoutResult { jdbc.update("UPDATE gate_test SET observed=1 WHERE id=2") }
        }.get(2, TimeUnit.SECONDS)
        assertEquals(WalletReservation.BUSY, contender.get(2, TimeUnit.SECONDS).body.properties?.get("code"))
        assertEquals(1L, gate.refusalCount(WalletReserveGate.Refusal.pg_lock_timeout))
    }
}
