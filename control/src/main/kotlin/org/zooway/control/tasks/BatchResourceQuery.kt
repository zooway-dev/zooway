package org.zooway.control.tasks

import org.zooway.common.media.MediaSubmission
import org.zooway.common.tasks.MediaTaskPage
import org.zooway.common.tasks.BatchResource
import org.zooway.control.batch.manifest.batchFileTokenBound
import org.zooway.control.http.badInput
import org.zooway.control.http.missing
import org.zooway.control.tasks.store.batchMeterPending
import org.zooway.control.tasks.store.findTaskResource
import org.zooway.control.tasks.store.listTaskResources
import org.zooway.control.tasks.store.mediaTaskPage
import java.sql.ResultSet
import java.util.UUID
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Repository
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional
import tools.jackson.databind.ObjectMapper

@Repository
internal class BatchResourceQuery(private val db: JdbcTemplate, private val mapper: ObjectMapper) {
    fun find(team: UUID, kind: String, id: String) = db.loadResource(mapper, team, kind, id)

    fun tokens(endpoint: String, native: String) = db.batchFileTokenBound(endpoint, native)
    fun pending(team: UUID, file: String?) = db.batchMeterPending(team, file)
    fun list(team: UUID, kind: String, limit: Int, ascending: Boolean, cursor: BatchResource?, purpose: String?, apis: Set<String>?) =
        db.listTaskResources(team, kind, limit, ascending, cursor, purpose, apis, mapper::resource)

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    fun mediaPage(team: UUID, kind: String, apis: Set<String>, page: Int, size: Int): MediaTaskPage {
        if (kind != "media") missing()
        if (page !in 1..500 || size !in 1..500) badInput("Invalid page number or page size")
        return db.mediaTaskPage(team, apis, page, size, mapper::resource)
    }
}

internal fun JdbcTemplate.loadResource(mapper: ObjectMapper, team: UUID, kind: String, id: String,
                                      submission: UUID? = null, includeDeleted: Boolean = false) =
    findTaskResource(team, kind, id, submission, includeDeleted, mapper::resource)

private fun ObjectMapper.resource(row: ResultSet, @Suppress("UNUSED_PARAMETER") index: Int) = BatchResource(
    row.getString("id"), row.getString("kind"), row.getString("endpoint_id"), row.getString("public_model"),
    row.getString("upstream_id"), row.getString("purpose"), row.getString("input_file_id").ifEmpty { null }, row.getLong("created_at_ms"),
    row.getString("media_submission").takeUnless { it == "{}" }?.let { readValue(it, MediaSubmission::class.java) })
