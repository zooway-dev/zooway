package org.zooway.common.observability.reporting

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import java.io.IOException
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.slf4j.LoggerFactory
import tools.jackson.databind.json.JsonMapper

@Timeout(15)
internal class LocalBillingSpoolTest {
    private fun LocalBillingSpool.reserve(records: Int): BillingReservation {
        acquire(records)
        return BillingReservation(this, records)
    }

    private fun assertBusy(spool: LocalBillingSpool) {
        val failure = assertThrows(BillingSpoolFull::class.java) { spool.reserve(1).close() }
        assertEquals(503, failure.statusCode.value())
    }

    @Test fun `shutdown keeps all promised receipts and waits for both the file and unused reservations`() {
        val entered = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val receipts = ConcurrentLinkedQueue<String>()
        val spool = LocalBillingSpool(4, 30_000) { _, json ->
            entered.countDown()
            check(resume.await(10, TimeUnit.SECONDS))
            receipts.add(json)
        }
        val accepted = spool.reserve(3)
        val unused = spool.reserve(1)
        try {
            accepted.submit(0, "attempt_started")
            assertTrue(entered.await(3, TimeUnit.SECONDS))
            assertBusy(spool)
            val stopped = CompletableFuture<Boolean>()
            val stopping = Thread.ofVirtual().start { stopped.complete(spool.stop(5_000)) }
            accepted.submit(0, "attempt_finished")
            accepted.submit(0, "request_outcome")
            accepted.close()
            assertFalse(stopping.join(Duration.ofMillis(100)))
            resume.countDown()
            val flushed = CountDownLatch(1)
            spool.enqueue { flushed.countDown() }
            assertTrue(flushed.await(3, TimeUnit.SECONDS))
            assertEquals(listOf("attempt_started", "attempt_finished", "request_outcome"), receipts.toList())
            assertBusy(spool)
            assertTrue(stopping.isAlive)
            unused.close()
            assertTrue(stopping.join(Duration.ofSeconds(3)))
            assertTrue(stopped.join())
        } finally {
            resume.countDown()
            accepted.close()
            unused.close()
            spool.stop(2_000)
        }
    }

    @Test fun `permanent append failure reports every outstanding slot and a shorter stop wakes both callers`() {
        val retry = CountDownLatch(2)
        val writer = AtomicReference<Thread>()
        val spool = LocalBillingSpool(4, 30_000) { _, _ ->
            writer.set(Thread.currentThread())
            retry.countDown()
            throw IOException("disk unavailable")
        }
        val reservation = spool.reserve(3)
        val logger = LoggerFactory.getLogger(LocalBillingSpool::class.java) as Logger
        val records = ListAppender<ILoggingEvent>().apply { context = logger.loggerContext; start() }
        logger.addAppender(records)
        try {
            reservation.submit(0, "blocked")
            reservation.submit(0, "queued")
            assertTrue(retry.await(2, TimeUnit.SECONDS))
            val first = CompletableFuture<Boolean>()
            Thread.ofVirtual().start { first.complete(spool.stop(30_000)) }
            // One free slot distinguishes closing admission from a full queue.
            val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            while (runCatching { spool.reserve(1).close() }.isSuccess) {
                check(System.nanoTime() < until)
                Thread.sleep(1)
            }
            assertBusy(spool)
            assertFalse(spool.stop(100))
            assertFalse(first.get(2, TimeUnit.SECONDS))
            assertTrue(writer.get().join(Duration.ofSeconds(2)))
            assertFalse(spool.stop(30_000))
            val timeouts = records.list.map { it.formattedMessage }.filter { it.startsWith("billing_spool_stop_timeout") }
            assertEquals(listOf("billing_spool_stop_timeout occupied=3"), timeouts)
        } finally {
            reservation.close()
            spool.stop(0)
            logger.detachAppender(records)
            records.stop()
        }
    }

    @Test fun `only a stalled file write trips the timer while the spool has free slots`() {
        val entered = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val spool = LocalBillingSpool(3, 20) { _, _ ->
            entered.countDown()
            check(resume.await(10, TimeUnit.SECONDS))
        }
        val upstream = spool.reserve(1)
        try {
            Thread.sleep(60)
            spool.reserve(2).close()
            upstream.submit(0, "receipt")
            assertTrue(entered.await(3, TimeUnit.SECONDS))
            Thread.sleep(60)
            assertBusy(spool)
            resume.countDown()
            val flushed = CountDownLatch(1)
            spool.enqueue { flushed.countDown() }
            assertTrue(flushed.await(3, TimeUnit.SECONDS))
            spool.reserve(3).close()
        } finally {
            resume.countDown()
            upstream.close()
            spool.stop(2_000)
        }
    }

    @Test fun `cancelled frame still completes before a single terminal receipt and returns its stream slot`() {
        val entered = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val terminal = CountDownLatch(1)
        val receipts = ConcurrentLinkedQueue<String>()
        val spool = LocalBillingSpool(3, 30_000) { _, json ->
            entered.countDown()
            check(resume.await(10, TimeUnit.SECONDS))
            receipts.add(json)
        }
        val other = spool.reserve(2)
        spool.acquire(1)
        val stream = BillingStream(spool) { event, writer -> spool.write(0, writer.writeValueAsString(event["kind"])) }
        val writer = JsonMapper.builder().build().writer()
        try {
            val accepted = stream.submit { emit -> emit(mapOf("kind" to "frame"), writer) }
            assertTrue(entered.await(3, TimeUnit.SECONDS))
            assertTrue(accepted.cancel(true))
            stream.finish { emit ->
                emit(mapOf("kind" to "finish"), writer)
                terminal.countDown()
            }
            stream.finish { receipts.add("duplicate") }
            assertTrue(stream.submit { receipts.add("late") }.isCompletedExceptionally)
            assertBusy(spool)
            resume.countDown()
            assertTrue(terminal.await(3, TimeUnit.SECONDS))
            val flushed = CountDownLatch(1)
            spool.enqueue { flushed.countDown() }
            assertTrue(flushed.await(3, TimeUnit.SECONDS))
            assertEquals(listOf("\"frame\"", "\"finish\""), receipts.toList())
            other.close()
            spool.reserve(3).close()
        } finally {
            resume.countDown()
            stream.finish {}
            other.close()
            spool.stop(2_000)
        }
    }
}
