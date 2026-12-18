package org.zooway.common.observability.reporting

import org.zooway.common.metrics.NodeMetrics
import ch.qos.logback.classic.AsyncAppender
import ch.qos.logback.classic.spi.ILoggingEvent
import org.zooway.common.config.LogReportingSettings
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.LongAdder
import org.slf4j.LoggerFactory

/** Only trace and inference use this queue. Its worker and disk may stall without blocking a caller. */
class DiagnosticAsyncAppender : AsyncAppender() {
    private val discarded = LongAdder()
    @Volatile internal var lowDisk = false
    internal fun discardedSinceSweep(): Long = discarded.sumThenReset()
    override fun append(event: ILoggingEvent) {
        if (lowDisk) discarded.increment() else super.append(event)
    }
    override fun isDiscardable(event: ILoggingEvent): Boolean {
        // Sampled before Logback's nonblocking offer; simultaneous fills can discard additional events.
        discarded.increment()
        return true
    }
}

internal class DiagnosticLogRetention(
    private val settings: LogReportingSettings, private val role: String, private val push: Path, private val pull: Path,
) {
    private val log = LoggerFactory.getLogger(javaClass)
    private val current = if (settings.mode == "pull") pull else push
    private val streams = setOf("trace", "inference", "usage")
    private val inspecting = AtomicBoolean()
    @Volatile var usageDiskLow = false
        private set
    private val nextWarning = AtomicLong()
    private val removedFiles = LongAdder()
    private val removedBytes = LongAdder()
    private val rejected = LongAdder()
    var appenders: List<DiagnosticAsyncAppender> = emptyList()
    var segmentBytes: Long = 0
    @Volatile var needsOwnFilesSealed = false
        private set

    /** Runs on the diagnostic writer after sealing, or on the maintenance thread. Never waits for another Pod. */
    fun capacity() {
        if (!inspecting.compareAndSet(false, true)) return
        try {
            val hasPull = hasPullRoleDirectory(pull.parent)
            if (!Files.isDirectory(push.parent, NOFOLLOW_LINKS) || !Files.isDirectory(push, NOFOLLOW_LINKS)) return
            if (current == pull && (!hasPull || !Files.isDirectory(pull, NOFOLLOW_LINKS))) return
            val overBudget = trim(if (hasPull) listOf(push, pull) else listOf(push))
            val low = Files.getFileStore(current).usableSpace < settings.disk.minimumFreeBytes
            val billingLow = if (current == push) low else Files.getFileStore(push).usableSpace < settings.disk.minimumFreeBytes
            usageDiskLow = billingLow || overBudget
            needsOwnFilesSealed = low || overBudget
            for (appender in appenders) {
                appender.lowDisk = needsOwnFilesSealed
                rejected.add(appender.discardedSinceSweep())
            }
            warn(low, billingLow, overBudget)
        } catch (_: NoSuchFileException) {
            // Another cleanup or rollover won the race. The next pass remeasures actual files.
        } catch (error: Exception) {
            log.warn("diagnostic_spool_inspection_failed role={} error={}", role, error.javaClass.simpleName)
        } finally {
            inspecting.set(false)
        }
    }

    private fun trim(directories: List<Path>): Boolean {
        val files = directories.flatMap { directory ->
            DiagnosticEviction.recover(directory)
            filesInDirectory(directory, directory.fileName.toString(), streams)
        }
        val bytes = files.sumOf { it.stamp.size }
        val stores = setOf(Files.getFileStore(current), Files.getFileStore(push))
        val target = settings.disk.diagnosticBytes - minOf(settings.disk.diagnosticBytes / 4, segmentBytes * 2)
        var excess = bytes - target
        val shortages = stores.associateWith { settings.disk.minimumFreeBytes - it.usableSpace }.filterValues { it > 0 }.toMutableMap()
        if (excess <= 0 && shortages.isEmpty()) return false
        for (file in files.filter { it.sealed }.sortedWith(compareBy({ it.stamp.modified }, { it.path }))) {
            // A separately mounted pull volume cannot free bytes on the wallet sender's push volume.
            val location = if (shortages.isEmpty()) null else Files.getFileStore(file.path.parent)
            // The JDK may stat the path used to construct a FileStore on each read of usableSpace.
            // The spool root survives eviction; looking up free bytes on the deleted file cannot.
            val store = shortages.keys.firstOrNull { it == location }
            if (excess <= 0 && store == null) continue
            if (!DiagnosticEviction.remove(file)) continue
            if (file.path.fileName.toString().startsWith("usage.")) NodeMetrics.usageEvicted(file.stamp.size)
            removedFiles.increment()
            removedBytes.add(file.stamp.size)
            excess -= file.stamp.size
            if (store != null) {
                val remaining = settings.disk.minimumFreeBytes - store.usableSpace
                if (remaining <= 0) shortages.remove(store) else shortages[store] = remaining
            }
            if (excess <= 0 && shortages.isEmpty()) break
        }
        return excess > settings.disk.diagnosticBytes - target
    }

    private fun warn(low: Boolean, billingLow: Boolean, overBudget: Boolean) {
        if (!low && !billingLow && !overBudget && removedFiles.sum() == 0L && rejected.sum() == 0L) return
        val now = System.currentTimeMillis()
        val next = nextWarning.get()
        if (now < next || !nextWarning.compareAndSet(next, now + 60_000)) return
        log.warn("diagnostic_spool_pressure role={} removedSegments={} removedBytes={} discardedRecordsAtLeast={} lowDisk={} billingDiskLow={} overBudget={} diagnosticLimitBytes={}",
            role, removedFiles.sumThenReset(), removedBytes.sumThenReset(), rejected.sumThenReset(), low, billingLow, overBudget, settings.disk.diagnosticBytes)
    }
}
