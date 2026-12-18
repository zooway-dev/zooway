package org.zooway.control.publishing

import org.zooway.common.id.UuidV7
import org.zooway.control.http.label
import org.zooway.control.http.missing
import org.zooway.control.pricing.CURRENT_TEAM_TERMS
import org.zooway.control.publishing.InboxAudience.activeUsers
import org.zooway.control.publishing.InboxAudience.members
import org.zooway.control.publishing.InboxAudience.visible
import java.util.UUID
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Repository

internal data class InboxMessage(val category: String, val targetScope: String, val title: String, val content: String)

@Repository
internal class InboxRepo(private val db: JdbcTemplate) {
    fun insertForTeams(title: String, notices: List<Triple<String,UUID,String>>) {
        db.update("""WITH sent AS (INSERT INTO inbox_campaign(id,event_key,target_scope,target_label,category,title,content)
            SELECT gateway_uuid_v7(),n.event,'team:'||t.id,t.name,'billing',?,n.content
            FROM unnest(?::text[],?::uuid[],?::text[]) n(event,team,content) JOIN account_team t ON t.id=n.team
            ORDER BY n.event ON CONFLICT(event_key) WHERE event_key<>'' DO NOTHING RETURNING id,target_scope)
            INSERT INTO inbox_recipient(campaign_id,user_id)
            SELECT DISTINCT s.id,m.user_id $members JOIN sent s ON s.target_scope='team:'||t.id
            WHERE NOT m.deleted""",label(title,256),notices.map { label(it.first,512) }.toTypedArray(),
            notices.map { it.second }.toTypedArray(),notices.map { bodyText(it.third,32000) }.toTypedArray())
    }

    fun insert(input: InboxMessage, eventId: String?, scope: String, name: String): UUID? {
        val id = UuidV7.create()
        val added = db.update("""INSERT INTO inbox_campaign(id,event_key,target_scope,target_label,category,title,content)
            VALUES (?,?,?,?,?,?,?) ON CONFLICT (event_key) WHERE event_key<>'' DO NOTHING""", id, eventId.orEmpty(), scope, name, input.category,
            label(input.title, 256), bodyText(input.content, 32000))
        if (added == 0) return null
        val recipients = "INSERT INTO inbox_recipient(campaign_id,user_id) SELECT DISTINCT ?::uuid,"
        when {
            scope == "all" -> db.update("$recipients m.user_id $members WHERE NOT m.deleted", id)
            scope.startsWith("group:") -> db.update("""$recipients m.user_id $members
                JOIN $CURRENT_TEAM_TERMS terms ON terms.team_id=m.team_id WHERE NOT m.deleted AND terms.group_id=?""", id, scope.substring(6))
            scope.startsWith("team:") -> db.update("$recipients m.user_id $members WHERE NOT m.deleted AND m.team_id=?", id, UUID.fromString(scope.substring(5)))
            else -> db.update("$recipients id FROM $activeUsers u WHERE id=?", id, UUID.fromString(scope.substring(5)))
        }
        return id
    }

    fun markRead(user: UUID, campaign: UUID?) {
        val update = "UPDATE inbox_recipient r SET last_update_time=clock_timestamp(), read_at=CASE WHEN r.read_at=TIMESTAMPTZ 'epoch' THEN statement_timestamp() ELSE r.read_at END FROM inbox_campaign c WHERE c.id=r.campaign_id AND $visible"
        if (campaign == null) db.update("$update AND r.read_at=TIMESTAMPTZ 'epoch'", user)
        else if (db.update("$update AND c.id=?", user, campaign) == 0) missing()
    }
}
