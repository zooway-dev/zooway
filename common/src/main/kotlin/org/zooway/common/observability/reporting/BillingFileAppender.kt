package org.zooway.common.observability.reporting

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.LoggerContext
import ch.qos.logback.classic.encoder.PatternLayoutEncoder
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.classic.spi.LoggingEvent
import ch.qos.logback.core.UnsynchronizedAppenderBase
import ch.qos.logback.core.recovery.RecoveryListener
import ch.qos.logback.core.recovery.ResilientOutputStreamBase
import ch.qos.logback.core.rolling.RollingFileAppender
import ch.qos.logback.core.util.FileSize
import org.zooway.common.config.LogReportingSettings.Companion.DEFAULT_BILLING_SHARDS
import org.zooway.common.config.LogReportingSettings.Companion.DEFAULT_SHUTDOWN_TIMEOUT
import org.zooway.common.config.LogReportingSettings.Companion.MAX_BILLING_SHARDS
import org.zooway.common.files.DirectoryOwner
import java.io.EOFException
import java.io.IOException
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardOpenOption.READ
import java.time.Duration
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.withLock
import org.slf4j.event.KeyValuePair

/** The spool writer owns file I/O. Each shard rotates independently. */
class BillingFileAppender : UnsynchronizedAppenderBase<ILoggingEvent>() {
    lateinit var directory: String
    var storageMode = "local"
    var spoolCapacity = 4096
    var stallMillis = 5000L
    @Volatile internal var shutdownTimeout = DEFAULT_SHUTDOWN_TIMEOUT
    @Volatile private var stopFailed = false
    private val spool = AtomicReference<LocalBillingSpool?>()
    var shardCount = DEFAULT_BILLING_SHARDS
    var maxFileSize: FileSize = FileSize.valueOf("100MB")
    @Volatile private var files = emptyList<RollingFileAppender<ILoggingEvent>>()

    override fun start() {
        if (isStarted) return
        check(!stopFailed && spool.get() == null) { "Previous billing files did not finish shutdown" }
        require(shardCount in 1..MAX_BILLING_SHARDS) { "ZOOWAY_LOG_REPORT_BILLING_SHARDS must be 1..16" }
        require(storageMode in setOf("local","nfs-slot","mq")) { "Unknown ZOOWAY_STORAGE_MODE" }
        if (storageMode != "local") {
            // The slot owner binds the authorized epoch before opening admission.
            super.start()
            return
        }
        val dir = Path.of(directory).toAbsolutePath().normalize()
        DirectoryOwner.open(dir).use { open(dir) }
    }

    internal fun bindSlot(dir: Path) {
        check(storageMode == "nfs-slot" && files.isEmpty() && isStarted)
        Files.createDirectories(dir)
        open(dir)
    }

    private fun open(dir: Path) {
        val opened = mutableListOf<BillingShardFile>()
        try {
            // Independent volumes may reuse an instance name after downsizing.
            for (file in filesInDirectory(dir, dir.fileName.toString(), BillingShards.stemsFor(0, 1))) {
                if (file.sealed) continue
                if (file.stamp.size == 0L) Files.deleteIfExists(file.path) else sealLogFile(file.path, file.stem)
            }
            for (i in 0 until shardCount) opened.add(openFile(dir.resolve("billing-$i.jsonl")))
            files = opened
            if (!isStarted) super.start()
            val logger = (context as LoggerContext).getLogger("org.zooway.events.billing")
            var unconfirmed: BillingShardFile? = null
            val channel = LocalBillingSpool(spoolCapacity, stallMillis, { drained -> closeFiles(opened, drained) }) { hash, line ->
                unconfirmed?.prepareRetry()
                val record = SpoolRecord(logger, hash, line)
                doAppend(record)
                if (!record.written) {
                    unconfirmed = opened[Math.floorMod(hash, opened.size)]
                    throw IOException("Billing file did not confirm the write")
                }
                unconfirmed = null
            }
            spool.set(channel)
            LocalBillingSpool.active.set(channel)
        } catch (failure: Throwable) {
            opened.forEach { it.stop() }
            throw failure
        }
    }

    private fun closeFiles(opened: List<BillingShardFile>, drained: Boolean) {
        super.stop()
        var failure: RuntimeException? = null
        for (file in opened) {
            try {
                (file.rollingPolicy as ReportFileRollingPolicy).sealOnStop = drained
                file.stop()
            } catch (error: RuntimeException) {
                if (failure == null) failure = error else failure.addSuppressed(error)
            }
        }
        files = emptyList()
        if (failure != null) throw failure
    }

    private fun openFile(path: Path): BillingShardFile {
        val child = BillingShardFile()
        child.context = context
        child.name = path.fileName.toString()
        child.file = path.toString()
        child.encoder = BillingLineEncoder().also {
            it.context = context
            it.charset = Charsets.UTF_8
            it.pattern = "%msg%n"
            it.start()
        }
        child.triggeringPolicy = ReportSizeTrigger().also {
            it.context = context
            it.maxFileSize = maxFileSize
            it.start()
        }
        child.rollingPolicy = ReportFileRollingPolicy().also {
            it.slotWriter = storageMode == "nfs-slot"
            it.context = context
            it.setParent(child)
            it.start()
        }
        try {
            child.start()
            check(child.isStarted) { "Could not open billing log $path" }
            return child
        } catch (failure: Throwable) {
            child.rollingPolicy.stop()
            throw failure
        }
    }

    override fun append(event: ILoggingEvent) {
        val current = files
        if (current.isEmpty()) return
        val hash = event.keyValuePairs?.firstOrNull { it.key == BillingShards.ROUTE }?.value as? Int ?: 0
        current[Math.floorMod(hash, current.size)].doAppend(event)
    }

    internal fun rollOwn(path: Path) {
        val own = path.toAbsolutePath().normalize().toString()
        files.firstOrNull { it.isStarted && it.file == own }?.rollover()
    }

    override fun stop() {
        stop(shutdownTimeout)
    }

    internal fun stop(timeout: Duration): Boolean {
        val channel = spool.get()
        if (channel == null) {
            super.stop()
            return !stopFailed
        }
        val sealed = channel.stop(timeout.toMillis())
        if (!sealed) {
            // Publish the terminal result before releasing the spool so a concurrent stop sees the same failure.
            stopFailed = true
            super.stop()
        }
        LocalBillingSpool.active.compareAndSet(channel, null)
        spool.compareAndSet(channel, null)
        return sealed
    }
}

private class BillingLineEncoder : PatternLayoutEncoder() {
    override fun encode(event: ILoggingEvent): ByteArray {
        if (event !is SpoolRecord) return super.encode(event)
        // A reserved receipt is already JSON. Preserve the exact UTF-8 bytes and platform newline of %msg%n.
        return (event.message + System.lineSeparator()).toByteArray(Charsets.UTF_8)
    }
}

private class SpoolRecord(logger: Logger, route: Int, line: String) :
    LoggingEvent(BillingFileAppender::class.java.name, logger, Level.INFO, line, null, null) {
    var written = false
    init { addKeyValuePair(KeyValuePair(BillingShards.ROUTE, route)) }
}

private class BillingShardFile : ReportFileAppender(), RecoveryListener {
    @Volatile private var healthyGeneration: Any? = Any()

    fun prepareRetry() {
        // Only the retrying disk worker takes Logback's file lock here. A concurrent reporter rollover
        // must not rename the active segment between examining its tail and sealing it unchanged.
        streamWriteLock.withLock {
            closeOutputStream()
            if (hasPartialTail(Path.of(file))) rollingPolicy.rollover()
            openFile(file)
        }
    }

    private fun hasPartialTail(path: Path): Boolean = try {
        FileChannel.open(path, READ, NOFOLLOW_LINKS).use { channel ->
            val size = channel.size()
            if (size == 0L) return@use false
            val last = ByteBuffer.allocate(1)
            if (channel.read(last, size - 1) != 1) throw EOFException("Billing file changed during recovery")
            last[0] != '\n'.code.toByte()
        }
    } catch (_: NoSuchFileException) {
        false // A rollover may have preserved the segment before the writer retried.
    }

    override fun setOutputStream(stream: OutputStream) {
        (stream as? ResilientOutputStreamBase)?.addRecoveryListener(this)
        super.setOutputStream(stream)
        if (healthyGeneration == null) healthyGeneration = Any()
    }

    override fun newFailure(failure: IOException) { healthyGeneration = null }
    override fun recoveryOccured() { healthyGeneration = Any() }

    override fun writeOut(event: ILoggingEvent) {
        val generation = healthyGeneration
        super.writeOut(event)
        // A recovering stream can skip the bytes and report recovery in the following flush.
        if (event is SpoolRecord) event.written = isStarted && generation != null && generation === healthyGeneration
    }
}
