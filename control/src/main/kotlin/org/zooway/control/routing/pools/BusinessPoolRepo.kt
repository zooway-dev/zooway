package org.zooway.control.routing.pools

import org.zooway.control.catalog.catalogJson
import java.util.UUID
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Repository

@Repository
internal class BusinessPoolRepo(private val db: JdbcTemplate) {
    fun save(id: UUID, pool: BusinessPoolConfig): Int {
        val audience = pool.teamId?.let { "team:$it" } ?: pool.groupId?.let { "group:$it" } ?: "-1"
        return db.update("""INSERT INTO routing_business_pool(id,audience,public_model,api,business_id,endpoints,routing_policy)
            VALUES (?,?,?,?,?,?,?::jsonb)
            ON CONFLICT(id) DO UPDATE SET last_update_time=clock_timestamp(), audience=excluded.audience,public_model=excluded.public_model,
                api=excluded.api,business_id=excluded.business_id,endpoints=excluded.endpoints,deleted=false,
                routing_policy=CASE WHEN excluded.routing_policy<>'{}' OR routing_business_pool.routing_policy='{}' OR routing_business_pool.deleted THEN excluded.routing_policy
                    ELSE jsonb_set(routing_business_pool.routing_policy,'{members}',coalesce((
                        SELECT jsonb_object_agg(key,value) FROM jsonb_each(routing_business_pool.routing_policy->'members')
                        WHERE key=ANY(excluded.endpoints)), '{}'::jsonb)) END
                WHERE cardinality(excluded.endpoints)<=512 OR routing_business_pool.routing_policy='{}' OR routing_business_pool.deleted""",
            id, audience, pool.publicModel, pool.api, pool.businessId.orEmpty(), pool.endpoints.toTypedArray(),
            pool.routing?.let(catalogJson::writeValueAsString) ?: "{}")
    }

    fun resetRouting(id: UUID): Int =
        db.update("UPDATE routing_business_pool SET last_update_time=clock_timestamp(), routing_policy='{}' WHERE id=? AND NOT deleted", id)

    fun remove(id: UUID): Int =
        db.update("UPDATE routing_business_pool SET last_update_time=clock_timestamp(), deleted=true WHERE id=? AND NOT deleted", id)
}
