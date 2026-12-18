package org.zooway.control.routing

import org.zooway.common.routing.ChannelRouting.*
import org.zooway.common.routing.ChannelRouting.Target
import org.zooway.control.config.ChannelHealthSettings
import org.zooway.control.routing.scope.CHANNEL_TARGETS
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Repository

@Repository
internal class ChannelHealthQuery(private val db: JdbcTemplate, private val policy: ChannelHealthSettings) {
    fun view(): View {
        val targets = db.query("SELECT * FROM $CHANNEL_TARGETS target") { r, _ ->
            r.getString("id") to Target(r.getString("endpoint_scope"), r.getString("credential_scope"))
        }.toMap()
        val scopes = targets.values.flatMap { it.scopes() }.toSet()
        val states = db.query("""SELECT scope,epoch,cooldown_until,lease_until,nullif(reason,'') AS reason FROM routing_channel_health
            WHERE scope=ANY(?) AND NOT deleted""", { r, _ ->
            r.getString("scope") to State(r.getLong("epoch"), r.getTimestamp("cooldown_until")?.time ?: 0L,
                r.getTimestamp("lease_until")?.time ?: 0L, r.getString("reason"))
        }, scopes.toTypedArray()).toMap()
        return View(targets, states, policy.serverThreshold, policy.serverWindow.toMillis(), policy.snapshotGrace.toMillis())
    }

    fun target(endpoint: String): Target? =
        db.query("SELECT * FROM $CHANNEL_TARGETS target WHERE id=?", { r, _ ->
            Target(r.getString("endpoint_scope"), r.getString("credential_scope"))
        }, endpoint).singleOrNull()

    fun credentialScope(endpoint: String): String? =
        db.queryForList("SELECT credential_scope FROM $CHANNEL_TARGETS target WHERE id=?", String::class.java, endpoint)
            .singleOrNull()
}
