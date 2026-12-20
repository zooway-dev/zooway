package org.zooway.control.publishing

import org.zooway.common.i18n.uiText
import org.zooway.control.accounts.auth.PORTAL_MEMBERS
import org.zooway.control.http.badInput
import org.zooway.control.pricing.CURRENT_TEAM_TERMS
import org.zooway.control.publishing.InboxAudience.activeUsers
import org.zooway.control.publishing.InboxAudience.visible
import java.util.UUID
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional

internal object InboxAudience {
    const val activeUsers = "(SELECT id,login FROM account_user WHERE status='active' AND NOT deleted)"
    const val members = """FROM $PORTAL_MEMBERS m JOIN $activeUsers u ON u.id=m.user_id
        JOIN account_team t ON t.id=m.team_id AND NOT t.deleted"""
    // Receipts capture who was present at send time. Team/group mail also requires a current matching membership.
    const val visible = """NOT r.deleted AND NOT c.deleted AND r.user_id=?
        AND EXISTS (SELECT FROM $activeUsers u WHERE u.id=r.user_id)
        AND (c.target_scope='all' OR c.target_scope='user:'||r.user_id::text OR EXISTS(SELECT FROM $PORTAL_MEMBERS m
            JOIN account_team t ON t.id=m.team_id AND NOT t.deleted
            LEFT JOIN $CURRENT_TEAM_TERMS terms ON terms.team_id=m.team_id
            WHERE m.user_id=r.user_id AND NOT m.deleted AND
                (c.target_scope='team:'||m.team_id::text OR c.target_scope='group:'||terms.group_id)))"""
}

@Component
internal class InboxQuery(private val db: JdbcTemplate) {
    private val fields = """c.id,c.category,c.target_scope AS "targetScope",c.target_label AS "targetLabel",c.title,c.content,
        c.create_time AS "sentAt",(SELECT count(*) FROM inbox_recipient r WHERE r.campaign_id=c.id AND NOT r.deleted) AS "sentCount",
        (SELECT count(*) FROM inbox_recipient r WHERE r.campaign_id=c.id AND NOT r.deleted AND r.read_at<>TIMESTAMPTZ 'epoch') AS "readCount" """
    private val targets = """(SELECT 'all' AS scope,?::text AS label,0 AS rank
        UNION ALL SELECT 'group:'||id,id,1 FROM pricing_group WHERE NOT deleted
        UNION ALL SELECT 'team:'||id,name,2 FROM account_team WHERE NOT deleted
        UNION ALL SELECT 'user:'||id,login,3 FROM $activeUsers u) destinations"""

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    fun destinations(page: Int, size: Int, kind: String, q: String): PublishingPage {
        if (kind !in setOf("", "group", "team", "user")) badInput(uiText("inbox.kind"))
        val needle = q.trim()
        val from = """FROM $targets WHERE (? = '' OR split_part(scope,':',1) = ?)
            AND (? = '' OR strpos(lower(label),lower(?)) > 0
                 OR strpos(lower(substr(scope, strpos(scope, ':') + 1)), lower(?)) > 0)"""
        return db.publishingPage(page, size, "scope,label", from, "rank,label,scope",
            uiText("inbox.everyone"), kind, kind, needle, needle, needle)
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    fun campaigns(page: Int, size: Int) = db.publishingPage(page, size, fields, "FROM inbox_campaign c WHERE NOT c.deleted",
        "c.create_time DESC,c.id")

    fun campaign(id: UUID): Map<String, Any?> =
        db.queryForMap("SELECT $fields FROM inbox_campaign c WHERE c.id=?", id)

    fun destination(scope: String, system: Boolean): String = when {
        scope == "all" -> uiText("inbox.everyone")
        scope.startsWith("team:") -> lookup("SELECT name FROM account_team WHERE id=? AND NOT deleted", audienceId(scope))
        scope.startsWith("user:") -> {
            // A billing notice can settle after its owner was disabled. Keep its event receipt without adding a recipient.
            val users = if (!system) "$activeUsers u" else "account_user"
            lookup("SELECT login FROM $users WHERE id=?", audienceId(scope))
        }
        scope.startsWith("group:") -> lookup("SELECT id FROM pricing_group WHERE id=? AND NOT deleted", scope.substring(6))
        else -> badInput("Unknown inbox destination")
    }

    private fun audienceId(scope: String): UUID = try {
        UUID.fromString(scope.substring(5)).also { if (it.toString() != scope.substring(5)) badInput("Invalid recipient ID") }
    } catch (_: IllegalArgumentException) { badInput("Invalid recipient ID") }

    private fun lookup(sql: String, id: Any) =
        db.queryForList(sql, String::class.java, id).singleOrNull() ?: badInput("Unknown inbox destination")

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    fun messages(user: UUID, page: Int, size: Int) = db.publishingPage(page, size,
        """c.id,c.category,c.title,c.content,left(c.content,180) AS summary,c.create_time AS "createdAt",r.read_at<>TIMESTAMPTZ 'epoch' AS read""",
        "FROM inbox_recipient r JOIN inbox_campaign c ON c.id=r.campaign_id WHERE $visible", "c.create_time DESC,c.id", user)

    fun unread(user: UUID) = db.queryForObject("""SELECT count(*) FROM inbox_recipient r JOIN inbox_campaign c
        ON c.id=r.campaign_id WHERE r.read_at=TIMESTAMPTZ 'epoch' AND $visible""", Long::class.java, user)!!
}
