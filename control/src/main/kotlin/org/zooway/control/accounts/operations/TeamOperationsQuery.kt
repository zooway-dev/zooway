package org.zooway.control.accounts.operations

import org.zooway.control.accounts.portal.requirePortalMember
import org.zooway.control.http.badInput
import org.zooway.control.http.HistoryWindow
import java.util.UUID
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional

@Component
@Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
internal class TeamOperationsQuery(private val db: JdbcTemplate) {
    private val sql = NamedParameterJdbcTemplate(db)

    fun limits(user: UUID, team: UUID): List<Map<String, Any?>> {
        db.requirePortalMember(user, team)
        return db.teamConcurrency(team)
    }

    fun tasks(user: UUID, team: UUID, kind: String, page: Int, size: Int, window: HistoryWindow,
              scope: String = "team"): Map<String, Any> {
        db.requirePortalMember(user, team)
        if (kind !in setOf("", "media", "batch", "media_batch") || page < 1 || size !in 1..100 ||
            scope !in setOf("team", "own")) badInput("Invalid task page")
        return sql.teamTasks(team, kind, page, size, window, user.takeIf { scope == "own" })
    }
}
