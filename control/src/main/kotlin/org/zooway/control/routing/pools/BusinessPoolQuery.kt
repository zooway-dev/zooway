package org.zooway.control.routing.pools

import org.zooway.common.access.BusinessPool
import org.zooway.common.routing.ChannelRouting
import org.zooway.control.catalog.catalogJson
import java.util.UUID
import org.springframework.jdbc.core.JdbcTemplate

internal fun JdbcTemplate.businessPools(): List<BusinessPool> =
    query("""SELECT id,audience,public_model,api,business_id,endpoints,routing_policy
        FROM routing_business_pool WHERE NOT deleted ORDER BY public_model,api,id""") { row, _ ->
        val audience = row.getString("audience")
        val (teamId, groupId) = when {
            audience == "-1" -> null to null
            audience.startsWith("team:") -> UUID.fromString(audience.substring(5)) to null
            audience.startsWith("group:") -> null to audience.substring(6)
            else -> error("Unknown business pool audience")
        }
        val array = row.getArray("endpoints")
        val endpoints = try { (array.array as Array<*>).map { it as String } } finally { array.free() }
        BusinessPool(row.getObject("id", UUID::class.java), teamId, groupId, row.getString("public_model"),
            row.getString("api"), row.getString("business_id").ifEmpty { null }, endpoints,
            row.getString("routing_policy").takeUnless { it == "{}" }?.let { catalogJson.readValue(it, ChannelRouting.Policy::class.java) })
    }
