package org.zooway.control.accounts.teams

import org.zooway.control.accounts.store.PORTAL_MEMBER_ROWS
import org.zooway.control.catalog.EFFECTIVE_TEAM_MODELS
import org.zooway.control.pricing.CURRENT_TEAM_TERMS
import java.util.UUID
import org.springframework.jdbc.core.JdbcTemplate

/** Only the original owner sees a personal team. Additional members retain their normal team view. */
internal fun JdbcTemplate.portalTeams(user: UUID): List<Map<String, Any?>> {
    val memberships = queryForList("""SELECT t.id,t.name,t.billing_mode,t.internal_use,t.allow_protocol_conversion,nullif(t.expires_at,'infinity') AS expires_at,
        u.team_admin,m.model,terms.group_id,terms.tags,
        owner.user_id IS NOT NULL AS personal,coalesce(discount.discount,1) AS discount FROM ($PORTAL_MEMBER_ROWS) u
        JOIN account_team t ON t.id=u.team_id LEFT JOIN $EFFECTIVE_TEAM_MODELS m ON m.team_id=t.id
        LEFT JOIN referral_profile owner ON owner.user_id=u.user_id AND owner.personal_team_id=t.id AND NOT owner.deleted
        LEFT JOIN $CURRENT_TEAM_TERMS terms ON terms.team_id=t.id LEFT JOIN LATERAL (SELECT discount FROM pricing_group_version
            WHERE group_id=terms.group_id AND effective_at<=now() AND NOT deleted ORDER BY effective_at DESC LIMIT 1) discount ON true
        WHERE u.user_id=? AND NOT u.deleted AND NOT t.deleted ORDER BY t.name, m.model""", user).groupBy { it["id"] }
    return memberships.map { (team, rows) ->
        mapOf("id" to team, "name" to rows.first()["name"], "billingMode" to rows.first()["billing_mode"],
            "internalUse" to rows.first()["internal_use"],
            "personal" to rows.first()["personal"], "teamAdmin" to rows.first()["team_admin"], "models" to rows.mapNotNull { it["model"] },
            "allowProtocolConversion" to rows.first()["allow_protocol_conversion"],
            "expiresAt" to rows.first()["expires_at"],
            "pricingGroup" to rows.first()["group_id"],"discount" to rows.first()["discount"],
            "contractTags" to (rows.first()["tags"] as? java.sql.Array)?.array.let { it as? Array<*> }?.toList().orEmpty())
    }
}
