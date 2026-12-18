package org.zooway.control.routing.pools

import org.zooway.common.routing.ChannelRouting.Member
import java.util.UUID

internal object TeamPoolPreferences {
    data class Editable(val id: UUID, val publicModel: String, val api: String, val businessId: String?,
                        val members: Map<String, Member>, val cacheAffinityRisk: Boolean)

    data class Update(val members: Map<String, Member>)
}
