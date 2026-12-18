package org.zooway.control.payments.channel

import org.zooway.control.audit.auditChange
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Repository
import tools.jackson.databind.json.JsonMapper

@Repository
internal class PaymentChannelRepo(private val db: JdbcTemplate, private val json: JsonMapper) {
    fun latest(channel: String): ChannelVersion =
        db.query("""SELECT version, config::text FROM payment_channel WHERE channel=? AND NOT deleted
            ORDER BY version DESC LIMIT 1""", { row, _ ->
            ChannelVersion(row.getLong(1), json.readValue(row.getString(2), PaymentChannel::class.java))
        }, channel).single()

    fun at(channel: String, version: Long): ChannelVersion? =
        db.query("SELECT config::text FROM payment_channel WHERE channel=? AND version=? AND NOT deleted", { row, _ ->
            ChannelVersion(version, json.readValue(row.getString(1), PaymentChannel::class.java))
        }, channel, version).singleOrNull()

    fun lock(channel: String) {
        // The permanent revision-zero rows serialize concurrent operator edits per channel.
        // Customer checkouts read immutable revisions and never acquire this lock.
        db.queryForObject("SELECT version FROM payment_channel WHERE channel=? AND version=0 FOR UPDATE", Long::class.java, channel)
    }

    fun append(channel: String, version: Long, settings: PaymentChannel) {
        db.update("INSERT INTO payment_channel(channel,version,config) VALUES (?,?,?::jsonb)",
            channel, version, json.writeValueAsString(settings))
        val credentials = settings.credentials.mapValues { (_, value) -> mapOf("version" to value.version, "mask" to value.mask) }
        db.auditChange("payment_channel.configured", "payment_channel", channel,
            summary = mapOf("version" to version, "enabled" to settings.enabled, "testMode" to settings.testMode, "credentials" to credentials))
    }
}
