package org.zooway.common.observability.reporting

import org.zooway.common.config.LogReportingSettings
import org.zooway.common.slots.SlotFile
import org.zooway.common.slots.SlotGrant
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.security.MessageDigest
import java.util.HexFormat
import org.slf4j.LoggerFactory

/** Only immutable UUID segments can be unlinked. A stale open handle can still append to an old active inode. */
internal class SlotSnapshot(val files: List<SlotFile>, private val listed: List<ReportFile>,
                            private val directory: Path, private val archive: Path) {
    fun clean(keepTail: Boolean, purge: Boolean): Boolean {
        val byName = files.groupBy { it.name }
        for (file in listed.filter { it.sealed }) {
            if (byName.getValue(file.path.fileName.toString()).any { it.length == file.stamp.size }) deleteSealedFile(file)
        }
        if (keepTail && (listed.any { !it.sealed } || Files.isDirectory(archive.resolve("tails")))) retireDirectory()
        if (!keepTail) {
            // Graceful shutdown or a positive UID termination signal means no writer can still hold this file.
            for (file in listed.filterNot { it.sealed }) {
                if (Files.size(file.path) == file.stamp.size && Files.getLastModifiedTime(file.path) == file.stamp.modified)
                    Files.deleteIfExists(file.path)
            }
        }
        val now = System.currentTimeMillis()
        for ((hash, records) in files.groupBy { it.sha256 }) {
            if (records.all { it.complete == it.length && it.retainUntilMs <= now }) Files.deleteIfExists(archive.resolve(hash))
        }
        if (keepTail) return false
        val tails = archive.resolve("tails")
        if (!removeEmpty(tails)) return false
        if (!removeEmpty(directory)) return false
        if (purge && Files.isDirectory(archive, NOFOLLOW_LINKS)) {
            // This verified epoch owns these content-addressed snapshots. Never traverse links or adjacent epochs.
            Files.newDirectoryStream(archive).use { entries ->
                for (entry in entries) {
                    val name = entry.fileName.toString()
                    val hash = name.length == 64 && name.all { it in '0'..'9' || it in 'a'..'f' }
                    val unfinishedCopy = name.startsWith(".copy-") && name.endsWith(".tmp")
                    if ((hash || unfinishedCopy) && Files.isRegularFile(entry, NOFOLLOW_LINKS))
                        Files.deleteIfExists(entry)
                }
            }
            return removeEmpty(archive)
        }
        return true
    }

    private fun removeEmpty(path: Path): Boolean = try {
        Files.deleteIfExists(path)
        true
    } catch (_: java.nio.file.DirectoryNotEmptyException) { false }

    private fun retireDirectory() {
        val tails = archive.resolve("tails")
        if (!Files.exists(tails,NOFOLLOW_LINKS)) {
            if (!Files.isDirectory(directory,NOFOLLOW_LINKS)) return
            Files.createDirectories(archive)
            Files.move(directory,tails,ATOMIC_MOVE)
        }
        // Open descriptors follow the moved directory. A late reopen through the original epoch name also finds it.
        // If the old process recreated a directory in the rename gap, audit reads both known locations.
        if (!Files.exists(directory,NOFOLLOW_LINKS)) {
            try { Files.createSymbolicLink(directory,directory.parent.relativize(tails)) }
            catch (_: java.nio.file.FileAlreadyExistsException) { }
        }
    }
}

internal fun snapshotSlot(directory: Path, grant: SlotGrant, root: Path, settings: LogReportingSettings,
                          transport: LogReportTransport, includeTail: Boolean): SlotSnapshot {
    val archive = grant.directory(root.resolve(".retained"))
    val tails = archive.resolve("tails")
    if (Files.isSymbolicLink(directory)) {
        check(directory.parent.resolve(Files.readSymbolicLink(directory)).normalize() == tails) { "Unexpected slot archive link" }
    }
    val locations = listOf(directory,tails).filter { Files.isDirectory(it,NOFOLLOW_LINKS) }
    if (grant.kind == "recovery" && locations.isEmpty()) {
        // prepare can commit before the previous owner unlinks both locations and loses its finish reply.
        // Accept positive absence only. I/O errors or an unexpected inode must keep the slot fenced.
        val epochGone = Files.notExists(directory, NOFOLLOW_LINKS) || Files.isSymbolicLink(directory)
        check(!grant.directoryRequired && epochGone && Files.notExists(tails, NOFOLLOW_LINKS)) {
            "Previously opened slot directory is missing or inaccessible"
        }
    }
    val files = locations.flatMap { filesInDirectory(it,grant.instance(),BillingShards.stemsFor(0,1)) }
    val records = grant.manifest.associateBy { it.name to it.segment }.toMutableMap()
    val inspected = mutableSetOf<String>()
    val lane = LogReportStream(grant.pool.role,"billing",directory,transport,settings.interval.toMillis(),instance=grant.instance())
    val log = LoggerFactory.getLogger("org.zooway.slots.recovery")
    for (file in files) {
        if (!includeTail && !file.sealed) continue
        val name = file.path.fileName.toString()
        ReportSource(file.path).use { source ->
            val scratch = ByteArray(16 * 1024)
            val length = source.availableBytes(scratch,file.stamp.size)
            check(length == file.stamp.size) { "Slot file shrank during recovery" }
            val segment = source.segment.orEmpty()
            val previous = records[name to segment]
            // An immutable segment ID and unchanged append-only length need no body reread on routine audits.
            if (grant.kind == "audit" && previous?.length == length) return@use
            val complete = source.completeThrough(length,scratch)
            if (grant.kind == "audit" && (previous == null || length > previous.length))
                log.warn("slot_late_write instance={} file={} previous={} visible={}",grant.instance(),name,previous?.length,length)
            if (includeTail) {
                val until = if (complete < length) System.currentTimeMillis()+grant.archiveRetentionMs else file.stamp.modified.toMillis()+settings.retention.toMillis()
                val hash = snapshotHash(source,length,archive,until > System.currentTimeMillis(),previous)
                inspected.add(hash)
                records[name to segment] = SlotFile(name,segment,length,complete,hash,until)
                if (complete < length && previous?.sha256 != hash)
                    log.warn("slot_tail_fragment instance={} file={} complete={} visible={} sha256={}",grant.instance(),name,complete,length,hash)
            }
            if (complete > 0) lane.confirmPrefix(source,segment,complete)
        }
    }
    if (includeTail && grant.kind == "recovery") {
        // A previous recovery may have removed an acknowledged sealed source just before losing its lease.
        for (record in records.values) {
            if (record.sha256 !in inspected && record.retainUntilMs > System.currentTimeMillis())
                verifyArchive(archive.resolve(record.sha256),record.length,record.sha256)
        }
    }
    return SlotSnapshot(records.values.sortedWith(compareBy({ it.name },{ it.segment })),files,directory,archive)
}

private fun snapshotHash(source: ReportSource, length: Long, archive: Path, retain: Boolean, previous: SlotFile?): String {
    // Digest exactly the captured length, even when an old writer wakes during the copy.
    fun digest(end: Long, output: java.io.OutputStream?): String {
        val md = MessageDigest.getInstance("SHA-256")
        var offset = 0L
        while (offset < end) {
            val next = minOf(end,offset+64*1024)
            val bytes = source.bytes(offset,next)
            md.update(bytes)
            output?.write(bytes)
            offset = next
        }
        return HexFormat.of().formatHex(md.digest())
    }
    if (previous != null && previous.segment.isNotEmpty()) {
        check(length >= previous.length && digest(previous.length,null) == previous.sha256) { "Previously archived bytes changed" }
    }
    val hash = digest(length,null)
    if (!retain) return hash
    Files.createDirectories(archive)
    val target = archive.resolve(hash)
    if (!Files.exists(target,NOFOLLOW_LINKS)) {
        val tmp = Files.createTempFile(archive,".copy-",null)
        try {
            Files.newOutputStream(tmp).use { check(digest(length,it) == hash) }
            Files.move(tmp,target,ATOMIC_MOVE)
        } finally { Files.deleteIfExists(tmp) }
    }
    verifyArchive(target,length,hash)
    return hash
}

private fun verifyArchive(target: Path, length: Long, hash: String) {
    val verify = MessageDigest.getInstance("SHA-256")
    Files.newInputStream(target,NOFOLLOW_LINKS).use { input ->
        java.security.DigestInputStream(input,verify).transferTo(java.io.OutputStream.nullOutputStream())
    }
    check(Files.size(target) == length && HexFormat.of().formatHex(verify.digest()) == hash) { "Invalid archived slot segment" }
}
