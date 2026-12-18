package org.zooway.common.observability.reporting

import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.rolling.RollingFileAppender
import ch.qos.logback.core.rolling.RollingPolicyBase
import ch.qos.logback.core.rolling.RolloverFailure
import ch.qos.logback.core.rolling.SizeBasedTriggeringPolicy
import ch.qos.logback.core.util.Duration
import org.zooway.common.files.DirectoryOwner
import org.zooway.common.id.UuidV7
import java.io.EOFException
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardOpenOption.READ
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime
import java.security.MessageDigest
import java.util.HexFormat
import java.util.UUID
import kotlin.concurrent.withLock

internal data class LogStamp(val key: Any?, val created: FileTime, val modified: FileTime, val size: Long)
internal data class ReportFile(val path: Path, val instance: String, val active: Boolean, val sealed: Boolean, val stamp: LogStamp, val newestArchive: LogStamp?) {
    val stem: String get() = path.fileName.toString().substringBefore('.')
}

/** A reporter that selected the active file before stop must not reopen it after its owner is released. */
open class ReportFileAppender : RollingFileAppender<ILoggingEvent>() {
    override fun rollover() {
        // Both stop() and rollover() already use this Logback lock; test liveness inside the same section.
        streamWriteLock.withLock { if (isStarted) super.rollover() }
    }
}

/** Small segments rotate on the next record. For normal 100 MiB segments one stat per 100 ms suffices. */
class ReportSizeTrigger : SizeBasedTriggeringPolicy<ILoggingEvent>() {
    override fun start() {
        checkIncrement = Duration(if (maxFileSize.size >= 1024 * 1024) 100 else 0)
        super.start()
    }
}

/** Logback closes the active file before rollover. A sealed name is never reused or displaced by another rollover. */
class ReportFileRollingPolicy : RollingPolicyBase() {
    internal var slotWriter = false
    internal var sealOnStop = true
    private var owner: AutoCloseable? = null
    @Volatile internal var onSeal: (() -> Unit)? = null
    override fun getActiveFileName(): String = parentsRawFileProperty

    override fun start() {
        if (isStarted) return
        val file = Path.of(activeFileName).toAbsolutePath()
        if (!slotWriter) owner = DirectoryOwner.open(file.parent)
        try {
            // A killed writer may have left an unterminated line. Keep it intact as evidence.
            rollover()
            super.start()
        } catch (failure: Throwable) {
            owner?.close()
            owner = null
            throw failure
        }
    }

    override fun stop() {
        try {
            if (isStarted && sealOnStop) rollover()
            super.stop()
        } finally {
            owner?.close()
            owner = null
        }
    }

    override fun rollover() {
        val source = Path.of(activeFileName)
        try {
            if (sealLogFile(source)) onSeal?.invoke()
        } catch (e: IOException) {
            throw RolloverFailure("Could not seal $source log segment", e)
        }
    }
}

internal fun sealLogFile(source: Path, stem: String = source.fileName.toString().removeSuffix(".jsonl")): Boolean {
    if (!Files.isRegularFile(source, NOFOLLOW_LINKS) || Files.size(source) == 0L) return false
    Files.move(source, source.resolveSibling("$stem.${UuidV7.create()}.jsonl"))
    return true
}

internal fun filesInDirectory(directory: Path, instance: String, stems: Set<String>): List<ReportFile> {
    val parent = directory.toAbsolutePath().parent ?: return emptyList()
    if (!Files.isDirectory(parent, NOFOLLOW_LINKS) || !Files.isDirectory(directory, NOFOLLOW_LINKS)) return emptyList()
    val archives = mutableListOf<ReportFile>()
    Files.newDirectoryStream(directory).use { paths ->
        for (path in paths) {
            val name = path.fileName.toString()
            val stream = name.substringBefore('.')
            if (stream !in stems) continue
            val active = name == "$stream.jsonl"
            if (!name.startsWith("$stream.") || !name.endsWith(".jsonl")) continue
            val suffix = name.removePrefix("$stream.").removeSuffix(".jsonl")
            val sealed = suffix.length == 36 && runCatching { UUID.fromString(suffix).toString() == suffix }.getOrDefault(false)
            // Previous fixed-window files can still be replayed. Their names can be reused by an older running writer.
            if (!active && !sealed && !(suffix.toIntOrNull()?.let { it > 0 && it.toString() == suffix } ?: false)) continue
            val stat = try {
                Files.readAttributes(path, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
            } catch (_: NoSuchFileException) {
                continue
            }
            if (!stat.isRegularFile) continue
            archives.add(ReportFile(path, instance, active, sealed, stat.stamp(), null))
        }
    }
    val newest = archives.filterNot { it.active }.groupBy { it.stem }
        .mapValues { (_, entries) -> entries.maxBy { it.stamp.modified }.stamp }
    return archives.map { if (it.active) it.copy(newestArchive = newest[it.stem]) else it }
        .sortedWith(compareBy({ it.active }, { it.stamp.modified }, { it.path }))
}

/** A pull mount can be separate. Keep both the pull root and the role beneath it inside the configured spool. */
internal fun hasPullRoleDirectory(roleRoot: Path) =
    Files.isDirectory(roleRoot.parent, NOFOLLOW_LINKS) && Files.isDirectory(roleRoot, NOFOLLOW_LINKS)

internal fun validInstance(name: String) = name.isNotBlank() && name != "." && name != ".." &&
    name.toByteArray(Charsets.UTF_8).size <= 120 && name.none { it == '/' || it == '\\' || it.isISOControl() }

private fun BasicFileAttributes.stamp() = LogStamp(fileKey(), creationTime(), lastModifiedTime(), size())

internal fun deleteSealedFile(file: ReportFile): Boolean {
    val actual = Files.readAttributes(file.path, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
    return file.sealed && actual.isRegularFile && actual.stamp() == file.stamp && Files.deleteIfExists(file.path)
}

/** Fingerprint and payload reads use this one handle, even if Logback renames the path mid-request. */
internal class ReportSource(path: Path) : AutoCloseable {
    private val channel = FileChannel.open(path, READ, NOFOLLOW_LINKS)
    private val digest = MessageDigest.getInstance("SHA-256")
    private val shard = BillingShards.shard(path.fileName.toString().substringBefore('.'))
    init {
        if (shard != null) digest.update("billing-$shard\u0000".toByteArray(Charsets.US_ASCII))
    }
    private var firstRead = 0L
    private var lastSize = 0L
    private var inspectedEnd = 0L
    private var completeEnd = 0L
    var segment: String? = null
        private set
    fun availableBytes(scratch: ByteArray, limit: Long = Long.MAX_VALUE): Long {
        val size = minOf(channel.size(),limit)
        if (size < lastSize) throw EOFException("Source truncated")
        lastSize = size
        while (segment == null && firstRead < size) {
            val count = minOf(scratch.size.toLong(), size - firstRead).toInt()
            read(firstRead, scratch, count)
            val lf = (0 until count).firstOrNull { scratch[it] == 10.toByte() }
            val used = lf?.plus(1) ?: count
            digest.update(scratch, 0, used)
            firstRead += used
            if (lf != null) {
                val hash = HexFormat.of().formatHex(digest.digest())
                segment = if (shard == null) hash else shard.toString(16) + hash.substring(1)
            }
        }
        return size
    }

    fun bytes(start: Long, end: Long) = ByteArray(Math.toIntExact(end - start)).also { read(start, it, it.size) }

    /** PG batches stop on complete source events. Check only newly appended bytes if the writer is midway through a line. */
    fun completeThrough(size: Long, scratch: ByteArray): Long {
        var end = size
        while (end > inspectedEnd) {
            val count = minOf(scratch.size.toLong(), end - inspectedEnd).toInt()
            val start = end - count
            read(start, scratch, count)
            for (i in count - 1 downTo 0) {
                if (scratch[i] == 10.toByte()) {
                    completeEnd = start + i + 1
                    inspectedEnd = size
                    return completeEnd
                }
            }
            end = start
        }
        inspectedEnd = size
        return completeEnd
    }

    private fun read(position: Long, bytes: ByteArray, count: Int) {
        val buffer = ByteBuffer.wrap(bytes, 0, count)
        while (buffer.hasRemaining()) {
            if (Thread.currentThread().isInterrupted) throw InterruptedException()
            if (channel.read(buffer, position + buffer.position()) <= 0) throw EOFException("Source changed during read")
        }
    }

    override fun close() = channel.close()
}
