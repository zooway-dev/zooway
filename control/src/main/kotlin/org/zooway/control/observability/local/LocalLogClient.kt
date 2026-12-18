package org.zooway.control.observability.local

import org.zooway.common.observability.reporting.BillingShards
import org.zooway.control.observability.isReportSegment
import java.io.IOException
import java.nio.channels.Channels
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardOpenOption.READ
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime

private fun markerFor(file: Path) = file.resolveSibling(file.fileName.toString().removeSuffix(".jsonl") + ".offset")

private fun readOffset(marker: Path): Long? {
    val bytes = try {
        FileChannel.open(marker, READ, NOFOLLOW_LINKS).use { Channels.newInputStream(it).readNBytes(21) }
    } catch (_: NoSuchFileException) {
        return null
    }
    if (bytes.size !in 2..20 || bytes.last() != 10.toByte()) throw IOException("Invalid segment checkpoint")
    val text = String(bytes, 0, bytes.size - 1, Charsets.US_ASCII)
    return text.takeIf { it.all { c -> c in '0'..'9' } }?.toLongOrNull()
        ?: throw IOException("Invalid segment checkpoint")
}

/** Only SHA-named segments from the directory receiver have checkpoints. Local log segments use their actual size. */
internal fun visibleReportSize(file: Path, actual: Long): Long {
    if (!file.parent.fileName.toString().startsWith("http-") ||
        !isReportSegment(file.fileName.toString().substringAfter('.').removeSuffix(".jsonl"))) return actual
    val committed = readOffset(markerFor(file)) ?: return 0
    // A writer can publish a newer (already data-forced) prefix between the directory stat and marker read.
    if (committed > actual && committed > Files.size(file)) throw IOException("Committed segment was truncated")
    return committed
}

internal data class LogFileId(val parent: Path, val stream: String, val identity: Any, val created: FileTime)
internal data class LogSource(val path: Path, val id: LogFileId, val size: Long, val modified: FileTime) {
    fun matches(offset: Long, anchor: ByteArray): Boolean {
        if (anchor.isEmpty()) return true
        return FileChannel.open(path, READ, NOFOLLOW_LINKS).use { channel ->
            channel.position(offset - anchor.size)
            Channels.newInputStream(channel).readNBytes(anchor.size).contentEquals(anchor)
        }
    }
}

internal class LocalLogClient(private val root: Path) {
    fun files(): List<LogSource> = buildList {
        for (service in listOf("gateway", "protocol")) {
            val serviceDir = root.resolve(service)
            if (Files.notExists(serviceDir) || Files.isSymbolicLink(serviceDir)) continue
            Files.walk(serviceDir, 2).use { paths ->
                for (path in paths.iterator()) {
                    if (serviceDir.relativize(path).nameCount != 2) continue
                    val name = path.fileName.toString()
                    val stem = name.substringBefore('.')
                    val stream = if (BillingShards.isBilling(stem)) "billing" else stem
                    if (stream !in setOf("billing", "trace") || !name.endsWith(".jsonl")) continue
                    val attrs = Files.readAttributes(path, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
                    if (attrs.isRegularFile) {
                        val id = LogFileId(path.parent, stream, attrs.fileKey() ?: path, attrs.creationTime())
                        val visible = visibleReportSize(path, attrs.size())
                        add(LogSource(path, id, visible, attrs.lastModifiedTime()))
                    }
                }
            }
        }
    }

    fun read(source: LogSource, start: Long, consume: (ByteArray, Int) -> Unit): ByteArray {
        var offset = start
        FileChannel.open(source.path, READ, NOFOLLOW_LINKS).use { channel ->
            channel.position(offset)
            val input = Channels.newInputStream(channel)
            val buffer = ByteArray(32 * 1024)
            while (offset < source.size && !Thread.currentThread().isInterrupted) {
                val n = input.read(buffer, 0, minOf(buffer.size.toLong(), source.size - offset).toInt())
                if (n < 0) throw java.io.EOFException()
                consume(buffer, n)
                offset += n
            }
            // A writer may truncate and regrow a file to the old size between successive scans.
            channel.position(maxOf(0, offset - 64))
            return input.readNBytes(minOf(64L, offset).toInt())
        }
    }
}
