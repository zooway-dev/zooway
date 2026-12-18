package org.zooway.common.files

import org.zooway.common.config.LocalDiskSettings
import org.zooway.common.id.UuidV7
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import org.slf4j.LoggerFactory
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.scheduling.annotation.Scheduled

/** Each JVM writes inside its own directory, including when several processes share java.io.tmpdir. */
object UploadWorkFiles {
    internal val defaultRoot = Path.of(System.getProperty("java.io.tmpdir")).resolve("zooway-uploads")
    private val boot = UuidV7.create().toString()
    private val directories = ConcurrentHashMap<Path, Path>()

    fun directory(root: Path = defaultRoot): Path = directories.computeIfAbsent(root.toAbsolutePath().normalize()) { parent ->
        val dir = parent.resolve(boot)
        DirectoryOwner.open(dir) // The OS releases this process-lifetime lease, including on SIGKILL.
        dir
    }

    fun create(prefix: String, suffix: String, root: Path = defaultRoot): Path =
        Files.createTempFile(directory(root), prefix, suffix)

    internal fun knownRoots(): Set<Path> = directories.keys

    internal fun expire(root: Path, cutoff: Instant) {
        if (!Files.isDirectory(root, NOFOLLOW_LINKS)) return
        Files.newDirectoryStream(root).use { children ->
            for (dir in children) {
                val name = dir.fileName.toString()
                if (name.length == 36 && runCatching { UUID.fromString(name).toString() == name }.getOrDefault(false))
                    DirectoryOwner.ifAbandoned(dir) { expireFiles(it, cutoff) }
            }
        }
    }

    private fun expireFiles(dir: Path, cutoff: Instant) {
        Files.newDirectoryStream(dir).use { files ->
            for (file in files) {
                val name = file.fileName.toString()
                if (name == DirectoryOwner.MARKER || !Files.isRegularFile(file, NOFOLLOW_LINKS)) continue
                if (Files.getLastModifiedTime(file, NOFOLLOW_LINKS).toInstant() <= cutoff) Files.deleteIfExists(file)
            }
        }
        DirectoryOwner.removeEmpty(dir)
    }
}

@ConditionalOnProperty(name = ["control.embedded-in-gateway"], havingValue = "false", matchIfMissing = true)
class UploadWorkCleaner(private val settings: LocalDiskSettings) {
    private val log = LoggerFactory.getLogger(javaClass)

    @Scheduled(fixedDelay = 60_000)
    fun expire() {
        val cutoff = Instant.now().minus(settings.orphanRetention)
        val roots = UploadWorkFiles.knownRoots() + setOf(UploadWorkFiles.defaultRoot,
            settings.directory.resolve("media-batch-results/.staging"))
        for (root in roots) {
            try { UploadWorkFiles.expire(root, cutoff) }
            catch (_: NoSuchFileException) { /* Another cleaner finished the same directory. */ }
            catch (error: Exception) { log.warn("upload_orphan_cleanup_failed root={} error={}",root,error.javaClass.simpleName) }
        }
    }
}
