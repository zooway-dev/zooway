package org.zooway.control.observability.archive

import org.zooway.control.http.HistoryWindow
import org.zooway.control.observability.ObservationCursor
import org.zooway.control.observability.archive.model.ArchiveHeader
import org.zooway.control.observability.archive.model.ArchiveItem
import org.zooway.control.observability.archive.model.ArchiveManifest
import org.zooway.control.observability.archive.model.ArchivePart
import org.zooway.control.observability.archive.model.ArchiveScope
import org.zooway.control.observability.archive.model.archiveHeader
import org.zooway.control.observability.instantFromMicros
import org.zooway.control.observability.invalidReport
import org.zooway.control.observability.unavailable
import java.sql.Timestamp
import java.time.Duration
import java.time.Instant
import java.util.UUID
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.RowCallbackHandler
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.stereotype.Repository
import tools.jackson.databind.node.ObjectNode

@Repository
internal class RequestArchiveQuery(db: JdbcTemplate) {
    private val sql = NamedParameterJdbcTemplate(db)

    fun headers(scope: ArchiveScope?, request: String?, key: UUID?, id: UUID?, since: Instant,
                after: ObservationCursor?, limit: Int, legacy: Long? = null, until: Instant? = null,
                teamId: UUID? = null): List<ArchiveManifest> {
        val filters = mutableListOf("NOT deleted","create_time>=:since")
        if (scope != null) filters += "kind<>'realtime_error_output'"
        val args = mutableMapOf<String,Any>("since" to HistoryWindow.sqlBound(since),"limit" to limit)
        if (until != null) { filters += "create_time<:until"; args["until"] = HistoryWindow.sqlBound(until) }
        fun match(name: String, value: Any?) {
            if (value != null) { filters += "$name=:$name"; args[name] = value }
        }
        match("request_id",request); match("key_id",key); match("id",id)
        match("team_id",scope?.team ?: teamId); match("user_id",scope?.user)
        if (legacy != null) match("cursor_id", legacy)
        if (after != null) {
            filters += "(occurred_at,greatest(frame,0),id)>(:at,:frame,:anchor)"
            args["at"] = Timestamp.from(instantFromMicros(after.micros))
            args["frame"] = after.index
            args["anchor"] = UUID.fromString(after.identity)
        }
        return sql.query("""SELECT * FROM report_archive WHERE ${filters.joinToString(" AND ")}
            ORDER BY occurred_at,greatest(frame,0),id LIMIT :limit""",args) { r,_ ->
            ArchiveManifest(archiveHeader(r),r.getTimestamp("create_time").toInstant())
        }
    }

    fun localItems(manifests: List<ArchiveManifest>, retention: Duration): List<ArchiveItem> {
        if (manifests.isEmpty()) return emptyList()
        val args = mapOf("ids" to manifests.map { it.header.id },"dates" to manifests.map { Timestamp.from(it.accepted) }.distinct())
        val sums = sql.query("""WITH fragments AS (
            SELECT p.archive_id,p.piece,p.bytes,p.complete,row_number() OVER (PARTITION BY p.archive_id ORDER BY p.piece)-1 AS expected
            FROM report_archive a JOIN report_archive_piece p ON p.archive_id=a.id AND p.archived_at=a.create_time
            WHERE a.id IN (:ids) AND a.create_time IN (:dates) AND p.archived_at IN (:dates) AND NOT a.deleted AND NOT p.deleted)
            SELECT archive_id,coalesce(sum(bytes) FILTER(WHERE piece=expected),0),count(*) FILTER(WHERE piece=expected),
                coalesce(max(piece) FILTER(WHERE complete)=max(piece) AND count(*)=max(piece)+1,false)
            FROM fragments GROUP BY archive_id""",args) { r,_ ->
            r.getObject(1,UUID::class.java) to Triple(r.getLong(2),r.getLong(3),r.getBoolean(4))
        }.toMap()
        return manifests.map { manifest ->
            val totals = sums[manifest.header.id] ?: Triple(0L,0L,false)
            manifest.item(totals.first,totals.second,totals.third,retention)
        }
    }

    /** Only a pre-existing PG archive can have a conflicting part when writes move to ES. */
    fun checkArchivedPieces(previous: Set<UUID>, pieces: Collection<ObjectNode>) {
        val expected = pieces.associateBy { UUID.fromString(it.path("archiveId").asString()) to it.path("piece").asLong() }
            .filterKeys { it.first in previous }
        if (expected.isEmpty()) return
        val ids = expected.keys.map { it.first.toString() }.toTypedArray()
        val numbers = expected.keys.map { it.second }.toLongArray()
        sql.jdbcTemplate.query("""SELECT p.archive_id,p.piece,encode(p.digest,'hex'),p.complete
            FROM unnest(?::uuid[],?::bigint[]) k(id,piece)
            JOIN report_archive a ON a.id=k.id
            JOIN report_archive_piece p ON p.archive_id=a.id AND p.archived_at=a.create_time AND p.piece=k.piece
            WHERE NOT a.deleted AND NOT p.deleted""", RowCallbackHandler { r ->
            val doc = expected.getValue(r.getObject(1,UUID::class.java) to r.getLong(2))
            if (doc.path("bodySha256").asString() != r.getString(3) || doc.path("complete").asBoolean() != r.getBoolean(4))
                invalidReport("Archive piece conflict")
        }, ids, numbers)
    }

    fun parts(headers: Map<UUID,ArchiveHeader>, from: Long = 0, until: Long? = null, withBytes: Boolean = false): Sequence<ArchivePart> = sequence {
        if (headers.isEmpty()) return@sequence
        val args = mutableMapOf<String,Any>("ids" to headers.keys,"lo" to from)
        if (until != null) args["hi"] = until
        val size = if (withBytes) 8 else 512
        val data = if (withBytes) "p.body" else "''::bytea"
        var next = ""
        while (true) {
            val rows = sql.query("""SELECT a.*,p.piece,p.bytes,p.digest,p.complete,p.elastic_id,$data AS raw
                FROM report_archive a JOIN report_archive_piece p ON a.id=p.archive_id AND a.create_time=p.archived_at
                WHERE a.id IN (:ids) AND NOT a.deleted AND NOT p.deleted AND p.piece>=:lo
                ${if (until == null) "" else "AND p.piece<:hi"} $next ORDER BY a.id,p.piece LIMIT $size""",args) { r,_ ->
                val h = archiveHeader(r)
                if (headers[h.id] != h) throw unavailable()
                ArchivePart(h.id,r.getLong("piece"),r.getLong("bytes"),r.getBytes("digest"),r.getBoolean("complete"),r.getBytes("raw"),r.getString("elastic_id"))
            }
            yieldAll(rows)
            if (rows.size < size) break
            next = "AND (a.id,p.piece)>(:last,:piece)"
            args["last"] = rows.last().id
            args["piece"] = rows.last().position
        }
    }
}
