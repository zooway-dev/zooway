package org.zooway.control.commerce

import org.zooway.common.i18n.uiText
import org.zooway.control.audit.auditChange
import org.zooway.control.http.conflict
import org.zooway.control.http.missing
import java.math.BigDecimal
import java.sql.ResultSet
import java.util.UUID
import org.springframework.dao.DuplicateKeyException
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Repository

private fun offerRow(r: ResultSet, index: Int) = RechargeOffer(r.getObject("id",UUID::class.java),r.getString("name"),
    r.getString("currency"),r.getString("mode"),r.getBigDecimal("amount"),r.getBigDecimal("max_amount"),
    r.getBigDecimal("bonus_threshold"),r.getBigDecimal("bonus_amount"),r.getInt("sort_order"),r.getBoolean("enabled"),r.getString("creem_product_id"))

@Repository
internal class RechargeRepo(private val db: JdbcTemplate) {
    fun offer(id: UUID, lock: Boolean=false): RechargeOffer? {
        val suffix = if (lock) " FOR UPDATE" else ""
        return db.query("SELECT * FROM recharge_offer WHERE id=? AND NOT deleted"+suffix,::offerRow,id).singleOrNull()
    }
    fun offers(admin: Boolean): List<RechargeOffer> =
        db.query("SELECT * FROM recharge_offer WHERE NOT deleted AND (? OR enabled) ORDER BY sort_order,name,id",::offerRow,admin)

    fun saveOffer(id: UUID, input: OfferUpdate, create: Boolean): RechargeOffer {
        val old = if (create) null else offer(id,true) ?: missing()
        val next = input.apply(id,old)
        db.update("""INSERT INTO recharge_offer(id,name,currency,mode,amount,max_amount,bonus_threshold,bonus_amount,sort_order,enabled,creem_product_id)
            VALUES (?,?,?,?,?,?,?,?,?,?,?) ON CONFLICT(id) DO UPDATE SET name=excluded.name,currency=excluded.currency,
            mode=excluded.mode,amount=excluded.amount,max_amount=excluded.max_amount,bonus_threshold=excluded.bonus_threshold,
            bonus_amount=excluded.bonus_amount,sort_order=excluded.sort_order,enabled=excluded.enabled,
            creem_product_id=excluded.creem_product_id,last_update_time=clock_timestamp()""",
            id,next.name,next.currency,next.mode,next.amount,next.maxAmount,next.bonusThreshold,next.bonusAmount,next.sortOrder,next.enabled,next.creemProductId)
        db.auditChange("recharge.offer_saved","recharge_offer",id,summary=mapOf("amount" to next.amount,"maxAmount" to next.maxAmount,
            "bonusAmount" to next.bonusAmount,"currency" to next.currency,"enabled" to next.enabled,"creemProductId" to next.creemProductId))
        return next
    }

    fun reserve(id: UUID, user: UUID, input: OrderInput, quote: OrderQuote, version: Long, creemTestMode: Boolean) {
        db.update("""INSERT INTO recharge_order(id,team_id,payer_id,offer_id,channel,channel_version,currency,amount,bonus_amount,creem_product_id,creem_test_mode,expires_at)
            VALUES (?,?,?,?,?,?,?,?,?,?,?,statement_timestamp()+interval '30 minutes')""",
            id,input.teamId,user,input.offerId,input.channel,version,quote.currency,quote.amount,quote.bonus,quote.creemProductId,creemTestMode)
    }

    fun bindSession(order: UUID, sessionId: String) {
        if (db.update("""UPDATE recharge_order SET checkout_session_id=?,last_update_time=clock_timestamp()
                WHERE id=? AND channel IN ('stripe','creem') AND checkout_session_id IN ('',?)
                AND (channel<>'stripe' OR status<>'paid' OR provider_trade_no=?)""",sessionId,order,sessionId,sessionId)!=1)
            conflict(uiText("recharge.verifySession"))
    }

    fun matchesSession(order:UUID,sessionId:String) = db.queryForObject("""SELECT EXISTS(SELECT FROM recharge_order
        WHERE id=? AND channel IN ('stripe','creem') AND checkout_session_id=? AND checkout_session_id<>'' AND NOT deleted)""",
        Boolean::class.java,order,sessionId) == true

    fun version(id: UUID,channel: String): Long = db.query("""SELECT channel_version FROM recharge_order
        WHERE id=? AND channel=? AND NOT deleted""", { r,_ -> r.getLong(1) },id,channel).singleOrNull() ?: missing()

    fun lock(id: UUID): RechargeOrder = db.query("""SELECT id,team_id,payer_id,channel,channel_version,currency,amount,bonus_amount,
        status,provider_trade_no,checkout_session_id,creem_product_id,creem_test_mode,provider_paid_minor,provider_tax_minor FROM recharge_order WHERE id=? AND NOT deleted FOR UPDATE""",
        { r,_ -> RechargeOrder(id,r.getObject(2,UUID::class.java),r.getObject(3,UUID::class.java),r.getString(4),
            r.getLong(5),r.getString(6),r.getBigDecimal(7),r.getBigDecimal(8),r.getString(9),r.getString(10),r.getString(11),r.getString(12),r.getBoolean(13),r.getLong(14),r.getLong(15)) },id).singleOrNull() ?: missing()

    fun unpaid(id: UUID, outcome: String) {
        db.update("UPDATE recharge_order SET status=?,last_update_time=clock_timestamp() WHERE id=? AND status='pending'",outcome,id)
    }
    fun recordPaidAmounts(id: UUID, gross: Long, tax: Long) {
        db.update("""UPDATE recharge_order SET provider_paid_minor=?,provider_tax_minor=?,last_update_time=clock_timestamp()
            WHERE id=? AND provider_paid_minor=-1""",gross,tax,id)
    }

    fun paid(id: UUID, trade: String, gross: Long, tax: Long) {
        try {
            db.update("""UPDATE recharge_order SET status='paid',provider_trade_no=?,provider_paid_minor=?,provider_tax_minor=?,paid_at=clock_timestamp(),
                last_update_time=clock_timestamp() WHERE id=?""",trade,gross,tax,id)
        } catch (_: DuplicateKeyException) {
            conflict(uiText("recharge.duplicateTrade"))
        }
    }

    fun auditManual(order: RechargeOrder, trade: String, note: String) =
        db.auditChange("recharge.manually_completed","recharge_order",order.id,order.team,summary=mapOf(
            "providerTradeNo" to trade,"note" to note,"amount" to order.amount,"currency" to order.currency,"alreadyPaid" to (order.status=="paid")))

    fun expire(): Int = db.update("""UPDATE recharge_order SET status='expired',last_update_time=clock_timestamp()
        WHERE id IN (SELECT id FROM recharge_order WHERE status='pending' AND NOT deleted AND expires_at<=clock_timestamp()
            ORDER BY expires_at,id LIMIT 1000 FOR UPDATE SKIP LOCKED) AND status='pending'""")
}
