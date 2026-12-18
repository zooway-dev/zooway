package org.zooway.common.files

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.channels.OverlappingFileLockException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.WRITE
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

/**
 * A live writer can be idle for days, or running in another Pod with the same PID. Its kernel lock
 * survives neither SIGKILL nor machine restart. A collector must obtain the same lock before touching
 * the writer's active filenames. No request thread waits for an operating-system lock.
 */
internal object DirectoryOwner {
    const val MARKER = ".llm-writer"
    const val REGISTRY = ".llm-writers.lock"
    // Keep one channel per configured volume/root. Closing a second descriptor for the same inode
    // can release a JVM's other POSIX record locks. The stable registry also survives deletion/reuse
    // of an empty instance directory, without leaving one perpetual lock file for every old Pod.
    private val channels = ConcurrentHashMap<Path, FileChannel>()
    private class Writer(val lock: FileLock, var users: Int = 1)
    private val writers = ConcurrentHashMap<Path, Writer>()

    fun open(directory: Path): AutoCloseable {
        val dir = directory.toAbsolutePath().normalize()
        writers.compute(dir) { _, writer ->
            if (writer != null) return@compute writer.also { it.users++ }
            Files.createDirectories(dir.parent)
            val lock = tryLock(dir.parent, "writer:" + dir.fileName) ?: throw IOException("Another process owns the spool directory: $dir")
            try {
                if (Files.notExists(dir, NOFOLLOW_LINKS)) Files.createDirectory(dir)
                check(Files.isDirectory(dir, NOFOLLOW_LINKS)) { "Invalid spool directory: $dir" }
                FileChannel.open(dir.resolve(MARKER), CREATE, WRITE, NOFOLLOW_LINKS).close()
                Writer(lock)
            } catch (error: Throwable) {
                lock.release()
                throw error
            }
        }
        return AutoCloseable {
            writers.computeIfPresent(dir) { _, writer ->
                if (--writer.users > 0) writer else { writer.lock.release(); null }
            }
        }
    }

    fun ifAbandoned(directory: Path, clean: (Path) -> Unit) {
        val dir = directory.toAbsolutePath().normalize()
        // Test the parent registry first. A busy writer's directory and marker need no lookup.
        if (!Files.isDirectory(dir.parent)) return
        tryLock(dir.parent, "writer:" + dir.fileName)?.use { if (marked(dir)) clean(dir) }
    }

    private fun marked(dir: Path) = Files.isDirectory(dir, NOFOLLOW_LINKS) && Files.isRegularFile(dir.resolve(MARKER), NOFOLLOW_LINKS)

    fun tryLock(registry: Path, name: String): FileLock? {
        val root = registry.toRealPath()
        val channel = channels.computeIfAbsent(root) { FileChannel.open(it.resolve(REGISTRY), CREATE, WRITE, NOFOLLOW_LINKS) }
        // A one-byte range is an advisory identifier, not allocated file contents. A hash collision
        // conservatively refuses access; it cannot cause another writer's data to be reclaimed.
        val hash = MessageDigest.getInstance("SHA-256").digest(name.toByteArray(Charsets.UTF_8))
        val slot = ByteBuffer.wrap(hash).long and 0x3fff_ffff_ffff_ffffL
        return try { channel.tryLock(slot, 1, false) } catch (_: OverlappingFileLockException) { null }
    }

    fun removeEmpty(dir: Path) {
        // Caller holds the abandoned directory's lease. Unknown entries, including links, are preserved.
        if (Files.newDirectoryStream(dir).use { entries -> entries.any { it.fileName.toString() != MARKER } }) return
        Files.deleteIfExists(dir.resolve(MARKER))
        Files.deleteIfExists(dir)
    }
}
