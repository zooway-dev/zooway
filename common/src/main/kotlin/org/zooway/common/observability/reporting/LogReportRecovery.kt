package org.zooway.common.observability.reporting

import org.zooway.common.config.LogReportingSettings
import org.zooway.common.files.DirectoryOwner
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.time.Instant
import org.slf4j.LoggerFactory

/** One maintenance worker. Independent volumes authorize a visit through the writer's existing lease. */
internal class LogReportRecovery(
    private val role: String, private val settings: LogReportingSettings, private val transport: LogReportTransport,
) {
    private val log = LoggerFactory.getLogger(javaClass)
    private data class Lane(val directory: Path, val instance: String, val stream: String, val stems: Set<String>)
    private val lanes = mutableMapOf<Lane, LogReportStream>()

    fun scan(push: Path, pull: Path, reported: Map<String, Set<String>>) {
        val visited = mutableSetOf<Path>()
        val diagnostics = setOf("trace", "inference")
        visit(push.parent, push) { dir ->
            visited.add(dir)
            recover(dir, dir.fileName.toString(), reported, diagnostics - reported.keys)
        }
        if (hasPullRoleDirectory(pull.parent)) visit(pull.parent, pull.takeIf { settings.mode == "pull" }) { dir ->
            visited.add(dir)
            recover(dir, dir.fileName.toString(), emptyMap(), diagnostics)
        }
        lanes.keys.removeIf { it.directory !in visited }
    }

    /** PG has already fenced this exact writer epoch. Both recovery routes share LogReportStream's receipt logic. */
    fun slotSnapshot(directory: Path, grant: org.zooway.common.slots.SlotGrant, root: Path, includeTail: Boolean): SlotSnapshot =
        snapshotSlot(directory,grant,root,settings,transport,includeTail)

    private fun visit(root: Path, own: Path?, action: (Path) -> Unit) {
        if (!Files.isDirectory(root, NOFOLLOW_LINKS)) return
        Files.newDirectoryStream(root).use { entries ->
            for (dir in entries) {
                if (Thread.currentThread().isInterrupted) throw InterruptedException()
                val name = dir.fileName.toString()
                if (dir == own || name == DirectoryOwner.REGISTRY || !validInstance(name)) continue
                try {
                    DirectoryOwner.ifAbandoned(dir, action)
                } catch (_: NoSuchFileException) {
                    // Another recovery already finished this directory.
                } catch (error: IOException) {
                    log.warn("log_orphan_recovery_failed role={} instance={} error={}", role, name, error.javaClass.simpleName)
                }
            }
        }
    }

    /** Caller holds recovery rights for this exact directory through upload, retention and removal. */
    fun recover(directory: Path, instance: String, streams: Map<String, Set<String>>, localOnly: Set<String>) {
        val orphanCutoff = Instant.now().minus(settings.disk.orphanRetention)
        val expiry = Instant.now().minus(settings.retention)
        DiagnosticEviction.recover(directory)
        val files = filesInDirectory(directory, instance, streams.values.flatten().toSet() + localOnly)
        for (file in files) {
            if (!file.sealed && file.stamp.modified.toInstant() <= orphanCutoff) {
                if (file.stamp.size == 0L) Files.deleteIfExists(file.path) else sealLogFile(file.path, file.stem)
            } else if (file.sealed && file.stem in localOnly && file.stamp.modified.toInstant() <= expiry) {
                DiagnosticEviction.remove(file)
            }
        }
        val present = files.mapTo(mutableSetOf()) { it.stem }
        for ((stream, stems) in streams) {
            val source = Lane(directory, instance, stream, stems)
            if (stems.none { it in present }) {
                lanes.remove(source)
                continue
            }
            val lane = lanes.getOrPut(source) {
                LogReportStream(role, stream, directory, transport, settings.interval.toMillis(), settings.retention, stems, instance)
            }
            lane.recover()
        }
        DirectoryOwner.removeEmpty(directory)
    }
}
