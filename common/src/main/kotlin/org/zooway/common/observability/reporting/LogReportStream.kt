package org.zooway.common.observability.reporting

import java.io.IOException
import java.net.URI
import java.nio.file.DirectoryIteratorException
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.slf4j.LoggerFactory

/** One worker owns one log stream. Each sweep gives every retained file at most one HTTP batch. */
internal class LogReportStream(
    private val role: String,
    private val stream: String,
    private val directory: Path,
    private val transport: LogReportTransport,
    private val intervalMs: Long,
    private val retention: Duration = Duration.ofDays(1),
    private val stems: Set<String> = setOf(stream),
    private val instance: String = directory.fileName.toString(),
    private val sealOwnActiveFile: (Path) -> Unit = {},
) {
    private enum class Stage { RUNNING, DRAINING, SEALED }
    private enum class Sweep { CAUGHT_UP, MORE, RETRY }

    private class Entry(var file: ReportFile) {
        var inspected: LogStamp? = null
        var segment: String? = null
        var available = 0L
    }
    private class Cursor {
        var ack: Long? = null
        var completeLines = false
        var pendingEnd: Long? = null
        var observed = 0L
        var announced = 0L
        var failures = 0
        var retryAt = 0L
        var missing = 0
        fun ready() = failures == 0 || System.nanoTime() - retryAt >= 0
    }

    private val log = LoggerFactory.getLogger(javaClass)
    private val files = mutableMapOf<Path, Entry>()
    private val cursors = mutableMapOf<String, Cursor>()
    private val handles = LinkedHashMap<Path, ReportSource>(32, 0.75f, true)
    private val scratch = ByteArray(16 * 1024)

    fun run(draining: CountDownLatch, sealed: CountDownLatch) {
        var previous = Stage.RUNNING
        try {
            while (!Thread.currentThread().isInterrupted) {
                val stage = when {
                    sealed.count == 0L -> Stage.SEALED
                    draining.count == 0L -> Stage.DRAINING
                    else -> Stage.RUNNING
                }
                val result = try { sweep(stage != previous, stage != Stage.RUNNING) } catch (e: Exception) {
                    if (e is InterruptedException || Thread.currentThread().isInterrupted) break
                    val cause = (e as? DirectoryIteratorException)?.cause ?: e
                    log.warn("log_report_scan_failed role={} stream={} error={}", role, stream, cause.javaClass.simpleName)
                    Sweep.RETRY
                }
                previous = stage
                if (result == Sweep.MORE) continue
                when (stage) {
                    Stage.RUNNING -> draining.await(intervalMs, TimeUnit.MILLISECONDS)
                    Stage.DRAINING -> sealed.await(minOf(intervalMs, 250), TimeUnit.MILLISECONDS)
                    Stage.SEALED -> if (result == Sweep.CAUGHT_UP) break else Thread.sleep(250)
                }
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        } finally {
            closeSources()
            val pending = cursors.values.filter { (it.ack ?: 0) < it.observed }
            if (pending.isNotEmpty()) log.warn("log_report_stopped_with_pending role={} stream={} segments={} bytes={}",
                role, stream, pending.size, pending.sumOf { it.observed - (it.ack ?: 0L) })
        }
    }

    /** The recovery caller owns this directory for this visit. Keep receipt state, never an open file, between visits. */
    fun recover() {
        try {
            var result = sweep(retryNow = true, draining = false)
            while (result == Sweep.MORE) result = sweep(retryNow = false, draining = false)
        } finally {
            closeSources()
        }
    }

    /** A slot recovery copies one immutable prefix. Use the same HEAD, replay and batch checksum protocol as live senders. */
    fun confirmPrefix(source: ReportSource, segment: String, end: Long) {
        val cursor = Cursor()
        while (upload(source,segment,cursor,end,true)) {
            if (Thread.currentThread().isInterrupted) throw InterruptedException()
        }
        if (cursor.failures != 0 || cursor.ack != end) throw IOException("Slot segment confirmation is incomplete")
    }

    private fun closeSources() {
        handles.values.forEach { it.close() }
        handles.clear()
    }

    private fun sweep(retryNow: Boolean, draining: Boolean): Sweep {
        val listed = filesInDirectory(directory, instance, stems)
        val present = mutableSetOf<Path>()
        var backlog = false
        var readFailed = false
        for (file in listed) {
            if (Thread.currentThread().isInterrupted) throw InterruptedException()
            present.add(file.path)
            val previous = files[file.path]
            val entry = if (previous != null && sameGeneration(previous.file, file)) previous else {
                handles.remove(file.path)?.close()
                Entry(file).also { files[file.path] = it }
            }
            entry.file = file
            val known = entry.segment?.let(cursors::get)
            if (!draining && canClean(file, known)) {
                clean(file)
                continue
            }
            val due = known != null && (known.ack ?: -1) < entry.available && (retryNow || known.ready())
            if (entry.inspected == file.stamp && !due) continue
            try {
                val source = source(file.path)
                val available = source.availableBytes(scratch)
                entry.segment = source.segment
                entry.available = available
                entry.inspected = file.stamp
                val segment = source.segment ?: continue
                val cursor = cursors.getOrPut(segment, ::Cursor)
                cursor.observed = maxOf(cursor.observed, available)
                if (retryNow || cursor.ready()) {
                    if (upload(source, segment, cursor, available, draining)) backlog = true
                    if (!draining && file.sealed && canClean(file, cursor)) clean(file)
                }
            } catch (_: NoSuchFileException) {
                // The next listing sees the new archive name.
                readFailed = true
            } catch (e: IOException) {
                handles.remove(file.path)?.close()
                entry.inspected = null
                if (Thread.currentThread().isInterrupted) throw InterruptedException()
                readFailed = true
                log.warn("log_report_read_failed role={} instance={} file={} error={}", role, file.instance,
                    file.path.fileName, e.javaClass.simpleName)
            } finally {
                // Capacity eviction may unlink an unacknowledged diagnosis. An open descriptor would
                // keep those blocks occupied until a slow downstream finished an entire later scan.
                val cursor = entry.segment?.let(cursors::get)
                if (stream != "billing" && (!file.active || (cursor?.failures ?: 0) > 0)) handles.remove(file.path)?.close()
                else if (!file.active && cursor?.ack == entry.available)
                    handles.remove(file.path)?.close()
            }
        }
        for (path in files.keys - present) {
            handles.remove(path)?.close()
            files.remove(path)
        }
        // Allow another complete listing for a rename sampled between its old and new names.
        val retained = files.values.mapNotNullTo(mutableSetOf()) { it.segment }
        cursors.entries.removeIf { (segment, cursor) ->
            if (segment in retained) cursor.missing = 0 else cursor.missing++
            if (cursor.missing < 2) return@removeIf false
            if ((cursor.ack ?: 0) < cursor.observed) {
                log.warn("log_report_source_evicted role={} instance={} stream={} segment={} confirmedOffset={} observedLength={}",
                    role, instance, stream, segment, cursor.ack, cursor.observed)
            }
            true
        }
        return when {
            backlog -> Sweep.MORE
            readFailed || cursors.values.any { it.failures > 0 } -> Sweep.RETRY
            else -> Sweep.CAUGHT_UP
        }
    }

    private fun canClean(file: ReportFile, cursor: Cursor?) =
        cursor?.ack == file.stamp.size && cursor.pendingEnd == null && cursor.failures == 0 &&
            System.currentTimeMillis() - file.stamp.modified.toMillis() >= retention.toMillis()

    private fun clean(file: ReportFile) {
        handles.remove(file.path)?.close()
        try {
            if (file.active) sealOwnActiveFile(file.path)
            else if (file.sealed) deleteSealedFile(file)
        } catch (_: NoSuchFileException) {
            // Another reporter already saw the same immutable segment.
        } catch (e: IOException) {
            log.warn("log_report_cleanup_failed role={} file={} error={}", role, file.path, e.javaClass.simpleName)
        }
    }

    private fun upload(source: ReportSource, segment: String, cursor: Cursor, available: Long, draining: Boolean): Boolean {
        val uri = transport.segmentUri(instance, stream, segment)
        try {
            val observed = available.takeIf { stream == "billing" }
            val start = startingOffset(uri, cursor, observed)
            if (start > available) throw IOException("Remote offset exceeds the local segment")
            cursor.ack = start
            val ready = if (cursor.completeLines && cursor.pendingEnd == null) source.completeThrough(available, scratch) else available
            if (start >= ready) {
                cursor.failures = 0
                return false
            }
            // Freeze the extent as well as the offset. Appends after an ACK loss cannot change the retried batch.
            val limit = cursor.pendingEnd ?: (start + minOf(1024L * 1024, ready - start))
            if (limit > available) return false
            var bytes = source.bytes(start, limit)
            if (cursor.completeLines && cursor.pendingEnd == null) {
                val newline = bytes.indexOfLast { it == 10.toByte() }
                if (newline < 0 && bytes.size < 1024 * 1024) return false
                if (newline >= 0 && newline + 1 < bytes.size) bytes = bytes.copyOf(newline + 1)
            }
            val end = start + bytes.size
            cursor.pendingEnd = end
            val ack = transport.put(uri, start, bytes, observed)
            if (ack < end) throw IOException("Incomplete acknowledgement")
            cursor.ack = end
            cursor.announced = observed ?: 0L
            cursor.pendingEnd = null
            cursor.failures = 0
            cursor.retryAt = 0
            return end < ready
        } catch (e: IOException) {
            val status = e as? ReportStatus
            val verifyStart = status?.verifyStart
            val verifyEnd = status?.verifyEnd
            if (verifyStart != null && verifyEnd != null && verifyStart >= 0 && verifyStart <= (cursor.ack ?: 0) &&
                verifyEnd > (cursor.ack ?: 0) && verifyEnd <= available && (verifyEnd <= (status.durable ?: -1) || verifyStart == cursor.ack && verifyStart == status.durable) &&
                verifyEnd - verifyStart <= 1024L * 1024 && (verifyStart != cursor.ack || verifyEnd != cursor.pendingEnd)) {
                // Verify the original durable range, or retry the exact ES range reserved at our current cursor.
                cursor.ack = verifyStart
                cursor.pendingEnd = verifyEnd
                return true
            }
            if (status?.durable != null && status.durable < (cursor.ack ?: 0)) {
                // Control no longer has this prefix. Re-read its confirmed offset before replaying.
                cursor.ack = null
                cursor.pendingEnd = null
            }
            val delay = if (draining) 1L else minOf(30L, 1L shl minOf(cursor.failures, 5))
            cursor.failures = minOf(cursor.failures + 1, 6)
            cursor.retryAt = System.nanoTime() + TimeUnit.SECONDS.toNanos(delay)
            log.warn("log_report_retry role={} instance={} stream={} segment={} confirmedOffset={} observedLength={} status={} error={} retrySeconds={}",
                role, instance, stream, segment, cursor.ack, available, status?.status, e.javaClass.simpleName, delay)
            return false
        }
    }

    private fun startingOffset(uri: URI, cursor: Cursor, observed: Long?): Long {
        val known = cursor.ack
        if (known == null) {
            val remote = transport.confirmed(uri, observed)
            cursor.completeLines = remote.completeLines
            cursor.announced = observed ?: 0L
            return remote.offset
        }
        if (cursor.completeLines && cursor.failures > 0 && observed != null && observed > cursor.announced) {
            // A PostgreSQL receiver can record file growth while a billing batch is rejected.
            // The pending PUT still verifies its original bytes after an ACK loss or a failed diagnostic HEAD.
            try {
                transport.confirmed(uri, observed)
                cursor.announced = observed
            } catch (_: IOException) {
                // The PUT below still gets its normal retry.
            }
        }
        return known
    }

    private fun source(path: Path): ReportSource {
        handles[path]?.let { return it }
        if (handles.size == 24) handles.remove(handles.keys.first())?.close()
        return ReportSource(path).also { handles[path] = it }
    }

    private fun sameGeneration(old: ReportFile, new: ReportFile): Boolean =
        if (!new.active) old.stamp == new.stamp else old.stamp.key == new.stamp.key &&
            old.stamp.created == new.stamp.created && new.stamp.size >= old.stamp.size &&
            old.newestArchive == new.newestArchive
}
