package org.zooway.control.referral

import org.zooway.common.i18n.uiText
import org.zooway.control.http.badInput
import org.zooway.control.http.conflict
import java.math.BigDecimal
import java.util.UUID
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Repository

internal data class ReferralPayer(val inviter: UUID, val first: Boolean)
internal data class RewardRecipient(val user: UUID, val team: UUID, val amount: BigDecimal)

@Repository
internal class ReferralRepo(private val db: JdbcTemplate) {
    fun ensure(user: UUID) {
        db.update("INSERT INTO referral_profile(user_id) VALUES (?) ON CONFLICT(user_id) DO NOTHING",user)
    }

    fun bindNew(user: UUID, inviteCode: String?) {
        if (inviteCode == null) {
            ensure(user)
            return
        }
        val code = inviteCode.trim()
        val inviter = db.query("""SELECT user_id FROM referral_profile WHERE code=? AND NOT deleted""",
            { row,_ -> row.getObject(1,UUID::class.java) },code).singleOrNull() ?: badInput(uiText("referral.invalid"))
        if (inviter == user) badInput(uiText("referral.self"))
        // Edges can only be created when inserting a new profile and must point to an existing one.
        // Existing roots and edges never change, so simultaneous signups cannot introduce a cycle.
        val added = db.update("""INSERT INTO referral_profile(user_id,inviter_id) VALUES (?,?)
            ON CONFLICT(user_id) DO NOTHING""",user,inviter)
        if (added == 0 && db.queryForObject("SELECT inviter_id FROM referral_profile WHERE user_id=?",UUID::class.java,user) != inviter)
            conflict(uiText("referral.immutable"))
    }

    fun personalTeam(user: UUID): UUID? = db.query("""SELECT personal_team_id FROM referral_profile
        WHERE user_id=? AND NOT deleted AND personal_team_id<>?""",
        { row,_ -> row.getObject(1,UUID::class.java) },user,unassignedOwner).singleOrNull()

    fun registerPersonal(user: UUID, team: UUID) {
        if (db.update("""UPDATE referral_profile SET personal_team_id=?,last_update_time=clock_timestamp()
                WHERE user_id=? AND personal_team_id IN (?,?) AND NOT deleted""",team,user,unassignedOwner,team) != 1)
            conflict(uiText("referral.wallet"))
    }

    fun paid(user: UUID): ReferralPayer {
        ensure(user)
        return db.queryForObject("""UPDATE referral_profile SET paid_orders=paid_orders+1,last_update_time=clock_timestamp()
            WHERE user_id=? RETURNING inviter_id,paid_orders=1""",
            { row,_ -> ReferralPayer(row.getObject(1,UUID::class.java),row.getBoolean(2)) },user)
    }

    fun recipient(payer: ReferralPayer, currency: String, principal: BigDecimal, rule: ReferralPolicy): RewardRecipient? {
        if (!rule.enabled || (rule.mode == "first_recharge" && !payer.first)) return null
        val team = db.queryForObject("SELECT personal_team_id FROM referral_profile WHERE user_id=? AND NOT deleted",
            UUID::class.java,payer.inviter)!!
        // Different buyers can reward one inviter at once. Serialize only this inviter/currency cap.
        db.update("INSERT INTO referral_earnings(inviter_id,currency) VALUES (?,?) ON CONFLICT DO NOTHING",payer.inviter,currency)
        val credited = db.queryForObject("""SELECT credited FROM referral_earnings
            WHERE inviter_id=? AND currency=? FOR UPDATE""",BigDecimal::class.java,payer.inviter,currency)!!
        return RewardRecipient(payer.inviter,team,rule.amount(principal,credited))
    }

    fun record(order: UUID, buyer: UUID, currency: String, r: RewardRecipient, skip: String) {
        val amount = if (skip.isEmpty()) r.amount else BigDecimal.ZERO
        db.update("""INSERT INTO referral_reward(order_id,inviter_id,invitee_id,team_id,currency,amount,status,reason)
            VALUES (?,?,?,?,?,?,?,?)""",order,r.user,buyer,r.team,currency,amount,if (skip.isEmpty()) "credited" else "skipped",skip)
        if (amount.signum()>0) db.update("""UPDATE referral_earnings SET credited=credited+?,last_update_time=clock_timestamp()
            WHERE inviter_id=? AND currency=?""",amount,r.user,currency)
    }
}
