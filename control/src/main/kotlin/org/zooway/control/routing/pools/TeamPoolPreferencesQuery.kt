package org.zooway.control.routing.pools

import org.zooway.common.access.BusinessPoolGrants
import org.zooway.common.routing.ChannelRouting.Member
import org.zooway.control.accounts.teams.poolPreferences
import org.zooway.control.catalog.EFFECTIVE_TEAM_MODELS
import org.zooway.control.catalog.publication.AVAILABLE_ENDPOINTS
import org.zooway.control.routing.pools.TeamPoolPreferences.Editable
import java.util.UUID
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Repository

@Repository
internal class TeamPoolPreferencesQuery(private val db: JdbcTemplate) {
    fun visible(team: UUID, group: String): List<Editable> {
        val rows = db.businessPools()
        val grants = BusinessPoolGrants(rows, db.poolPreferences(team))
        val published = db.query("""SELECT m.model,a.endpoint_id,p.api FROM $EFFECTIVE_TEAM_MODELS m
            JOIN account_team t ON t.id=m.team_id
            JOIN $AVAILABLE_ENDPOINTS a ON a.public_model=m.model JOIN catalog_endpoint e ON e.id=a.endpoint_id
            CROSS JOIN LATERAL unnest(a.protocols) p(api)
            WHERE m.team_id=? AND (t.allow_protocol_conversion OR p.api=ANY(e.protocols))""",
            { row, _ -> (row.getString(1) to row.getString(3)) to row.getString(2) }, team)
            .groupBy({ it.first }, { it.second }).mapValues { it.value.toHashSet() }
        return rows.mapNotNull { row ->
            val live = published[row.publicModel() to row.api()] ?: return@mapNotNull null
            val selected = grants.select(row.publicModel(), row.api(), team, group.ifEmpty { null }, row.businessId()) ?: return@mapNotNull null
            val source = selected.source()?.takeIf { it.id() == row.id() } ?: return@mapNotNull null
            val members = selected.endpoints().filter(live::contains).associateWith { source.routing()?.members()?.get(it) ?: Member(0, 1.0) }
            if (members.isEmpty() || members.size > 512) return@mapNotNull null
            Editable(row.id(), row.publicModel(), row.api(), row.businessId(), members, members.size > 1)
        }
    }
}
