package org.zooway.control.accounts.teams

import org.zooway.common.access.BusinessPoolGrants
import org.zooway.common.routing.ChannelRouting.Member
import org.zooway.control.catalog.catalogJson
import org.springframework.jdbc.core.JdbcTemplate
import java.util.UUID

internal fun JdbcTemplate.poolPreferences(team: UUID? = null): List<BusinessPoolGrants.Preference> {
    val select = """SELECT t.id,p.key,p.value FROM account_team t CROSS JOIN LATERAL jsonb_each(t.pool_preferences) p
        WHERE NOT t.deleted AND t.pool_preferences<>'{}'::jsonb"""
    val scoped = if (team == null) select else "$select AND t.id=?"
    return query(scoped, { row, _ ->
        val members = catalogJson.readTree(row.getString(3)).properties().associate { (name, value) ->
            name to catalogJson.treeToValue(value, Member::class.java)
        }
        BusinessPoolGrants.Preference(row.getObject(1, UUID::class.java), UUID.fromString(row.getString(2)), members)
    }, *listOfNotNull(team).toTypedArray())
}
