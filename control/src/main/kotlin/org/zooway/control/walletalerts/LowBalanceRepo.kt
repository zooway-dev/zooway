package org.zooway.control.walletalerts

import org.zooway.common.id.UuidV7
import org.zooway.control.audit.auditChange
import org.zooway.control.credentials.StoredCredential
import java.sql.ResultSet
import java.sql.Timestamp
import java.time.Instant
import java.util.UUID
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Repository

@Repository
internal class LowBalanceRepo(private val db: JdbcTemplate) {
    fun read(team: UUID): LowBalanceRule =
        db.query("SELECT * FROM billing_wallet_alert WHERE team_id=? AND NOT deleted",
            { rs,_ -> rule(rs) }, team).singleOrNull() ?: LowBalanceRule(team)

    fun hasWalletRule(team: UUID): Boolean =
        db.queryForObject("""SELECT EXISTS(SELECT FROM billing_wallet_alert a JOIN billing_wallet w ON w.team_id=a.team_id
            WHERE a.team_id=? AND NOT a.deleted AND NOT w.deleted)""",Boolean::class.java,team) == true

    fun lock(team: UUID): LowBalanceRule {
        // An absent row must be materialized before merging omitted fields in two concurrent PUTs.
        db.update("INSERT INTO billing_wallet_alert(team_id) VALUES (?) ON CONFLICT(team_id) DO NOTHING", team)
        return db.queryForObject("SELECT * FROM billing_wallet_alert WHERE team_id=? FOR UPDATE",
            { rs,_ -> rule(rs) }, team)
    }

    fun save(user: UUID, rule: LowBalanceRule) {
        val hook = rule.hook
        db.update("""UPDATE billing_wallet_alert SET enabled=?,threshold=?,cooldown_minutes=?,notify_email=?,
            email_recipients=?,webhook_version=?,webhook_ciphertext=?,webhook_key_check=?,webhook_mask=?,
            deleted=false,last_update_time=clock_timestamp() WHERE team_id=?""",
            rule.enabled,rule.threshold,rule.cooldown,rule.notifyEmail,rule.recipients.toTypedArray(),
            hook?.version.orEmpty(),hook?.ciphertext.orEmpty(),hook?.keyCheck.orEmpty(),hook?.mask.orEmpty(),rule.team)
        db.auditChange("wallet.low_balance_alert.updated","team",rule.team,team=rule.team,actor=user,
            summary=mapOf("enabled" to rule.enabled,"notifyEmail" to rule.notifyEmail,"webhookConfigured" to (hook!=null)))
    }

    /** Locks only the rule while reserving a cooldown slot. Wallets are read from the same statement snapshot. */
    fun claim(team: UUID? = null): LowBalanceDelivery? {
        val test = team != null
        val gate = if (test) "a.team_id=? AND a.last_test_at<=now()-interval '5 minutes'" else
            "a.enabled AND w.balance-w.reserved<=a.threshold AND a.last_notified_at<=now()-a.cooldown_minutes*interval '1 minute'"
        val stamp = if (test) "last_test_at" else "last_notified_at"
        val skip = if (test) "" else " SKIP LOCKED"
        val id = UuidV7.create()
        val args = listOfNotNull(team, id).toTypedArray()
        return db.query("""WITH eligible AS (SELECT a.team_id,w.currency,w.balance-w.reserved AS available
            FROM billing_wallet_alert a JOIN account_team t ON t.id=a.team_id AND t.billing_mode='PREPAID' AND NOT t.deleted
            JOIN billing_wallet w ON w.team_id=a.team_id AND NOT w.deleted WHERE NOT a.deleted AND $gate
            ORDER BY a.last_notified_at,a.team_id LIMIT 1 FOR UPDATE OF a$skip)
            UPDATE billing_wallet_alert a SET $stamp=clock_timestamp(),delivery_id=?,last_delivery_status='sending',
            last_delivery_error='',last_update_time=clock_timestamp() FROM eligible e WHERE a.team_id=e.team_id
            RETURNING a.*,e.currency,e.available""",
            { rs,_ -> LowBalanceDelivery(id,rule(rs),rs.getString("currency"),rs.getBigDecimal("available")) }, *args).singleOrNull()
    }

    fun finish(delivery: LowBalanceDelivery, status: String, error: String) {
        db.update("""UPDATE billing_wallet_alert SET last_delivery_status=?,last_delivery_error=?,last_update_time=clock_timestamp()
            WHERE team_id=? AND delivery_id=?""",status,error,delivery.rule.team,delivery.id)
    }

    private fun rule(rs: ResultSet): LowBalanceRule {
        val hook = rs.getString("webhook_version").takeIf(String::isNotEmpty)?.let {
            StoredCredential(it,rs.getString("webhook_ciphertext"),rs.getString("webhook_mask"),rs.getString("webhook_key_check"))
        }
        return LowBalanceRule(rs.getObject("team_id",UUID::class.java),rs.getBoolean("enabled"),rs.getBigDecimal("threshold"),
            rs.getInt("cooldown_minutes"),rs.getBoolean("notify_email"),(rs.getArray("email_recipients").array as Array<*>).map { it as String },
            hook,rs.getTimestamp("last_notified_at").known(),rs.getTimestamp("last_test_at").known(),
            rs.getString("last_delivery_status"),rs.getString("last_delivery_error"))
    }

    private fun Timestamp.known(): Instant? = toInstant().takeUnless { it==Instant.EPOCH }
}
