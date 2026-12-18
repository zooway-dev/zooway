package org.zooway.common.observability.reporting

import ch.qos.logback.classic.AsyncAppender
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.recovery.RecoveryListener
import ch.qos.logback.core.recovery.ResilientOutputStreamBase
import org.zooway.common.metrics.NodeMetrics
import java.io.IOException
import java.io.OutputStream
import java.util.concurrent.Semaphore

/** tryAcquire covers queued + in-flight writes; the worker returns the slot even on a disk error. */
class UsageAsyncAppender : AsyncAppender() {
    private lateinit var slots: Semaphore
    @Volatile internal var lowDisk = false

    override fun start() {
        val target = getAppender("USAGE_FILE") as? UsageFileAppender ?: return
        slots = Semaphore(queueSize)
        target.completed = slots::release
        isNeverBlock = true
        discardingThreshold = 0
        super.start()
    }

    override fun append(event: ILoggingEvent) {
        when {
            lowDisk -> NodeMetrics.usageLost("disk")
            !slots.tryAcquire() -> NodeMetrics.usageLost("queue")
            else -> super.append(event)
        }
    }
}

/** Logback's resilient stream absorbs ENOSPC; its recovery listener exposes those drops to operations. */
class UsageFileAppender : ReportFileAppender() {
    internal var completed: () -> Unit = {}
    private var diskFailed = false
    private val disk = object : RecoveryListener {
        override fun newFailure(error: IOException) { diskFailed = true }
        override fun recoveryOccured() { diskFailed = false }
    }

    override fun setOutputStream(stream: OutputStream) {
        super.setOutputStream(stream)
        (stream as? ResilientOutputStreamBase)?.addRecoveryListener(disk)
    }

    override fun doAppend(event: ILoggingEvent) {
        try {
            super.doAppend(event)
            if (diskFailed || !isStarted) NodeMetrics.usageLost("disk")
        } finally {
            completed()
        }
    }
}
