package org.zooway.control.observability.ingest

import org.zooway.control.observability.archive.RequestArchiveService
import org.zooway.control.observability.elastic.ElasticProjection
import org.zooway.control.observability.external.ExternalObservability
import org.zooway.control.observability.inference.InferenceRecordService
import org.zooway.control.observability.textValue
import jakarta.annotation.PostConstruct
import jakarta.annotation.PreDestroy
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.slf4j.LoggerFactory
import org.springframework.context.annotation.DependsOn
import org.springframework.core.env.Environment
import org.springframework.stereotype.Component
import org.springframework.web.server.ResponseStatusException
import tools.jackson.databind.node.ObjectNode

/** Original documents are immutable. Project only the small audit events used for routing statistics and ownership. */
@Component
@DependsOn("partitionMaintenance")
internal class CollectedLogJob(
    external: ExternalObservability, env: Environment,
    private val commits: ReportCommitService, private val records: InferenceRecordService,
    private val archives: RequestArchiveService,
) {
    private val elastic = external.archive
    private val pull = env.getProperty("control.observability.collection", "push") == "pull"
    private val projection = elastic?.let { ElasticProjection(it.indices) }
    private val log = LoggerFactory.getLogger(javaClass)
    private val worker = Executors.newSingleThreadScheduledExecutor(Thread.ofVirtual().name("collector-metadata").factory())
    private val interval = env.getRequiredProperty("control.elasticsearch.collector-poll-interval", Duration::class.java)
        .toMillis().also { require(it > 0) }

    private var nextLegacyCheck = System.nanoTime()

    init { require(!pull || external.elastic != null) { "Pull collection requires CONTROL_OBSERVABILITY_MODE=elk or elk-prometheus" } }

    @PostConstruct fun start() {
        if (projection != null) worker.scheduleWithFixedDelay(::poll, 0, interval, TimeUnit.MILLISECONDS)
    }
    @PreDestroy fun stop() { worker.shutdownNow() }

    private fun poll() {
        val source = projection ?: return
        val backlog = requireNotNull(elastic).indices.auditBacklog
        if (pull) retry("audit") { source.poll(accept = ::indexBatch) }
        else for (index in backlog) retry("audit") {
            source.poll(index, ::indexBatch)
            backlog.remove(index)
        }
        if (!records.captureEnabled || System.nanoTime() - nextLegacyCheck < 0) return
        retry("legacy inference") {
            if (!source.pendingBodies(::restoreBodies)) {
                val idleDelay = interval.coerceAtMost(10_000) * 6
                nextLegacyCheck = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(idleDelay)
            }
        }
    }

    private fun retry(name: String, work: () -> Unit) {
        try {
            work()
        } catch (e: Exception) {
            if (!worker.isShutdown) log.warn("Collector {} will retry ({})", name, e.message)
        }
    }

    private fun restoreBodies(events: List<ObjectNode>) {
        val target = requireNotNull(elastic)
        val (pieces, frames) = events.partition { it.textValue("event") == "archive_piece" }
        records.store(frames, target)
        val receipts = mutableMapOf<UUID, Instant>()
        for (piece in pieces) {
            piece.textValue("capturedAt")?.let { piece.put("timestamp", it) }
            val received = piece.textValue("archivedAt") ?: continue
            val id = UUID.fromString(piece.textValue("archiveId"))
            receipts.merge(id, Instant.parse(received), ::minOf)
        }
        archives.store(pieces, target, receipts)
    }

    private fun indexBatch(events: List<ObjectNode>) {
        try { project(events) } catch (e: ResponseStatusException) {
            if (e.statusCode.value() != 422) throw e
            for (event in events) {
                try { project(listOf(event)) } catch (failure: ResponseStatusException) {
                    if (failure.statusCode.value() != 422) throw failure
                    log.warn("Invalid collector request metadata requestId={} event={} reason={}",
                        event.textValue("requestId"), event.textValue("event"), failure.reason)
                }
            }
        }
    }

    private fun project(events: List<ObjectNode>) {
        commits.projectCollected(events)
        requireNotNull(elastic).storeTrace(events, collected = true)
    }
}
