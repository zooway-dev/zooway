package org.zooway.control.observability.archive

import org.zooway.control.observability.archive.model.ArchiveHeader
import org.zooway.control.observability.archive.model.ArchiveManifest
import org.zooway.control.observability.archive.model.archiveHeader
import org.zooway.control.observability.invalidReport
import org.zooway.control.observability.store.LOCK_REPORT_IDS
import java.sql.Timestamp
import java.util.HexFormat
import java.util.UUID
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.stereotype.Repository
import org.springframework.transaction.support.TransactionTemplate

@Repository
internal class RequestArchiveRepo(private val db: JdbcTemplate, private val tx: TransactionTemplate) {
    private val sql = NamedParameterJdbcTemplate(db)

    fun previous(ids: List<UUID>): List<ArchiveManifest> {
        if (ids.isEmpty()) return emptyList()
        return sql.query("SELECT * FROM report_archive WHERE id IN (:ids) AND NOT deleted",mapOf("ids" to ids)) { r,_ ->
            ArchiveManifest(archiveHeader(r),r.getTimestamp("create_time").toInstant())
        }
    }

    fun save(headers: Map<UUID, ArchiveHeader>, pieces: List<Array<Any?>>) {
        tx.executeWithoutResult { savePieces(pieces,saveHeaders(headers)) }
    }

    private fun savePieces(pieces: List<Array<Any?>>, accepted: Map<UUID, Timestamp>) {
        val inserted = db.batchUpdate("""INSERT INTO report_archive_piece(archive_id,piece,body,elastic_id,bytes,digest,complete,archived_at)
            VALUES (?,?,?,?,?,?,?,?) ON CONFLICT (archive_id,archived_at,piece) DO NOTHING""",
            pieces.map { it + accepted.getValue(it[0] as UUID) })
        // A rewritten JDBC batch can report SUCCESS_NO_INFO for a mix of inserts and conflicts.
        val verify = pieces.filterIndexed { index, _ -> inserted[index] != 1 }
        if (verify.isEmpty()) return
        val valid = db.queryForObject("""SELECT NOT EXISTS (SELECT FROM
            unnest(?::uuid[],?::bigint[],?::text[],?::boolean[],?::timestamptz[]) i(id,piece,sha,complete,at)
            WHERE NOT EXISTS (SELECT FROM report_archive_piece p WHERE p.archive_id=i.id AND p.piece=i.piece
                AND p.archived_at=i.at AND p.digest=decode(i.sha,'hex') AND p.complete=i.complete AND NOT p.deleted))""",
            Boolean::class.java,verify.map { it[0] as UUID }.toTypedArray(),verify.map { it[1] as Long }.toTypedArray(),
            verify.map { HexFormat.of().formatHex(it[5] as ByteArray) }.toTypedArray(),verify.map { it[6] as Boolean }.toTypedArray(),
            verify.map { accepted.getValue(it[0] as UUID).toInstant().toString() }.toTypedArray())
        if (valid != true) invalidReport("Archive piece conflict")
    }

    private fun saveHeaders(headers: Map<UUID, ArchiveHeader>): Map<UUID, Timestamp> {
        db.query(LOCK_REPORT_IDS, { _, _ -> Unit }, "report_archive", headers.keys.map(UUID::toString).toTypedArray())
        val h = headers.values
        db.update("""INSERT INTO report_archive(id,request_id,attempt_id,team_id,user_id,key_id,api,kind,content_type,filename,frame,occurred_at)
            SELECT * FROM unnest(?::uuid[],?::text[],?::text[],?::uuid[],?::uuid[],?::uuid[],?::text[],?::text[],
                ?::text[],?::text[],?::bigint[],?::timestamptz[]) i(id,request,attempt,team,member,key,api,kind,mime,name,frame,at)
            WHERE NOT EXISTS (SELECT FROM report_archive a WHERE a.id=i.id) ORDER BY i.id""",
            h.map { it.id }.toTypedArray(),h.map { it.request }.toTypedArray(),h.map { it.attempt }.toTypedArray(),
            h.map { it.team }.toTypedArray(),h.map { it.user }.toTypedArray(),h.map { it.key }.toTypedArray(),
            h.map { it.api }.toTypedArray(),h.map { it.kind }.toTypedArray(),h.map { it.mime }.toTypedArray(),
            h.map { it.filename }.toTypedArray(),h.map { it.frame ?: -1L }.toTypedArray(),h.map { it.at.toString() }.toTypedArray())
        val stored = previous(headers.keys.toList())
        if (stored.size != headers.size || stored.any { it.header != headers[it.header.id] }) invalidReport("Archive identity conflict")
        return stored.associate { it.header.id to Timestamp.from(it.accepted) }
    }
}
