package org.zooway.control.accounts.keys

import org.zooway.control.accounts.OperatorIdentity
import org.zooway.control.accounts.management.isDirectorySourceKey
import org.zooway.control.http.forbidden
import org.zooway.control.http.missing
import java.time.Instant
import java.util.UUID
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Repository

// Shared with the portal key list. The request index contains one row even after retries.
// Count archived rate records only when no completed request already reports the same call.
private const val ATTRIBUTED = """r.finished AND r.key_id=k.id::text AND r.user_id=k.user_id::text AND r.team_id=k.team_id::text
            AND NOT r.deleted AND r.occurred_at < statement_timestamp()"""
internal const val KEY_ACTIVITY = """nullif(greatest(k.last_request_at,(SELECT r.occurred_at FROM report_model_request r
                    WHERE $ATTRIBUTED ORDER BY r.occurred_at DESC LIMIT 1)),TIMESTAMPTZ 'epoch') AS "lastUsedAt",
                (SELECT count(*) FROM report_model_request r WHERE $ATTRIBUTED
                    AND r.occurred_at >= statement_timestamp() - interval '24 hours') +
                CASE WHEN k.last_request_at >= statement_timestamp() - interval '24 hours' THEN
                    (SELECT count(*) FROM customer_rate_epoch e CROSS JOIN LATERAL jsonb_each(e.archived_calls->k.id::text) c(request,fact)
                     WHERE e.archived_calls<>'{}' AND NOT e.deleted AND (c.fact->>1)::bigint >= extract(epoch FROM statement_timestamp()-interval '24 hours')*1000000
                       AND (c.fact->>1)::bigint < extract(epoch FROM statement_timestamp())*1000000
                       AND NOT EXISTS (SELECT FROM report_model_request r WHERE r.request_bucket=e.bucket
                           AND r.request_id=c.request AND $ATTRIBUTED))
                ELSE 0 END AS "requests24h""""

internal data class KeyImpact(
    val id: UUID, val name: String, val keyPrefix: String, val teamId: UUID,
    val requests24h: Long, val lastUsedAt: Instant?,
)
internal data class MembershipImpact(val teamId: UUID, val teamName: String, val sources: List<String>)
internal data class UserKeyImpact(
    val scope: String, val willDisableAccount: Boolean, val willLoseTeamAccess: Boolean,
    val removesManualSource: Boolean, val memberships: List<MembershipImpact>, val keys: List<KeyImpact>,
)

@Repository
internal class UserKeyImpactQuery(private val db: JdbcTemplate) {
    // Read memberships, visible keys and activity in one snapshot. The actual mutation still checks
    // ownership and the remaining sources under its original locks when the operator confirms.
    fun inspect(actor: OperatorIdentity, user: UUID, team: UUID?): UserKeyImpact {
        if (!actor.accounts) forbidden()
        val rows = db.queryForList("""WITH memberships AS (
            SELECT m.team_id,t.name,t.expires_at,
                CASE WHEN EXISTS (SELECT FROM account_member_source h WHERE h.user_id=m.user_id AND h.team_id=m.team_id)
                    THEN ARRAY(SELECT s.source_id FROM account_member_source s WHERE s.user_id=m.user_id
                        AND s.team_id=m.team_id AND NOT s.deleted ORDER BY s.source_id)
                    ELSE ARRAY['manual']::varchar[] END AS sources
            FROM account_member m JOIN account_team t ON t.id=m.team_id AND NOT t.deleted
            WHERE m.user_id=? AND m.portal_access AND NOT m.deleted AND (?::uuid IS NULL OR m.team_id=?)
        ) SELECT u.status, o.user_id IS NOT NULL AS linked, m.team_id, m.name AS team_name, m.sources,
            k.id,k.name,k.key_prefix,$KEY_ACTIVITY
            FROM account_user u LEFT JOIN operator_account o ON o.user_id=u.id AND NOT o.deleted
            LEFT JOIN memberships m ON true
            LEFT JOIN account_api_key k ON k.team_id=m.team_id AND k.user_id=u.id
                AND NOT k.deleted AND NOT k.diagnostic AND NOT k.playground
                AND u.status='active' AND least(k.expires_at,m.expires_at)>statement_timestamp()
                AND (?::uuid IS NULL OR m.sources=ARRAY['manual']::varchar[])
            WHERE u.id=? AND NOT u.deleted
            ORDER BY "requests24h" DESC,m.team_id,k.name,k.id""", user,team,team,team,user)
        val account = rows.firstOrNull() ?: missing()
        if (team == null && account["linked"] == true && "security" !in actor.permissions) forbidden()
        val memberships = linkedMapOf<UUID, MembershipImpact>()
        val keys = mutableListOf<KeyImpact>()
        for (row in rows) {
            val id = row["team_id"] as? UUID ?: continue
            val sourceArray = row["sources"] as java.sql.Array
            val sources = try { (sourceArray.array as Array<*>).filterIsInstance<String>() } finally { sourceArray.free() }
            memberships.putIfAbsent(id, MembershipImpact(id, row["team_name"] as String, sources.map(::source).distinct()))
            val key = row["id"] as? UUID ?: continue
            keys.add(KeyImpact(key, row["name"] as String, row["key_prefix"] as String, id,
                (row["requests24h"] as Number).toLong(), (row["lastUsedAt"] as? java.sql.Timestamp)?.toInstant()))
        }
        if (team != null && team !in memberships) missing()
        val sources = team?.let { memberships[it]?.sources }.orEmpty()
        return UserKeyImpact(if (team == null) "account" else "team", team == null && account["status"] == "active",
            sources == listOf("manual"), "manual" in sources, memberships.values.toList(), keys)
    }

    private fun source(id: String) = when {
        id == "manual" -> "manual"
        isDirectorySourceKey(id) -> "directory"
        else -> "import"
    }
}
