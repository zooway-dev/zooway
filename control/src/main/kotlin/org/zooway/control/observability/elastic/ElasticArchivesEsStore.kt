package org.zooway.control.observability.elastic

import org.zooway.control.http.HistoryWindow
import org.zooway.control.observability.ObservationCursor
import org.zooway.control.observability.archive.model.ArchiveHeader
import org.zooway.control.observability.archive.model.ArchiveManifest
import org.zooway.control.observability.archive.model.ArchivePart
import org.zooway.control.observability.archive.model.ArchiveScope
import org.zooway.control.observability.archive.model.archiveHeader
import org.zooway.control.observability.textValue
import org.zooway.control.observability.unavailable
import java.time.Instant
import java.util.Base64
import java.util.HexFormat
import java.util.UUID
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ObjectNode

private fun ObjectNode.receivedAt(): Instant {
    val received = Instant.parse(path("archivedAt").asString())
    return textValue("previouslyArchivedAt")?.let { minOf(received, Instant.parse(it)) } ?: received
}

// Archive manifests and pieces may straddle a collector upgrade. Include the old daily and fixed inference stores.
private fun ElasticLogs.archiveTargets(requests: List<String>): String {
    val fixed = indices.fixedArchiveMapped()
    return targets.requests("archive", requests, false) + "," + targets.requests("inference", requests, fixed)
}

private fun archiveSort(field: String, type: String) = mapOf(field to mapOf("unmapped_type" to type))

private fun ElasticLogs.archiveHits(target: String, query: MutableMap<String,Any?>, size: Int): Sequence<JsonNode> = sequence {
    query["size"] = size
    while (true) {
        val hits = indices.search(target, query).path("hits").path("hits")
        yieldAll(hits.asSequence())
        if (hits.size() < size) break
        query["search_after"] = hits.last().path("sort")
    }
}

internal fun ElasticLogs.archiveHeaders(scope: ArchiveScope?, request: String?, key: UUID?, id: UUID?,
                                       after: ObservationCursor?, limit: Int, since: Instant, window: HistoryWindow? = null,
                                       teamId: UUID? = null): List<ArchiveManifest> {
    val from = maxOf(since,window?.from ?: since)
    if (window != null && from >= window.to) return emptyList()
    val terms = mutableListOf<Map<String,Any>>()
    fun term(field: String, value: String?) {
        if (value != null) terms += mapOf("term" to mapOf(field to value))
    }
    term("event","archive_manifest")
    term("requestId",request)
    term("archiveId",id?.toString())
    term("teamId",(scope?.team ?: teamId)?.toString())
    term("userId",scope?.user?.toString())
    term("keyId",key?.toString())
    // A raw provider refusal can contain private details masked on the public WebSocket.
    if (scope != null) terms += mapOf("bool" to mapOf("must_not" to mapOf("term" to mapOf("kind" to "realtime_error_output"))))
    val target = if (request != null) archiveTargets(listOf(request))
        else listOf(targets.window("archive",from,window?.to,"archivedAt",false),
            targets.window("inference",from,window?.to,"archivedAt",indices.fixedArchiveMapped())).joinToString(",")
    terms += targets.dates(target,"archivedAt",from,window?.to)
    val query = mutableMapOf<String,Any?>("size" to limit,"track_total_hits" to false,
        "query" to mapOf("bool" to mapOf("filter" to terms)),
        "sort" to listOf(archiveSort("occurredMicros","long"),mapOf("frame" to mapOf("missing" to 0,"unmapped_type" to "long")),
            archiveSort("archiveId","keyword")))
    if (after != null) query["search_after"] = listOf(after.micros,after.index,after.identity)
    // All copies of one logical manifest have the same public sort tuple. Move past them together.
    return archiveHits(target,query,limit).map { hit ->
        val source = hit.path("_source") as ObjectNode
        ArchiveManifest(source.archiveHeader(),source.receivedAt())
    }.distinctBy { it.header.id }.take(limit).toList()
}

internal fun ElasticLogs.previousArchiveHeaders(ids: List<UUID>, requests: List<String>): List<ArchiveManifest> {
    if (ids.isEmpty()) return emptyList()
    val filters = listOf(mapOf("term" to mapOf("event" to "archive_manifest")),
        mapOf("terms" to mapOf("archiveId" to ids.map { it.toString() })))
    val query = mutableMapOf<String,Any?>("track_total_hits" to false,"query" to mapOf("bool" to mapOf("filter" to filters)),
        "sort" to listOf(archiveSort("archiveId","keyword"),"_index"))
    return archiveHits(archiveTargets(requests),query,minOf(256,ids.size*2)).map { hit ->
        val row = hit.path("_source") as ObjectNode
        ArchiveManifest(row.archiveHeader(), row.receivedAt())
    }.toList()
}

/** Stream metadata in bounded pages for listings. A download reads only its requested range. */
internal fun ElasticLogs.archiveParts(headers: Map<UUID,ArchiveHeader>, from: Long = 0, until: Long? = null,
                                     withBytes: Boolean = false): Sequence<ArchivePart> = sequence {
    if (headers.isEmpty()) return@sequence
    val range = mutableMapOf("gte" to from)
    if (until != null) range["lt"] = until
    val terms = listOf(mapOf("term" to mapOf("event" to "archive_piece")),mapOf("range" to mapOf("piece" to range)),
        mapOf("exists" to mapOf("field" to "bodySha256")),
        mapOf("terms" to mapOf("archiveId" to headers.keys.map { it.toString() })))
    val size = if (withBytes) 8 else 512
    val query = mutableMapOf<String,Any?>("size" to size,"track_total_hits" to false,
        "query" to mapOf("bool" to mapOf("filter" to terms)),
        "sort" to listOf(archiveSort("archiveId","keyword"),archiveSort("piece","long"),"_index"))
    if (!withBytes) query["_source"] = mapOf("excludes" to listOf("body","output","logText"))
    val target = archiveTargets(headers.values.map { it.request })
    var previous: ArchivePart? = null
    for (hit in archiveHits(target,query,size)) {
        val row = hit.path("_source") as ObjectNode
        val header = row.archiveHeader()
        if (headers[header.id] != header) throw unavailable()
        val digest = try { HexFormat.of().parseHex(row.path("bodySha256").asString()) }
            catch (_: IllegalArgumentException) { throw unavailable() }
        val raw = if (withBytes) Base64.getDecoder().decode(row.path("body").asString()) else byteArrayOf()
        val part = ArchivePart(header.id,row.path("piece").longValue(),row.path("storedBytes").longValue(),digest,
            row.path("complete").asBoolean(),raw)
        val prior = previous
        if (prior != null && prior.id == part.id && prior.position == part.position) {
            if (prior.complete != part.complete || prior.size != part.size || !prior.digest.contentEquals(part.digest)) throw unavailable()
        } else yield(part)
        previous = part
    }
}
