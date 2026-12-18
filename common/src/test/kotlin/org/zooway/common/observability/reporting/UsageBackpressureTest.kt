package org.zooway.common.observability.reporting

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.LoggerContext
import ch.qos.logback.classic.util.LogbackMDCAdapter
import ch.qos.logback.classic.encoder.PatternLayoutEncoder
import ch.qos.logback.classic.spi.LoggingEvent
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.rolling.SizeBasedTriggeringPolicy
import org.zooway.common.metrics.NodeMetrics
import java.io.OutputStream
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class UsageBackpressureTest {
    @Test
    fun slowWriterCannotStallTheProducer(@TempDir directory: Path) {
        val context = LoggerContext().apply { mdcAdapter = LogbackMDCAdapter() }
        val entered = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val file = UsageFileAppender().apply {
            this.context = context
            name = "USAGE_FILE"
            this.file = directory.resolve("usage.jsonl").toString()
            encoder = PatternLayoutEncoder().also { it.context = context; it.pattern = "%msg%n"; it.start() }
            triggeringPolicy = SizeBasedTriggeringPolicy<ILoggingEvent>().also { it.context = context; it.start() }
            rollingPolicy = ReportFileRollingPolicy().also { it.context = context; it.setParent(this); it.start() }
            start()
        }
        val usage = UsageAsyncAppender().apply {
            this.context = context
            queueSize = 1
            addAppender(file)
            start()
        }
        val executor = Executors.newSingleThreadExecutor()
        try {
            assertTrue(file.isStarted && usage.isStarted)
            file.setOutputStream(object : OutputStream() {
                override fun write(value: Int) {
                    entered.countDown()
                    check(resume.await(10, TimeUnit.SECONDS))
                }
            })
            fun emit() = usage.doAppend(LoggingEvent(javaClass.name, context.getLogger("usage-test"),
                Level.INFO, "sample", null, null))
            val before = drops("queue")
            emit()
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            executor.submit { repeat(64) { emit() } }.get(1, TimeUnit.SECONDS)
            assertTrue(drops("queue") >= before + 64)
            usage.lowDisk = true
            val beforeDisk = drops("disk")
            emit()
            assertEquals(beforeDisk + 1, drops("disk"))
        } finally {
            resume.countDown()
            executor.shutdownNow()
            usage.stop()
            file.stop()
            context.stop()
        }
    }

    private fun drops(reason: String) = NodeMetrics.scrape().lineSequence().first {
        it.startsWith("zooway_usage_dropped_total{") && it.contains("reason=\"$reason\"")
    }.substringAfterLast(' ').toDouble()
}
