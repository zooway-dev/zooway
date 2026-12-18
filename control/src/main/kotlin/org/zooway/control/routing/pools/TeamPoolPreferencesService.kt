package org.zooway.control.routing.pools

import org.zooway.control.routing.pools.TeamPoolPreferences.Update
import java.util.UUID
import org.springframework.stereotype.Service

@Service
internal class TeamPoolPreferencesService(
    private val manager: TeamPoolPreferencesManager,
    private val pools: TeamPoolPreferencesQuery,
) {
    fun list(user: UUID, team: UUID) =
        manager.list(user, team) { group -> pools.visible(team, group) }

    fun save(user: UUID, team: UUID, id: UUID, change: Update) =
        manager.save(user, team, id, change) { group -> pools.visible(team, group) }
}
