package org.zooway.control.directory.store

import org.zooway.control.accounts.OperatorIdentity
import org.zooway.control.accounts.state.requireSecurityActor
import org.zooway.control.http.badInput
import org.zooway.control.http.directorySummary
import org.zooway.control.http.missing
import java.sql.Timestamp
import java.util.UUID
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import tools.jackson.databind.json.JsonMapper

@Service
internal class DirectoryHistoryQuery(private val db: JdbcTemplate) {
    private val json = JsonMapper.shared()

    @Transactional(readOnly=true)
    fun detail(actor: OperatorIdentity, source: String, id: UUID): Map<String,Any?> {
        db.requireSecurityActor(actor)
        return db.query("""SELECT * FROM directory_sync_run WHERE source_id=? AND id=? AND NOT deleted""",
            { r,_ -> fields(r) + mapOf("details" to json.readTree(r.getString("details"))) },
            source,id).singleOrNull() ?: missing()
    }

    private fun fields(r: java.sql.ResultSet): Map<String,Any?> = mapOf("runId" to r.getObject("id",UUID::class.java),
        "sourceId" to r.getString("source_id"),"createTime" to r.getTimestamp("create_time").toInstant(),"mode" to r.getString("mode"),
        "status" to r.getString("status"),"configVersion" to r.getLong("config_version"),"diffDigest" to r.getString("diff_digest"),
        "stats" to json.readTree(r.getString("stats")),"errorSummary" to directorySummary(r.getString("error_summary")))

    @Transactional(readOnly=true)
    fun list(actor: OperatorIdentity, source: String, size: Int, before: UUID?): List<Map<String,Any?>> {
        db.requireSecurityActor(actor)
        if (size !in 1..200) badInput("Directory history size must be between 1 and 200.")
        val select = """SELECT id,source_id,create_time,mode,status,config_version,diff_digest,stats,error_summary FROM directory_sync_run
            WHERE source_id=? AND NOT deleted"""
        val order = " ORDER BY create_time DESC,id DESC LIMIT ?"
        if (before == null) return db.query(select + order, { r,_ -> fields(r) },source,size)
        val stamp = db.queryForList("SELECT create_time FROM directory_sync_run WHERE source_id=? AND id=? AND NOT deleted",
            Timestamp::class.java,source,before).singleOrNull() ?: missing()
        return db.query(select + " AND (create_time,id)<(?,?)" + order, { r,_ -> fields(r) },source,stamp,before,size)
    }
}
