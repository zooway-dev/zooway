package org.zooway.control.routing

import org.zooway.control.db.ReceiptRows
import org.zooway.control.events.ReportedEvent
import org.zooway.control.events.string
import org.zooway.control.events.uuidOrNull
import org.zooway.control.routing.scope.ChannelCooldown
import java.sql.ResultSet
import java.sql.Timestamp
import java.time.Instant
import java.util.UUID
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Repository

internal data class ChannelHealthRow(
    val scope: String, val epoch: Long, val until: Long, val leaseUntil: Long,
    val token: UUID?, val strikes: Int, val samples: String,
)

@Repository
internal class ChannelHealthRepo(private val db: JdbcTemplate) {
    private fun ResultSet.millis(field: String) = getTimestamp(field)?.time ?: 0L
    private fun row(r: ResultSet) = ChannelHealthRow(r.getString("scope"), r.getLong("epoch"), r.millis("cooldown_until"),
        r.millis("lease_until"), r.getObject("probe_token", UUID::class.java).takeIf { r.millis("lease_until") != 0L }, r.getInt("strikes"), r.getString("server_samples"))

    fun dbNow() = db.queryForObject("SELECT clock_timestamp()", Timestamp::class.java)!!.time
    fun locked(scopes: List<String>) = db.query("""SELECT * FROM routing_channel_health
        WHERE scope=ANY(?) AND NOT deleted ORDER BY scope FOR UPDATE""", { r, _ -> row(r) }, scopes.toTypedArray())

    fun ensureScopes(scopes: List<String>) {
        db.update("""INSERT INTO routing_channel_health(scope) SELECT s FROM unnest(?::text[]) s
            ORDER BY s ON CONFLICT DO NOTHING""",scopes.toTypedArray())
    }

    fun updateSamples(samples: Map<String, String>) {
        db.update("""UPDATE routing_channel_health r SET last_update_time=clock_timestamp(),
            server_samples=v.samples::jsonb FROM unnest(?::text[],?::text[]) v(scope,samples) WHERE r.scope=v.scope""",
            samples.keys.toTypedArray(),samples.values.toTypedArray())
    }

    fun cool(cooldowns: List<ChannelCooldown>) {
        val changes = ReceiptRows("text,timestamptz,text,int",cooldowns.map {
            listOf(it.scope,Instant.ofEpochMilli(it.until),it.cause.name,it.strikes)
        })
        db.update("""UPDATE routing_channel_health r SET last_update_time=clock_timestamp(),cooldown_until=v.deadline,
            reason=v.reason,strikes=v.strikes,server_samples='{}',probe_token=DEFAULT,lease_until=DEFAULT
            FROM unnest(${changes.bindings}) v(scope,deadline,reason,strikes) WHERE r.scope=v.scope""",*changes.args)
    }

    fun issueProbe(token: UUID, until: Long, scopes: List<String>) {
        db.update("""UPDATE routing_channel_health SET last_update_time=clock_timestamp(),probe_token=?,lease_until=?
            WHERE scope=ANY(?::text[])""", token, Timestamp(until), scopes.toTypedArray())
    }

    fun ensureScope(scope: String) {
        db.update("INSERT INTO routing_channel_health(scope) VALUES (?) ON CONFLICT DO NOTHING", scope)
    }

    fun rotate(scope: String, after: Long) {
        db.update("""UPDATE routing_channel_health SET last_update_time=clock_timestamp(), epoch=epoch+1,reason='CREDENTIAL_ROTATED',cooldown_until=?,
            strikes=0,server_samples='{}',probe_token=DEFAULT,lease_until=DEFAULT WHERE scope=?""", Timestamp(after), scope)
    }

    fun finish(token: UUID) = finishChannelProbe(db, token)

    fun confirmReportedProbes(events: List<ReportedEvent>) {
        val tokens = events.mapNotNull { event ->
            if (event.kind=="attempt_finished" && event.data.path("channelCompleted").asBoolean(false))
                uuidOrNull(event.data.string("channelProbeId")) else null
        }.distinct()
        if (tokens.isNotEmpty()) finishChannelProbes(db,tokens)
    }
}

/** Replays, expired owners and replaced credentials cannot close a new circuit. */
internal fun finishChannelProbe(db: JdbcTemplate, token: UUID) = finishChannelProbes(db, listOf(token))

private fun finishChannelProbes(db: JdbcTemplate,tokens: List<UUID>) {
    val ids=tokens.toTypedArray()
    db.update("""UPDATE routing_channel_health SET last_update_time=clock_timestamp(),epoch=epoch+1,cooldown_until=DEFAULT,
        reason='',strikes=0,server_samples='{}',probe_token=DEFAULT,lease_until=DEFAULT WHERE scope IN (
          SELECT scope FROM routing_channel_health WHERE probe_token=ANY(?::uuid[]) AND lease_until<>TIMESTAMPTZ 'epoch'
          AND NOT deleted ORDER BY scope FOR UPDATE)
        AND probe_token=ANY(?::uuid[]) AND lease_until>clock_timestamp()""",ids,ids)
}
