package org.zooway.control.observability.archive

import org.zooway.control.config.InferenceRetention
import org.zooway.control.http.HistoryWindow
import org.zooway.control.observability.ObservationCursor
import org.zooway.control.observability.archive.model.ArchiveHeader
import org.zooway.control.observability.archive.model.ArchiveItem
import org.zooway.control.observability.archive.model.ArchiveManifest
import org.zooway.control.observability.archive.model.ArchivePart
import org.zooway.control.observability.archive.model.ArchiveScope
import org.zooway.control.observability.archive.model.archiveHeader
import org.zooway.control.observability.archive.model.archiveSequence
import org.zooway.control.observability.archive.model.mergeArchiveParts
import org.zooway.control.observability.elastic.ElasticLogs
import org.zooway.control.observability.elastic.archiveHeaders
import org.zooway.control.observability.elastic.archiveParts
import org.zooway.control.observability.elastic.previousArchiveHeaders
import org.zooway.control.observability.epochMicros
import org.zooway.control.observability.external.ExternalObservability
import org.zooway.control.observability.invalidReport
import org.zooway.control.observability.sha256
import org.zooway.control.observability.textValue
import org.zooway.control.observability.unavailable
import java.io.OutputStream
import java.time.Instant
import java.util.Base64
import java.util.HexFormat
import java.util.UUID
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Service
import org.springframework.web.server.ResponseStatusException
import tools.jackson.databind.node.ObjectNode

@Service
internal class RequestArchiveService(
    private val postgres: RequestArchiveQuery,
    private val repository: RequestArchiveRepo,
    history: InferenceRetention,
    private val external: ExternalObservability? = null,
) {
    val retention = history.retention
    val captureEnabled = history.enabled

    private fun cutoff() = Instant.now().minus(retention)

    fun store(events: List<ObjectNode>, elastic: ElasticLogs? = external?.elastic,
              legacyReceipts: Map<UUID, Instant> = emptyMap()) = prepare(events, elastic, legacyReceipts)()

    fun prepare(events: List<ObjectNode>, elastic: ElasticLogs? = external?.elastic,
                legacyReceipts: Map<UUID, Instant> = emptyMap()): () -> Unit {
        if (!captureEnabled || events.isEmpty()) return {}
        val headers = mutableMapOf<UUID, ArchiveHeader>()
        val pieces = mutableListOf<Array<Any?>>()
        val manifests = mutableMapOf<String,ObjectNode>()
        val documents = mutableMapOf<String,ObjectNode>()
        for (event in events) {
            if (event.has("bodyEncoding")) invalidReport("Archive pieces must use plain Base64")
            val header = event.archiveHeader()
            val previous = headers.putIfAbsent(header.id,header)
            if (previous != null && previous != header) invalidReport("Archive identity conflict")
            val index = event.archiveSequence("piece")
            val complete = event.get("complete")?.takeIf { it.isBoolean }?.booleanValue() ?: invalidReport("Missing archive status")
            val encoded = event.textValue("body") ?: invalidReport("Missing archive bytes")
            if (encoded.length > 262144) invalidReport("Archive piece is too large")
            val raw = try { Base64.getDecoder().decode(encoded) } catch (_: IllegalArgumentException) { invalidReport("Invalid archive bytes") }
            val digest = sha256(raw)
            if (elastic == null) {
                pieces += arrayOf(header.id,index,raw,"",raw.size,digest,complete)
                continue
            }
            val doc = event.deepCopy().put("capturedAt",header.at.toString()).put("occurredMicros",header.at.epochMicros())
                .put("storedBytes",raw.size).put("bodySha256",HexFormat.of().formatHex(digest))
            doc.remove("previouslyArchivedAt")
            elastic.indices.validateAlternateTime(doc)
            if (previous == null) {
                val manifest = doc.deepCopy().put("event","archive_manifest")
                for (field in listOf("piece","body","bodySha256","storedBytes","complete","output")) manifest.remove(field)
                legacyReceipts[header.id]?.let { manifest.put("previouslyArchivedAt",it.toString()) }
                manifests[elastic.identity(listOf("manifest",header.id.toString()))] = manifest
            }
            val existing = documents.putIfAbsent(elastic.identity(listOf("archive",header.id.toString(),index)),doc)
            if (existing != null && (existing["bodySha256"] != doc["bodySha256"] || existing["complete"] != doc["complete"]))
                invalidReport("Archive piece conflict")
        }
        if (elastic != null) {
            val previous = repository.previous(headers.keys.toList()).associateBy { it.header.id }
            for ((id, original) in previous) {
                if (headers[id] != original.header) invalidReport("Archive identity conflict")
                val oldest = legacyReceipts[id]?.let { minOf(it, original.accepted) } ?: original.accepted
                manifests.getValue(elastic.identity(listOf("manifest",id.toString()))).put("previouslyArchivedAt",oldest.toString())
            }
            if (previous.isNotEmpty()) postgres.checkArchivedPieces(previous.keys, documents.values)
            return {
                // An archive's immutable owner is confirmed before any of its pieces are published.
                elastic.storeBodies(manifests, refresh = false)
                elastic.storeBodies(documents)
            }
        }
        return { repository.save(headers, pieces) }
    }

    fun list(scope: ArchiveScope?, request: String?, key: UUID?, after: String, limit: Int, id: UUID? = null,
             window: HistoryWindow? = null, teamId: UUID? = null): List<ArchiveItem> {
        if (limit !in 1..101) throw ResponseStatusException(HttpStatus.BAD_REQUEST)
        if (!captureEnabled) return emptyList()
        if (scope != null && teamId != null && teamId != scope.team) return emptyList()
        val since = maxOf(cutoff(), window?.from ?: Instant.MIN)
        if (window != null && since >= window.to) return emptyList()
        val cursor = ObservationCursor.read(after) { legacy ->
            postgres.headers(scope,request,key,id,since,null,1,legacy,window?.to,teamId).singleOrNull()?.header?.position()
        }
        if (cursor != null && (cursor.kind != "archive" || runCatching { UUID.fromString(cursor.identity) }.isFailure))
            throw ResponseStatusException(HttpStatus.BAD_REQUEST,"Invalid archive cursor")
        val remote = external?.archive
        if (remote == null) return postgres.localItems(
            postgres.headers(scope,request,key,id,since,cursor,limit,until=window?.to,teamId=teamId),retention)
        val manifests = mutableListOf<ArchiveManifest>()
        var position = cursor
        while (manifests.size < limit) {
            val remaining = limit - manifests.size
            val local = postgres.headers(scope,request,key,id,since,position,remaining,until=window?.to,teamId=teamId)
            val matches = remote.archiveHeaders(scope,request,key,id,position,remaining,since,window,teamId)
            val batch = (local + matches).distinctBy { it.header.id }.sortedBy { it.header.position() }.take(remaining)
            if (batch.isEmpty()) break
            // Mode changes may have given this archive a manifest in both stores. Its first receipt determines
            // expiry, including the interval before the old store reclaims its last physical copy.
            val earlier = (repository.previous(matches.map { it.header.id }) + remote.previousArchiveHeaders(batch.map { it.header.id },batch.map { it.header.request }))
                .groupBy { it.header.id }
            for (candidate in batch) {
                val copies = earlier[candidate.header.id].orEmpty() + candidate
                if (copies.any { it.header != candidate.header }) throw unavailable()
                val first = copies.minBy { it.accepted }
                if (first.accepted >= since && (window == null || first.accepted < window.to)) manifests += first
            }
            if (batch.size < remaining) break
            position = batch.last().header.position()
        }
        if (manifests.isEmpty()) return emptyList()
        val headers = manifests.associate { it.header.id to it.header }
        val coverage = mutableMapOf<UUID, Coverage>()
        val archiveParts = mergeArchiveParts(postgres.parts(headers),remote.archiveParts(headers))
        for (p in archiveParts) coverage.getOrPut(p.id) { Coverage() }.add(p)
        return manifests.map { m ->
            val total = coverage[m.header.id] ?: Coverage()
            m.item(total.bytes,total.pieces,total.complete,retention)
        }
    }

    private class Coverage(var pieces: Long = 0, var bytes: Long = 0, var complete: Boolean = false) {
        fun add(part: ArchivePart) {
            complete = part.position == pieces && part.complete
            if (part.position == pieces) { pieces++; bytes += part.size }
        }
    }

    fun write(item: ArchiveItem, output: OutputStream) {
        val headers = mapOf(item.id to item.header())
        val remote = external?.archive
        var start = 0L
        while (start < item.pieces) {
            val end = minOf(start + 8, item.pieces)
            val pg = postgres.parts(headers,start,end,true)
            val es = remote?.archiveParts(headers,start,end,true) ?: emptySequence()
            val chunks = mergeArchiveParts(pg,es).toList()
            if (chunks.size.toLong() != end - start) throw unavailable()
            val refs = chunks.map { it.externalId }.filter(String::isNotEmpty)
            val docs = if (refs.isEmpty()) emptyMap() else remote?.readBodies(refs, archives = true) ?: throw unavailable()
            for (chunk in chunks) {
                val raw = if (chunk.externalId.isEmpty()) chunk.bytes else Base64.getDecoder().decode(docs.getValue(chunk.externalId).path("body").asString())
                if (chunk.position != start || raw.size.toLong() != chunk.size || !sha256(raw).contentEquals(chunk.digest)) throw unavailable()
                output.write(raw)
                start++
            }
        }
    }
}
