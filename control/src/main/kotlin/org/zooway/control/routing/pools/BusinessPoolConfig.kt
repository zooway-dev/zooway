package org.zooway.control.routing.pools

import org.zooway.common.routing.ChannelRouting
import java.util.UUID

internal data class BusinessPoolConfig(
    val publicModel: String, val api: String, val endpoints: List<String>,
    val teamId: UUID? = null, val groupId: String? = null, val businessId: String? = null,
    val routing: ChannelRouting.Policy? = null,
)
