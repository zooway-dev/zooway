package org.zooway.control.tasks

import org.zooway.control.db.UNASSIGNED_UUID
import java.util.UUID
import org.springframework.jdbc.core.JdbcTemplate

// A revoked or deleted diagnostic Key still identifies the original authorization.
internal fun JdbcTemplate.diagnosticTask(id: UUID) = queryForObject("""SELECT EXISTS(
    SELECT FROM async_task_resource b JOIN account_api_key k ON k.id=b.concurrency_key_id AND k.team_id=b.team_id
    WHERE b.submission_request_id<>'$UNASSIGNED_UUID' AND b.submission_request_id=? AND b.kind='media'
        AND NOT b.deleted AND k.diagnostic)""", Boolean::class.java, id) == true
