package org.zooway.common.observability.reporting

import org.zooway.common.files.DirectoryOwner
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardOpenOption.WRITE
import java.nio.file.attribute.PosixFilePermissions
import java.util.UUID
import org.slf4j.LoggerFactory

/** A blocked Filebeat can hold a deleted segment open indefinitely. Only capacity and age eviction use this. */
internal object DiagnosticEviction {
    private const val QUARANTINE = ".llm-diagnostic-eviction"
    private val privateMode = PosixFilePermissions.fromString("rwx------")
    private val permissions = PosixFilePermissions.asFileAttribute(privateMode)
    private val log = LoggerFactory.getLogger(javaClass)

    fun remove(file: ReportFile): Boolean {
        val source = file.path
        val name = source.fileName.toString()
        if (!file.sealed || !diagnosticName(name)) return false
        if ("unix" !in source.fileSystem.supportedFileAttributeViews()) return deleteSealedFile(file)
        // Pods may share only their pull mount and have different push-side capacity locks.
        // Claim and crash recovery use the same non-waiting lease on the segment's actual volume.
        val lock = DirectoryOwner.tryLock(source.parent.parent, "diagnostic-eviction:" + source.parent.fileName) ?: return false
        return lock.use { claim(file) }
    }

    private fun claim(file: ReportFile): Boolean {
        val source = file.path
        if (file.stamp.key == null) return deleteSealedFile(file)
        val attrs = try { attributes(source) } catch (_: UnsupportedOperationException) { return deleteSealedFile(file) }
        if (attrs["isRegularFile"] != true || attrs["fileKey"] != file.stamp.key ||
            attrs["size"] != file.stamp.size || attrs["lastModifiedTime"] != file.stamp.modified) return false
        val dir = source.parent.resolve(QUARANTINE)
        try {
            Files.createDirectory(dir, permissions)
        } catch (_: FileAlreadyExistsException) {
            // Validate its type and permissions below even if the mount ignored the creation mode.
        } catch (_: UnsupportedOperationException) {
            return deleteSealedFile(file)
        } catch (failure: IOException) {
            return unlinkOnly(file, failure)
        }
        if (!privateDirectory(dir)) return unlinkOnly(file, IOException("Quarantine ownership mode is unavailable"))
        // The name persists the original dev/inode across SIGKILL. Never replace an unfinished claim.
        val held = dir.resolve(identity(attrs) + "." + source.fileName)
        if (!Files.notExists(held, NOFOLLOW_LINKS)) return false
        try {
            Files.move(source, held, ATOMIC_MOVE)
        } catch (_: NoSuchFileException) {
            return false
        } catch (failure: IOException) {
            return unlinkOnly(file, failure)
        }
        return finish(held)
    }

    /** Finish this instance's interrupted claims even when usage is below its cap. */
    fun recover(directory: Path) {
        if ("unix" !in directory.fileSystem.supportedFileAttributeViews() || !Files.isDirectory(directory, NOFOLLOW_LINKS)) return
        val dir = directory.resolve(QUARANTINE)
        if (privateDirectory(dir))
            DirectoryOwner.tryLock(directory.parent, "diagnostic-eviction:" + directory.fileName)?.use { recoverDirectory(dir) }
    }

    private fun recoverDirectory(dir: Path) {
        if (!privateDirectory(dir)) return
        Files.newDirectoryStream(dir).use { claims -> for (held in claims) finish(held) }
        // Unknown entries and identity mismatches are preserved for inspection.
        if (Files.newDirectoryStream(dir).use { !it.iterator().hasNext() }) Files.deleteIfExists(dir)
    }

    private fun finish(held: Path): Boolean {
        val claim = held.fileName.toString()
        val name = claim.substringAfter('.', "")
        if (!diagnosticName(name)) return false
        val expected = claim.substringBefore('.')
        if (expected.substringBefore('_').toLongOrNull() == null || expected.substringAfter('_', "").toLongOrNull() == null) return false
        val attrs = attributes(held)
        if (attrs["isRegularFile"] != true || identity(attrs) != expected) {
            // A path was replaced between listing and the atomic move. Restore without overwriting
            // a concurrent replacement; a failed restoration leaves the mismatching object untouched.
            val public = held.parent.parent.resolve(name)
            try { Files.createLink(public, held); Files.delete(held) }
            catch (failure: IOException) { log.warn("diagnostic_eviction_identity_changed file={} error={}", held, failure.javaClass.simpleName) }
            return false
        }
        if ((attrs["nlink"] as Number).toLong() == 1L) {
            try {
                FileChannel.open(held, WRITE, NOFOLLOW_LINKS).use { channel ->
                    // Only this sweeper writes inside the 0700 directory. Recheck the pinned name
                    // after open: one link means all public names are gone, including any hard link.
                    val pinned = attributes(held)
                    if (pinned["fileKey"] == attrs["fileKey"] && (pinned["nlink"] as Number).toLong() == 1L)
                        channel.truncate(0)
                }
            } catch (failure: IOException) {
                log.warn("diagnostic_eviction_unlink_only file={} error={}", held, failure.javaClass.simpleName)
            }
        }
        return Files.deleteIfExists(held)
    }

    private fun attributes(path: Path) = Files.readAttributes(path, "unix:dev,ino,nlink,fileKey,isRegularFile,size,lastModifiedTime", NOFOLLOW_LINKS)
    private fun identity(attrs: Map<String, Any>) = "${attrs.getValue("dev")}_${attrs.getValue("ino")}"
    private fun privateDirectory(path: Path) = Files.isDirectory(path, NOFOLLOW_LINKS) && Files.getPosixFilePermissions(path, NOFOLLOW_LINKS) == privateMode

    private fun diagnosticName(name: String): Boolean {
        val stream = name.substringBefore('.')
        if (stream != "trace" && stream != "inference" && stream != "usage" || !name.endsWith(".jsonl")) return false
        val id = name.removePrefix("$stream.").removeSuffix(".jsonl")
        return id.length == 36 && runCatching { UUID.fromString(id).toString() == id }.getOrDefault(false)
    }

    private fun unlinkOnly(file: ReportFile, failure: IOException): Boolean {
        log.warn("diagnostic_eviction_unlink_only file={} error={}", file.path, failure.javaClass.simpleName)
        return deleteSealedFile(file)
    }
}
