package org.zooway.control.billing.mq

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import org.zooway.common.billing.mq.BillingMqMessage
import org.zooway.common.billing.mq.BillingMqPosition
import org.zooway.common.billing.mq.BillingMqProducer
import org.zooway.control.PostgresFixture
import org.zooway.control.maintenance.PartitionMaintenance
import java.time.Clock
import java.time.Duration
import java.time.LocalDate
import java.time.ZoneOffset.UTC
import java.time.format.DateTimeFormatter.BASIC_ISO_DATE
import java.util.UUID
import java.util.concurrent.CompletableFuture
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory

internal class BillingOutboxTest {
    @Test fun `separate keys pipeline before ack and the second item on a key waits`() {
        PostgresFixture.open().use { pg ->
            val day = LocalDate.now(UTC)
            pg.partitions().outbox(day)
            val outbox = BillingOutboxManager(BillingOutboxRepo(pg.db), pg.tx, pg.mapper, pg.billingEvents()::acceptBatch,
                OutboxWatermark(10, Duration.ofSeconds(5)), 14)
            for ((id,key) in listOf("one" to "a", "two" to "a", "three" to "b")) {
                pg.db.update("INSERT INTO billing_mq_outbox(outbox_day,event_id,partition_key) VALUES (?,?,?)", day, id, key)
            }
            val received = mutableListOf<String>()
            val firstAck = CompletableFuture<BillingMqPosition>()
            val broker = object : BillingMqProducer {
                override fun publish(message: BillingMqMessage): CompletableFuture<BillingMqPosition> {
                    assertFalse(org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive())
                    received += message.eventId
                    if (received.size == 2) firstAck.complete(BillingMqPosition("topic", 0, 1))
                    return firstAck
                }
                override fun close() = Unit
            }
            assertTrue(outbox.publishPending(broker, 2000, 256))
            assertEquals(setOf("one","three"), received.toSet())
            assertTrue(outbox.publishPending(broker, 2000, 256))
            assertEquals("two", received.last())
            assertFalse(outbox.publishPending(broker, 2000, 256))
            assertEquals(3L, pg.db.queryForObject("SELECT count(*) FROM billing_mq_outbox WHERE sent", Long::class.java))
        }
    }

    @Test fun `timeout confirms other keys without advancing a later record on the stalled key`() {
        PostgresFixture.open().use { pg ->
            val day = LocalDate.now(UTC)
            pg.partitions().outbox(day)
            val outbox = BillingOutboxManager(BillingOutboxRepo(pg.db), pg.tx, pg.mapper, pg.billingEvents()::acceptBatch,
                OutboxWatermark(10, Duration.ofSeconds(5)), 14)
            for ((id, key) in listOf("wait" to "a", "later" to "a", "ok" to "b")) {
                pg.db.update("INSERT INTO billing_mq_outbox(outbox_day,event_id,partition_key) VALUES (?,?,?)", day, id, key)
            }
            val broker = object : BillingMqProducer {
                override fun publish(message: BillingMqMessage) = when (message.eventId) {
                    "ok" -> CompletableFuture.completedFuture(BillingMqPosition("t",1,10))
                    "wait" -> CompletableFuture<BillingMqPosition>()
                    else -> error("Pending predecessor was skipped")
                }
                override fun close() = Unit
            }
            assertThrows(java.util.concurrent.TimeoutException::class.java) { outbox.publishPending(broker, 100, 256) }
            assertEquals(listOf("ok"), pg.db.queryForList("SELECT event_id FROM billing_mq_outbox WHERE sent", String::class.java))
            assertFalse(outbox.publishPending(broker, 100, 256))
        }
    }

    @Test fun `stable UTC routing across midnight and expired partition drops the physical pending evidence`() {
        PostgresFixture.open().use { pg ->
            val today = LocalDate.now(UTC)
            val end = today.plusDays(1).atStartOfDay(UTC).toInstant()
            val maintenance = pg.partitions()
            maintenance.outbox(today)
            val status = OutboxWatermark(1,Duration.ofMinutes(1))
            fun store(offset: Long) = BillingOutboxManager(BillingOutboxRepo(pg.db), pg.tx, pg.mapper,
                pg.billingEvents()::acceptBatch,status,14,Clock.fixed(end.plusSeconds(offset),UTC))
            val request = UUID.randomUUID()
            val attempt = UUID.randomUUID()
            fun raw(at: java.time.Instant, endpoint: String, id: UUID = request) = pg.mapper.writeValueAsBytes(mapOf("schemaVersion" to 2,
                "requestId" to id.toString(),"attemptId" to attempt.toString(),"timestamp" to at.toString(),
                "event" to "attempt_started","service" to "protocol","endpointId" to endpoint,"publicModel" to "chat"))
            val bytes = raw(end.minusSeconds(2),"first")
            assertTrue(store(-1).enqueue(bytes))
            assertTrue(store(1).enqueue(bytes))
            assertEquals(today,pg.db.queryForObject("SELECT outbox_day FROM billing_mq_outbox",LocalDate::class.java))
            pg.prepareLedgerAt(end.minusSeconds(2))
            assertFalse(store(1).enqueue(raw(end.minusSeconds(2),"second")))
            assertEquals("conflicting_records",pg.db.queryForObject("SELECT usage_status FROM billing_attempt WHERE request_id=?",String::class.java,request.toString()))
            val lateId = UUID.randomUUID()
            val lateBytes = raw(end.minus(Duration.ofDays(40)), "late", lateId)
            assertTrue(store(-1).enqueue(lateBytes))
            assertTrue(store(1).enqueue(lateBytes))
            assertEquals(listOf(today), pg.db.queryForList("SELECT outbox_day FROM billing_mq_outbox WHERE request_id=?",
                LocalDate::class.java, lateId.toString()))
            val old = today.minusDays(13)
            val child = "billing_mq_outbox_d_"+old.format(BASIC_ISO_DATE)
            pg.db.update("INSERT INTO billing_mq_outbox(outbox_day,event_id) VALUES (?,'expire-unsent')",old)
            val path = pg.db.queryForObject("SELECT pg_relation_filepath(?::regclass)",String::class.java,child)
            val size = pg.db.queryForObject("SELECT pg_total_relation_size(?::regclass)",Long::class.java,child)!!
            assertTrue(size > 0)
            val logger = LoggerFactory.getLogger(PartitionMaintenance::class.java) as Logger
            val logs = ListAppender<ILoggingEvent>().apply { start() }
            logger.addAppender(logs)
            try { maintenance.outbox(today.plusDays(1)) } finally { logger.detachAppender(logs); logs.stop() }
            assertTrue(logs.list.any { it.level.levelStr == "WARN" && it.formattedMessage.contains("partition=$child unsent=1") })
            assertEquals(true,pg.db.queryForObject("SELECT to_regclass(?) IS NULL AND coalesce((pg_stat_file(?,true)).size,0)=0",Boolean::class.java,child,path))
            println("UTC midnight replay: one row; native conflict retained; expired unsent=1; partition bytes before=$size after=0")
        }
    }
}
