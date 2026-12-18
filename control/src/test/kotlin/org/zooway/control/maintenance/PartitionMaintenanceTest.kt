package org.zooway.control.maintenance

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import org.zooway.control.PostgresFixture
import org.zooway.control.config.DeploymentTime
import org.zooway.control.config.BillingEvidenceRetention
import org.zooway.control.config.InferenceRetention
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import org.springframework.dao.DataAccessException
import java.sql.SQLException
import java.time.LocalDate
import java.time.Duration
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

internal class PartitionMaintenanceTest {
    private fun month(parent: String, date: LocalDate) = parent + "_m_" + date.format(DateTimeFormatter.ofPattern("uuuuMM"))
    private fun PostgresFixture.attached(parent: String, child: String) = db.queryForObject("""SELECT EXISTS(SELECT FROM pg_inherits
        WHERE inhparent=?::regclass AND inhrelid=to_regclass(?))""", Boolean::class.java, parent, child) == true

    @Test fun `locked run detail and competing Control defer only retirement then the next round drops the old month`() {
        PostgresFixture.open().retainingOnFailure { pg ->
            val maintenance = pg.partitions()
            val today = LocalDate.now(ZoneOffset.UTC).withDayOfMonth(1).plusMonths(1)
            val parent = "directory_sync_run"
            val oldest = today.minusMonths(13)
            val other = today.minusMonths(12)
            for (date in listOf(oldest, other)) pg.db.queryForList("SELECT prepare_history_month(?,?::date)", parent, date)
            val oldChild = month(parent, oldest)
            val future = today.plusMonths(2)
            // V1 already prepares two months beyond the real current month. This horizon really requires CREATE.
            for (family in listOf(parent, "operator_audit")) assertFalse(pg.attached(family, month(family, future)))
            val logger = LoggerFactory.getLogger(PartitionMaintenance::class.java) as Logger
            val logs = ListAppender<ILoggingEvent>().apply { start() }
            logger.addAppender(logs)
            fun deferred() = logs.list.count { it.level == Level.WARN && it.formattedMessage.contains("target=$oldChild sqlState=55P03") }
            try {
                pg.tx.executeWithoutResult { holder ->
                    // ONLY the old child: locking the parent would also prevent CREATE TABLE ... PARTITION OF.
                    pg.db.execute("LOCK TABLE ONLY $oldChild IN ACCESS SHARE MODE")
                    val start = System.nanoTime()
                    maintenance.auditMonths(today)
                    assertTrue(System.nanoTime() - start >= TimeUnit.SECONDS.toNanos(1))
                    assertEquals(1, deferred())
                    for (family in listOf(parent, "operator_audit")) assertTrue(pg.attached(family, month(family, future)))
                    assertTrue(pg.attached(parent, oldChild))
                    assertFalse(pg.attached(parent, month(parent, other)))
                    holder.setRollbackOnly()
                }
                assertTrue(pg.attached(parent, month(parent, future)))
                pg.tx.executeWithoutResult {
                    pg.db.queryForList("SELECT pg_advisory_xact_lock(?::regclass::oid::bigint)", parent)
                    maintenance.auditMonths(today)
                    assertEquals(2, deferred())
                    assertTrue(pg.attached(parent, oldChild))
                }
                maintenance.auditMonths(today)
                assertFalse(pg.attached(parent, oldChild))
                assertEquals(2, deferred())
            } finally {
                logger.detachAppender(logs)
                logs.stop()
            }
        }
    }

    @Test fun `preparation lock timeout can defer a future month but a missing current month fails startup`() {
        PostgresFixture.open().retainingOnFailure { pg ->
            val maintenance = pg.partitions()
            val next = LocalDate.now(ZoneOffset.UTC).withDayOfMonth(1).plusMonths(1)
            val future = next.plusMonths(2)
            val parent = "directory_sync_run"
            pg.tx.executeWithoutResult {
                pg.db.execute("LOCK TABLE ONLY directory_sync_run IN ACCESS SHARE MODE")
                maintenance.auditMonths(next)
                assertTrue(pg.attached("operator_audit", month("operator_audit", future)))
                assertTrue(pg.attached(parent, month(parent, next)))
                assertFalse(pg.attached(parent, month(parent, future)))
                val failure = assertThrows(DataAccessException::class.java) { maintenance.auditMonths(future) }
                assertEquals("55P03", (failure.mostSpecificCause as SQLException).sqlState)
            }
            maintenance.auditMonths(future)
            assertTrue(pg.attached(parent, month(parent, future)))
        }
    }

    @Test fun `evidence retention accepts whole days and is independent of request history`() {
        val fiveDays = BillingEvidenceRetention(Duration.ofDays(5))
        assertThrows(IllegalArgumentException::class.java) { BillingEvidenceRetention(Duration.ofHours(23)) }
        assertThrows(IllegalArgumentException::class.java) { BillingEvidenceRetention(Duration.ZERO) }
        PostgresFixture.open().retainingOnFailure { pg ->
            val today = LocalDate.now(ZoneOffset.UTC)
            val maintenance = PartitionMaintenance(pg.db, pg.tx, InferenceRetention(Duration.ofDays(30)), fiveDays)
            maintenance.evidence(today)
            val oldest = today.minusDays(4)
            val table = "billing_evidence_d_" + oldest.format(DateTimeFormatter.BASIC_ISO_DATE)
            fun available() = pg.db.queryForObject("SELECT to_regclass(?) IS NOT NULL", Boolean::class.java, table)
            assertEquals(true, available())
            maintenance.evidence(today.plusDays(1))
            assertEquals(false, available())
        }
    }

    @Test fun `startup prepares every parent and a blocked trace table cannot postpone other families at midnight`() {
        PostgresFixture.open().retainingOnFailure { pg ->
            val zone = DeploymentTime.zone
            val day = LocalDate.now(zone)
            val maintenance = pg.partitions()
            maintenance.runAt(day.atStartOfDay(zone).toInstant(), startup = true)
            val unprepared = pg.db.queryForList("""SELECT p.relname FROM pg_class p
                WHERE p.relkind='p' AND p.relnamespace=current_schema()::regnamespace AND NOT EXISTS
                (SELECT FROM pg_inherits i JOIN pg_class c ON c.oid=i.inhrelid WHERE i.inhparent=p.oid AND c.relname NOT LIKE '%\_open')""",
                String::class.java)
            assertTrue(unprepared.isEmpty(), unprepared.toString())

            // After several missed runs, the new day itself is outside the last prepared range.
            val next = day.plusDays(6)
            val at = next.atTime(0, 17).atZone(zone).toInstant()
            fun attached(prefix: String, date: LocalDate) = pg.db.queryForObject("SELECT to_regclass(?) IS NOT NULL",
                Boolean::class.java, prefix + date.format(DateTimeFormatter.BASIC_ISO_DATE)) == true
            val utcEnd = next.plusDays(4).atStartOfDay(zone).minusNanos(1).withZoneSameInstant(ZoneOffset.UTC).toLocalDate()
            Executors.newSingleThreadExecutor().use { worker ->
                pg.tx.executeWithoutResult {
                    pg.db.queryForList("SELECT pg_advisory_xact_lock('report_trace_event'::regclass::oid::bigint)")
                    worker.submit { maintenance.runAt(at, startup = false) }.get(15, TimeUnit.SECONDS)
                    assertFalse(attached("report_trace_d_", utcEnd))
                    assertTrue(attached("report_request_d_", at.atZone(ZoneOffset.UTC).toLocalDate().plusDays(3)))
                    assertTrue(attached("report_inference_d_", next.plusDays(3)))
                    assertTrue(attached("customer_rate_d_", next.plusDays(2)))
                    assertFalse(attached("runtime_node_d_", next.plusDays(2)))
                }
            }
            maintenance.runAt(next.atTime(3, 17).atZone(zone).toInstant(), startup = false)
            assertTrue(attached("report_trace_d_", utcEnd))
            assertTrue(attached("runtime_node_d_", next.plusDays(2)))
        }
    }
}
