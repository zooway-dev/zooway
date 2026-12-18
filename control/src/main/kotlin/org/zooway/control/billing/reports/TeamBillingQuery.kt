package org.zooway.control.billing.reports

import org.zooway.control.accounts.portal.requirePortalMember
import org.zooway.control.db.billingPageOffset
import org.zooway.control.db.controlRow
import org.zooway.control.http.HistoryWindow
import java.time.Instant
import java.util.UUID
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper

@Component
@Transactional(readOnly=true,isolation=Isolation.REPEATABLE_READ)
internal class TeamBillingQuery(
    private val db: JdbcTemplate,
    private val mapper: ObjectMapper,
) {
    private val auditJson = mapper.readerFor(JsonNode::class.java).with(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)

    fun postpaid(user: UUID, team: UUID): List<PostpaidBalance> {
        db.requirePortalMember(user, team)
        return db.postpaidBalances(team)
    }

    fun entries(user: UUID, team: UUID,page: Int,size: Int,window: HistoryWindow): Map<String,Any?> {
        db.requirePortalMember(user,team)
        val rows = db.walletEntries(team,size,billingPageOffset(page,size),window)
        val filter = db.walletHistory(window,"e","create_time")
        val count = db.queryForObject("""SELECT count(*) FROM billing_wallet_entry e JOIN billing_wallet w USING(team_id)
            WHERE e.team_id=? AND NOT e.deleted AND NOT w.deleted ${filter.clause}""",Long::class.java,team,*filter.args.toTypedArray())
        return mapOf("items" to rows.map(::controlRow),"total" to count)
    }

    fun reservations(user: UUID, team: UUID,state: String?,page: Int,size: Int,window: HistoryWindow?): Map<String,Any?> {
        db.requirePortalMember(user,team)
        val rows = db.walletReservations(team,state,size,billingPageOffset(page,size),window)
        val filter = db.teamHoldHistory(team,state,window)
        val count = db.queryForObject("SELECT count(*) ${filter.clause}",Long::class.java,*filter.args.toTypedArray())
        return mapOf("items" to rows.map(::controlRow),"total" to count)
    }

    fun teamRequests(user: UUID, team: UUID,from: Instant,to: Instant, page: Int,size: Int): Map<String,Any?> {
        db.requirePortalMember(user,team)
        val rows = db.teamRequestRows(mapper, auditJson, team,from,to,size,billingPageOffset(page,size))
        val window = HistoryWindow.require(from,to)
        val count = db.queryForObject("""SELECT count(*) FROM billing_request r WHERE NOT r.deleted AND r.team_id=?
            AND r.ledger_week IN ${db.historyWeeks(window)} AND r.accepted_at>=? AND r.accepted_at<? AND $CUSTOMER_BILLING_ROW""",Long::class.java,team,window.fromSql,window.toSql)
        return mapOf("items" to rows,"total" to count)
    }
}
